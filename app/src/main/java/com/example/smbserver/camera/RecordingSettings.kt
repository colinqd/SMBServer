package com.example.smbserver.camera

import android.content.Context

/**
 * 录像的全局设置：单段时长/大小达到任一阈值就在下一个 I 帧处切段；
 * 保留策略按天数与总容量清理旧录像，0 表示不限制。
 */
data class RecordingSettings(
    val segmentMinutes: Int = 30,
    val segmentMegabytes: Int = 1024,
    val retentionDays: Int = 7,
    val retentionMegabytes: Int = 20_000
) {
    val segmentationEnabled: Boolean get() = segmentMinutes > 0 || segmentMegabytes > 0
    val segmentMillis: Long get() = segmentMinutes * 60_000L
    val segmentBytes: Long get() = segmentMegabytes * 1024L * 1024L
    val retentionMillis: Long get() = retentionDays * 24L * 3600_000L
    val retentionBytes: Long get() = retentionMegabytes * 1024L * 1024L
}

class RecordingSettingsRepository(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): RecordingSettings = RecordingSettings(
        segmentMinutes = prefs.getInt(KEY_SEGMENT_MINUTES, 30).coerceAtLeast(0),
        segmentMegabytes = prefs.getInt(KEY_SEGMENT_MEGABYTES, 1024).coerceAtLeast(0),
        retentionDays = prefs.getInt(KEY_RETENTION_DAYS, 7).coerceAtLeast(0),
        retentionMegabytes = prefs.getInt(KEY_RETENTION_MEGABYTES, 20_000).coerceAtLeast(0)
    )

    fun save(settings: RecordingSettings): RecordingSettings {
        val normalized = RecordingSettings(
            segmentMinutes = settings.segmentMinutes.coerceAtLeast(0),
            segmentMegabytes = settings.segmentMegabytes.coerceAtLeast(0),
            retentionDays = settings.retentionDays.coerceAtLeast(0),
            retentionMegabytes = settings.retentionMegabytes.coerceAtLeast(0)
        )
        prefs.edit()
            .putInt(KEY_SEGMENT_MINUTES, normalized.segmentMinutes)
            .putInt(KEY_SEGMENT_MEGABYTES, normalized.segmentMegabytes)
            .putInt(KEY_RETENTION_DAYS, normalized.retentionDays)
            .putInt(KEY_RETENTION_MEGABYTES, normalized.retentionMegabytes)
            .apply()
        return normalized
    }

    companion object {
        private const val PREFS_NAME = "camera_recording_settings"
        private const val KEY_SEGMENT_MINUTES = "segment_minutes"
        private const val KEY_SEGMENT_MEGABYTES = "segment_megabytes"
        private const val KEY_RETENTION_DAYS = "retention_days"
        private const val KEY_RETENTION_MEGABYTES = "retention_megabytes"
    }
}
