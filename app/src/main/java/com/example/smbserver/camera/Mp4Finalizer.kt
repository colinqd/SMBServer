package com.example.smbserver.camera

import android.util.Log
import org.mp4parser.muxer.FileDataSourceImpl
import org.mp4parser.muxer.Movie
import org.mp4parser.muxer.Track
import org.mp4parser.muxer.tracks.AACTrackImpl
import org.mp4parser.muxer.tracks.h264.H264TrackImpl
import java.io.File
import java.io.FileOutputStream

object Mp4Finalizer {

    private const val TAG = "Mp4Finalizer"
    private const val MAX_DELAY_US = 2_000_000L
    /** SR 推导的轨间起始偏移超过该值时视为异常，回退为逐轨首样本对齐。 */
    private const val MAX_START_SKEW_US = 2_000_000L

    data class Result(val success: Boolean, val audioIncluded: Boolean)

    /** RTCP SR 提供的 NTP↔RTP 映射，单位均为微秒。 */
    data class SenderReport(val ntpUs: Long, val rtpUs: Long)

    /**
     * 先尝试带 AAC；音频容器解析失败时自动回退为纯视频，不让整段录像丢失。
     * [videoPtsUs]/[audioPtsUs] 为基于 RTP 时间戳的样本相对时间，用于修正逐帧时长；
     * [videoSr]/[audioSr] 与两条 track 的首样本 RTP 时间一起把两轨映射到同一 NTP 时间轴。
     */
    fun finalize(
        videoFile: File,
        audioFile: File?,
        outputFile: File,
        videoPtsUs: List<Long> = emptyList(),
        audioPtsUs: List<Long> = emptyList(),
        videoSr: SenderReport? = null,
        audioSr: SenderReport? = null,
        videoBaseUs: Long = 0L,
        audioBaseUs: Long = 0L
    ): Result {
        if (!videoFile.isFile || videoFile.length() <= 0) return Result(false, false)
        outputFile.delete()
        val hasAudio = audioFile != null && audioFile.isFile && audioFile.length() > 0
        val (videoDelayUs, audioDelayUs) =
            startDelays(videoSr, audioSr, videoBaseUs, audioBaseUs, hasAudio)
        if (hasAudio &&
            tryMux(videoFile, audioFile, outputFile, videoPtsUs, audioPtsUs, videoDelayUs, audioDelayUs)
        ) {
            return Result(true, true)
        }

        outputFile.delete()
        return Result(tryMux(videoFile, null, outputFile, videoPtsUs, emptyList(), 0L, 0L), false)
    }

    /**
     * 用 RTCP SR 把两条 track 的 RTP 时间映射到同一个 NTP 时间轴，得到真实的轨间起始偏移。
     * 只有两轨都有 SR 时才启用；偏移异常或偏离过大时回退为 0。
     */
    private fun startDelays(
        videoSr: SenderReport?,
        audioSr: SenderReport?,
        videoBaseUs: Long,
        audioBaseUs: Long,
        hasAudio: Boolean
    ): Pair<Long, Long> {
        if (!hasAudio) return 0L to 0L
        if (videoSr == null || audioSr == null) {
            Log.i(TAG, "未同时收到两轨 RTCP SR，按逐轨首样本对齐")
            return 0L to 0L
        }
        val videoStartUs = videoSr.ntpUs + (videoBaseUs - videoSr.rtpUs)
        val audioStartUs = audioSr.ntpUs + (audioBaseUs - audioSr.rtpUs)
        val skewUs = audioStartUs - videoStartUs
        if (skewUs > MAX_START_SKEW_US || skewUs < -MAX_START_SKEW_US) {
            Log.w(TAG, "RTCP SR 推导的偏移异常（${skewUs / 1000}ms），回退为逐轨首样本对齐")
            return 0L to 0L
        }
        Log.i(TAG, "RTCP 对齐：音频相对视频偏移 ${skewUs / 1000}ms")
        return if (skewUs >= 0) {
            0L to skewUs.coerceAtMost(MAX_DELAY_US)
        } else {
            (-skewUs).coerceAtMost(MAX_DELAY_US) to 0L
        }
    }

    private fun tryMux(
        videoFile: File,
        audioFile: File?,
        outputFile: File,
        videoPtsUs: List<Long>,
        audioPtsUs: List<Long>,
        videoDelayUs: Long,
        audioDelayUs: Long
    ): Boolean {
        var videoTrack: H264TrackImpl? = null
        var audioTrack: AACTrackImpl? = null
        var timedVideo: Track? = null
        var timedAudio: Track? = null
        return runCatching {
            videoTrack = H264TrackImpl(FileDataSourceImpl(videoFile))
            timedVideo = TimedTrack.wrap(
                videoTrack!!,
                durationsFor(videoPtsUs, videoTrack!!.samples.size, videoTrack!!.trackMetaData.timescale),
                videoDelayUs
            ) ?: videoTrack!!

            val movie = Movie()
            movie.addTrack(timedVideo)

            if (audioFile != null) {
                audioTrack = AACTrackImpl(FileDataSourceImpl(audioFile))
                timedAudio = TimedTrack.wrap(
                    audioTrack!!,
                    durationsFor(audioPtsUs, audioTrack!!.samples.size, audioTrack!!.trackMetaData.timescale),
                    audioDelayUs
                ) ?: audioTrack!!
                movie.addTrack(timedAudio)
            }
            Log.i(
                TAG,
                "mux video=${videoPtsUs.size} audio=${audioPtsUs.size} " +
                    "delay video=${videoDelayUs / 1000}ms audio=${audioDelayUs / 1000}ms"
            )

            val container = AlignedMp4Builder().build(movie)
            FileOutputStream(outputFile).channel.use { channel ->
                container.writeContainer(channel)
            }
            outputFile.isFile && outputFile.length() > 0
        }.getOrElse {
            Log.e(TAG, "mux failed (audio=${audioFile?.name})", it)
            outputFile.delete()
            false
        }.also {
            runCatching { videoTrack?.close() }
            runCatching { audioTrack?.close() }
        }
    }

    /**
     * 由 RTP 时间戳差值计算每个样本在 track timescale 下的时长。
     * 数量不一致或时间戳异常时返回 null，调用方回退到库的固定帧率。
     */
    private fun durationsFor(ptsUs: List<Long>, sampleCount: Int, timescale: Long): LongArray? {
        if (timescale <= 0L || sampleCount < 2 || ptsUs.size != sampleCount) return null
        val durations = LongArray(sampleCount)
        for (i in 0 until sampleCount - 1) {
            val deltaUs = ptsUs[i + 1] - ptsUs[i]
            if (deltaUs <= 0L) return null
            val ticks = (deltaUs * timescale + 500_000L) / 1_000_000L
            durations[i] = ticks.coerceAtLeast(1L)
        }
        durations[sampleCount - 1] = durations[sampleCount - 2]
        return durations
    }
}
