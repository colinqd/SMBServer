package com.example.smbserver.camera

import com.alexvas.rtsp.RtspClient
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

/**
 * 顺序保存原始 Annex-B H.264 与 ADTS AAC，停止后再由 mp4parser 封装。
 * 不使用厂商 MediaMuxer，避免不同 ROM 对 CSD/Annex-B 处理不一致。
 *
 * 同时记录每个访问单元基于 RTP 时间戳的相对 PTS（微秒），
 * 供封装阶段生成真实的逐帧时长，避免掉帧或可变帧率造成音视频漂移。
 */
class RawStreamRecorder(
    private val videoFile: File,
    private val audioFile: File
) : Closeable {

    private data class PendingAu(val ptsUs: Long, val nals: MutableList<AnnexB.Nal>)

    private var videoOutput: BufferedOutputStream? = null
    private var audioOutput: BufferedOutputStream? = null
    private var audioTrack: RtspClient.AudioTrack? = null
    private var videoTrack: RtspClient.VideoTrack? = null
    private var sentParameterSets = false

    private var pending: PendingAu? = null
    private var videoRtpBaseUs = 0L
    private var audioRtpBaseUs = 0L
    private var audioRtpBaseSet = false

    /** 以首个视频帧为起点对齐：早于视频起始的音频帧会被丢弃。 */
    @Volatile
    private var videoStarted = false

    private val videoPtsList = ArrayList<Long>()
    private val audioPtsList = ArrayList<Long>()

    @Volatile
    var videoSamples = 0
        private set

    @Volatile
    var bytesWritten = 0L
        private set

    @Volatile
    var audioEnabled = false
        private set

    @Volatile
    var audioSamples = 0
        private set

    /** 每个已写入视频访问单元的相对时间（微秒，首帧为 0）。 */
    fun videoPtsUs(): List<Long> = synchronized(videoPtsList) { videoPtsList.toList() }

    /** 每个已写入音频访问单元的相对时间（微秒，首个保留帧为 0）。 */
    fun audioPtsUs(): List<Long> = synchronized(audioPtsList) { audioPtsList.toList() }

    /** 首个保留视频样本的绝对 RTP 时间（微秒），用于结合 RTCP SR 计算轨间偏移。 */
    fun videoBaseUs(): Long = videoRtpBaseUs

    /** 首个保留音频样本的绝对 RTP 时间（微秒）。 */
    fun audioBaseUs(): Long = audioRtpBaseUs

    fun start(videoTrack: RtspClient.VideoTrack?, audioTrack: RtspClient.AudioTrack?) {
        this.videoTrack = videoTrack
        this.audioTrack = audioTrack?.takeIf {
            it.audioCodec == RtspClient.AUDIO_CODEC_AAC && it.config != null &&
                it.sampleRateHz > 0 && it.channels > 0
        }
        videoOutput = BufferedOutputStream(FileOutputStream(videoFile), 128 * 1024)
        if (this.audioTrack != null) {
            audioOutput = BufferedOutputStream(FileOutputStream(audioFile), 64 * 1024)
            audioEnabled = true
        }
        writeParameterSets(force = true)
    }

    /** @param ptsUs 由该 track 的 RTP 时间戳换算出的绝对微秒值。 */
    fun writeVideo(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        if (length <= 0) return
        val nals = AnnexB.split(data, offset, length)
        nals.forEach { nal ->
            when (nal.type) {
                H264_SPS -> videoTrack?.sps = nal.data
                H264_PPS -> videoTrack?.pps = nal.data
            }
        }
        val vcl = nals.filter { it.type in 1..5 }
        if (vcl.isEmpty()) return

        if (!videoStarted && nals.any { isIntraFrame(it) }) {
            videoStarted = true
            // 以首个可解码画面为视频时间基准。
            videoRtpBaseUs = ptsUs
        }
        if (!videoStarted) return

        val current = pending
        if (current != null && current.ptsUs != ptsUs) flushVideoAccessUnit()
        if (pending == null) {
            pending = PendingAu(ptsUs, ArrayList())
        }
        pending!!.nals.addAll(vcl)
        bytesWritten += length
    }

    private fun flushVideoAccessUnit() {
        val au = pending ?: return
        pending = null
        val output = videoOutput ?: return
        val pts = (au.ptsUs - videoRtpBaseUs).coerceAtLeast(0L)
        writeParameterSets(force = false)
        for (nal in au.nals) {
            output.write(AnnexB.withStartCode(nal.data))
        }
        synchronized(videoPtsList) {
            videoPtsList.add(pts)
        }
        videoSamples++
    }

    private fun writeParameterSets(force: Boolean) {
        if (!force && sentParameterSets) return
        val track = videoTrack ?: return
        val sps = track.sps ?: return
        val pps = track.pps ?: return
        val output = videoOutput ?: return
        output.write(AnnexB.withStartCode(sps))
        output.write(AnnexB.withStartCode(pps))
        sentParameterSets = true
    }

    /** @param ptsUs 由音频 track 采样率换算出的绝对微秒值。 */
    fun writeAudio(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        val track = audioTrack ?: return
        val output = audioOutput ?: return
        if (length <= 0) return
        // 视频首个关键帧之前的音频没有对应画面，直接丢弃以保证起始同步。
        if (!videoStarted) return

        val sample = data.copyOfRange(offset, offset + length)
        val adts = AdtsAac.makeHeader(track.sampleRateHz, track.channels, sample.size) ?: return
        if (!audioRtpBaseSet) {
            audioRtpBaseSet = true
            audioRtpBaseUs = ptsUs
        }
        val pts = (ptsUs - audioRtpBaseUs).coerceAtLeast(0L)
        output.write(adts)
        output.write(sample)
        synchronized(audioPtsList) {
            audioPtsList.add(pts)
        }
        audioSamples++
        bytesWritten += sample.size + adts.size
    }

    /**
     * IDR 或 I-slice 都视为可起始的画面。部分摄像头使用开放 GOP，
     * 只发非 IDR 的 I 帧，若只认 IDR 会永远无法开始录制。
     */
    private fun isIntraFrame(nal: AnnexB.Nal): Boolean = Companion.isIntraFrame(nal)

    fun flush() {
        runCatching { videoOutput?.flush() }
        runCatching { audioOutput?.flush() }
    }

    override fun close() {
        runCatching { flushVideoAccessUnit() }
        runCatching {
            val v = synchronized(videoPtsList) { videoPtsList.toList() }
            val a = synchronized(audioPtsList) { audioPtsList.toList() }
            val deltas = v.zipWithNext { x, y -> y - x }
            android.util.Log.i(
                "RawStreamRecorder",
                "close video=${v.size} audio=${a.size} " +
                    "spanV=${(v.lastOrNull() ?: 0) / 1000}ms spanA=${(a.lastOrNull() ?: 0) / 1000}ms " +
                    "gaps=${deltas.count { it > 60_000L }}"
            )
        }
        runCatching { videoOutput?.flush() }
        runCatching { videoOutput?.close() }
        runCatching { audioOutput?.flush() }
        runCatching { audioOutput?.close() }
        videoOutput = null
        audioOutput = null
    }

    companion object {
        private const val H264_SLICE = 1
        private const val H264_IDR = 5
        private const val H264_SPS = 7
        private const val H264_PPS = 8

        /** 该访问单元是否包含可独立解码的 I 帧，用于决定能否在此处切段。 */
        fun containsIntraFrame(data: ByteArray, offset: Int, length: Int): Boolean =
            AnnexB.split(data, offset, length).any { isIntraFrame(it) }

        private fun isIntraFrame(nal: AnnexB.Nal): Boolean {
            if (nal.type == H264_IDR) return true
            if (nal.type != H264_SLICE) return false
            val cursor = readUe(nal.data, 8) ?: return false
            val sliceType = readUe(nal.data, cursor.second) ?: return false
            return sliceType.first == 2 || sliceType.first == 7
        }

        /** 返回 (值, 下一个比特位置)；数据不足返回 null。 */
        private fun readUe(data: ByteArray, startBit: Int): Pair<Int, Int>? {
            var pos = startBit
            val totalBits = data.size * 8
            var leadingZeros = 0
            while (pos < totalBits) {
                val bit = (data[pos / 8].toInt() shr (7 - pos % 8)) and 1
                pos++
                if (bit == 1) break
                leadingZeros++
                if (leadingZeros > 20) return null
            }
            var value = 0
            repeat(leadingZeros) {
                if (pos >= totalBits) return null
                val bit = (data[pos / 8].toInt() shr (7 - pos % 8)) and 1
                value = (value shl 1) or bit
                pos++
            }
            return ((1 shl leadingZeros) - 1 + value) to pos
        }
    }
}
