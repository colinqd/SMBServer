package com.example.smbserver.camera

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.alexvas.rtsp.RtspClient
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class RtspRecorder(
    context: Context,
    private val config: CameraConfig,
    private val password: String,
    private val target: RecordingStorage.Target?,
    private val settings: RecordingSettings = RecordingSettings(),
    private val nextTarget: (() -> kotlin.Result<RecordingStorage.Target>)? = null,
    private val testOnly: Boolean,
    private val callback: Callback
) {

    data class Result(
        val testOnly: Boolean,
        val outputFile: File?,
        val videoSamples: Int,
        val audioSamples: Int,
        val audioIncluded: Boolean,
        val segmentCount: Int,
        val stoppedByUser: Boolean,
        val error: String?
    )

    interface Callback {
        fun onConnected(mediaDescription: String)
        fun onFinished(result: Result)

        /** 分段录像每完成一段就回调一次；最后一段也会在这里先回调，再回调 onFinished。 */
        fun onSegmentReady(file: File) = Unit
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopRequested = AtomicBoolean(false)
    private val exitFlag = AtomicBoolean(false)
    private val finishNotified = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rtsp-recorder").apply { isDaemon = true }
    }
    /** 封装 MP4 会读整段文件，必须离开拉流线程，否则网络读取会被阻塞。 */
    private val muxExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rtsp-mux").apply { isDaemon = true }
    }

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var streams: RawStreamRecorder? = null

    @Volatile
    private var activeTarget: RecordingStorage.Target? = null

    private var videoTrack: RtspClient.VideoTrack? = null
    private var audioTrack: RtspClient.AudioTrack? = null
    private var segmentStartedAtMs = 0L

    private val completedBytes = AtomicLong(0L)
    private val segmentFiles = Collections.synchronizedList(ArrayList<File>())
    private val muxTasks = Collections.synchronizedList(ArrayList<java.util.concurrent.Future<*>>())

    @Volatile
    private var lastAudioIncluded = false

    @Volatile
    private var failure: String? = null

    @Volatile
    private var connected = false

    @Volatile
    private var mediaDescription = ""

    /** 最近一次 RTCP 发送者报告，用于停止后把两轨对齐到同一 NTP 时间轴。 */
    @Volatile
    private var videoSenderReport: Mp4Finalizer.SenderReport? = null

    @Volatile
    private var audioSenderReport: Mp4Finalizer.SenderReport? = null

    fun start() {
        executor.execute(::run)
    }

    fun stop() {
        if (stopRequested.compareAndSet(false, true)) {
            exitFlag.set(true)
            runCatching { socket?.close() }
        }
    }

    fun currentBytes(): Long = completedBytes.get() + (streams?.bytesWritten ?: 0L)

    fun currentSamples(): Int = streams?.videoSamples ?: 0

    private fun run() {
        var lastFile: File? = null
        var samples = 0
        var audioSamples = 0
        var error: String? = null
        try {
            val uri = parseUri(config.rtspUrl)
            val newSocket = Socket()
            socket = newSocket
            newSocket.connect(InetSocketAddress(uri.host, uri.port), CONNECT_TIMEOUT_MS)
            newSocket.soTimeout = READ_TIMEOUT_MS
            newSocket.tcpNoDelay = true

            val listener = object : RtspClient.RtspClientListener {
                override fun onRtspConnecting() = Unit

                override fun onRtspConnected(sdpInfo: RtspClient.SdpInfo) {
                    connected = true
                    val video = sdpInfo.videoTrack
                    val audio = sdpInfo.audioTrack
                    val videoName = when (video?.videoCodec) {
                        RtspClient.VIDEO_CODEC_H264 -> "H.264"
                        RtspClient.VIDEO_CODEC_H265 -> "H.265"
                        null -> "无视频"
                        else -> "未知视频编码"
                    }
                    val audioName = when (audio?.audioCodec) {
                        RtspClient.AUDIO_CODEC_AAC -> "AAC"
                        RtspClient.AUDIO_CODEC_OPUS -> "Opus"
                        null -> "无音频"
                        else -> "G.711/其他音频"
                    }
                    mediaDescription = "$videoName / $audioName"

                    if (!testOnly) {
                        if (video == null) throw IOException("摄像头没有可用的视频轨道")
                        if (video.videoCodec != RtspClient.VIDEO_CODEC_H264) {
                            throw IOException("首版录像仅支持 H.264，请在摄像头中改用 H.264 子码流")
                        }
                        videoTrack = video
                        audioTrack = audio
                        openSegment(target!!, video, audio)
                        if (audio != null && audio.audioCodec != RtspClient.AUDIO_CODEC_AAC) {
                            mediaDescription += "（该音频编码暂不录制，仅保存视频）"
                        }
                    }

                    mainHandler.post {
                        if (!stopRequested.get()) callback.onConnected(mediaDescription)
                    }
                    if (testOnly) stop()
                }

                override fun onRtspVideoNalUnitReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) {
                    if (stopRequested.get() || testOnly) return
                    runCatching { writeVideo(data, offset, length, timestamp) }
                        .onFailure {
                            Log.e(TAG, "writeVideo failed", it)
                            failure = "写入视频失败：${it.message ?: it.javaClass.simpleName}"
                            stop()
                        }
                }

                override fun onRtspAudioSampleReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) {
                    if (stopRequested.get() || testOnly) return
                    runCatching { streams?.writeAudio(data, offset, length, timestamp) }
                        .onFailure { Log.w(TAG, "丢弃无法写入的音频样本", it) }
                }

                override fun onRtspApplicationDataReceived(
                    data: ByteArray,
                    offset: Int,
                    length: Int,
                    timestamp: Long
                ) = Unit

                override fun onRtspSenderReport(
                    isVideo: Boolean,
                    ntpTimestampUs: Long,
                    rtpTimestampUs: Long
                ) {
                    val report = Mp4Finalizer.SenderReport(ntpTimestampUs, rtpTimestampUs)
                    if (isVideo) videoSenderReport = report else audioSenderReport = report
                }

                override fun onRtspDisconnecting() = Unit
                override fun onRtspDisconnected() = Unit

                override fun onRtspFailedUnauthorized() {
                    failure = "RTSP 用户名或密码错误，或摄像头拒绝了鉴权"
                }

                override fun onRtspFailed(message: String?) {
                    if (!stopRequested.get()) failure = friendlyError(message)
                }
            }

            RtspClient.Builder(newSocket, config.rtspUrl, exitFlag, listener)
                .requestVideo(true)
                .requestAudio(true)
                .requestApplication(false)
                .withCredentials(
                    config.username.ifBlank { null },
                    password.ifBlank { null }
                )
                .withUserAgent("SMBServer-Android/1.0")
                .withDebug(false)
                .build()
                .execute()
        } catch (e: Exception) {
            if (!stopRequested.get()) {
                failure = friendlyError(e.message ?: e.javaClass.simpleName)
            }
        } finally {
            runCatching { socket?.close() }
            socket = null

            val lastStreams = streams
            val lastTarget = activeTarget
            streams = null
            activeTarget = null
            lastStreams?.close()
            if (!testOnly && lastStreams != null && lastTarget != null) {
                lastStreams.videoSamples.let { samples = it }
                lastStreams.audioSamples.let { audioSamples = it }
                enqueueFinalize(lastTarget, lastStreams)
            } else if (lastTarget != null) {
                runCatching { lastTarget.videoPartFile.delete() }
                runCatching { lastTarget.audioPartFile.delete() }
                runCatching { lastTarget.partFile.delete() }
            }

            // 等待后台封装全部结束，保证返回时列表里能看到完整文件
            muxExecutor.shutdown()
            runCatching { muxExecutor.awaitTermination(5, TimeUnit.MINUTES) }

            val files = synchronized(segmentFiles) { segmentFiles.toList() }
            lastFile = files.lastOrNull()
            error = when {
                testOnly -> null
                files.isEmpty() -> failure ?: "未收到可录制的视频数据"
                else -> failure
            }
            if (!testOnly && lastFile == null && error == null) {
                error = "无法生成完整 MP4，录像未加入列表"
            }

            if (testOnly && !connected && error == null) {
                error = failure ?: "RTSP 连接失败"
            }
            val finalError = error ?: if (!stopRequested.get() && failure != null) failure else null
            if (finishNotified.compareAndSet(false, true)) {
                val result = Result(
                    testOnly = testOnly,
                    outputFile = lastFile,
                    videoSamples = samples,
                    audioSamples = audioSamples,
                    audioIncluded = lastAudioIncluded,
                    segmentCount = files.size,
                    stoppedByUser = stopRequested.get(),
                    error = finalError
                )
                mainHandler.post { callback.onFinished(result) }
            }
            executor.shutdown()
        }
    }

    private fun openSegment(
        recordingTarget: RecordingStorage.Target,
        video: RtspClient.VideoTrack,
        audio: RtspClient.AudioTrack?
    ) {
        val recorder = RawStreamRecorder(recordingTarget.videoPartFile, recordingTarget.audioPartFile)
        recorder.start(video, audio)
        streams = recorder
        activeTarget = recordingTarget
        segmentStartedAtMs = System.currentTimeMillis()
    }

    private fun writeVideo(data: ByteArray, offset: Int, length: Int, timestamp: Long) {
        val current = streams ?: return
        if (shouldRotate(current) && RawStreamRecorder.containsIntraFrame(data, offset, length)) {
            rotate(current)
        }
        streams?.writeVideo(data, offset, length, timestamp)
    }

    private fun shouldRotate(recorder: RawStreamRecorder): Boolean {
        if (!settings.segmentationEnabled || nextTarget == null) return false
        val byTime = settings.segmentMinutes > 0 &&
            System.currentTimeMillis() - segmentStartedAtMs >= settings.segmentMillis
        val bySize = settings.segmentMegabytes > 0 &&
            recorder.bytesWritten >= settings.segmentBytes
        return byTime || bySize
    }

    /** 在 I 帧处切段：不重连 RTSP，新分段从当前 I 帧开始，避免丢帧或接缝花屏。 */
    private fun rotate(old: RawStreamRecorder) {
        val factory = nextTarget ?: return
        val newTarget = factory().getOrElse { error ->
            Log.w(TAG, "无法创建分段文件，继续写入当前分段", error)
            return
        }
        val oldTarget = activeTarget
        streams = null
        old.close()
        if (oldTarget != null) enqueueFinalize(oldTarget, old)
        val video = videoTrack ?: return
        openSegment(newTarget, video, audioTrack)
    }

    private fun enqueueFinalize(recordingTarget: RecordingStorage.Target, recorder: RawStreamRecorder) {
        completedBytes.addAndGet(recorder.bytesWritten)
        val videoPts = recorder.videoPtsUs()
        val audioPts = recorder.audioPtsUs()
        val videoBase = recorder.videoBaseUs()
        val audioBase = recorder.audioBaseUs()
        val reportV = videoSenderReport
        val reportA = audioSenderReport
        val task = muxExecutor.submit {
            val file = finalizeSegment(
                recordingTarget, videoPts, audioPts, reportV, reportA, videoBase, audioBase
            )
            if (file != null) {
                segmentFiles.add(file)
                mainHandler.post { callback.onSegmentReady(file) }
            }
        }
        muxTasks.add(task)
    }

    private fun finalizeSegment(
        recordingTarget: RecordingStorage.Target,
        videoPts: List<Long>,
        audioPts: List<Long>,
        reportV: Mp4Finalizer.SenderReport?,
        reportA: Mp4Finalizer.SenderReport?,
        videoBaseUs: Long,
        audioBaseUs: Long
    ): File? {
        var output: File? = null
        if (videoPts.isNotEmpty() && recordingTarget.videoPartFile.length() > 0) {
            output = runCatching {
                val finalization = Mp4Finalizer.finalize(
                    recordingTarget.videoPartFile,
                    recordingTarget.audioPartFile.takeIf { it.length() > 0 },
                    recordingTarget.partFile,
                    videoPts,
                    audioPts,
                    reportV,
                    reportA,
                    videoBaseUs,
                    audioBaseUs
                )
                lastAudioIncluded = finalization.audioIncluded
                if (finalization.success && recordingTarget.partFile.renameTo(recordingTarget.finalFile)) {
                    recordingTarget.finalFile
                } else {
                    null
                }
            }.getOrElse {
                Log.e(TAG, "MP4 finalize failed", it)
                null
            }
        }
        runCatching { recordingTarget.videoPartFile.delete() }
        runCatching { recordingTarget.audioPartFile.delete() }
        if (output == null) runCatching { recordingTarget.partFile.delete() }
        return output
    }

    private fun parseUri(raw: String): URI {
        val uri = runCatching { URI(raw.trim()) }.getOrElse {
            throw IOException("RTSP 地址格式不正确")
        }
        if (!uri.scheme.equals("rtsp", ignoreCase = true)) {
            throw IOException("首版仅支持 rtsp:// 地址")
        }
        if (uri.host.isNullOrBlank()) throw IOException("RTSP 地址缺少主机名")
        return uri
    }

    private fun friendlyError(message: String?): String {
        val raw = message?.trim().orEmpty()
        return when {
            raw.contains("Unauthorized", true) || raw.contains("401") ->
                "RTSP 鉴权失败，请检查用户名和密码"
            raw.contains("timed out", true) || raw.contains("timeout", true) ->
                "连接或读取摄像头超时，请检查 IP、[REDACTED]和网络"
            raw.contains("Connection refused", true) -> "摄像头拒绝连接，请确认 RTSP [REDACTED]"
            raw.contains("No route to host", true) || raw.contains("UnknownHost", true) ->
                "无法到达摄像头，请检查 IP 地址和局域网"
            raw.isBlank() -> "RTSP 连接失败"
            else -> "RTSP 错误：$raw"
        }
    }

    companion object {
        private const val TAG = "RtspRecorder"
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 30_000
    }
}
