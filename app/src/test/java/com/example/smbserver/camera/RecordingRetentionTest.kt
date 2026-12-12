package com.example.smbserver.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RecordingRetentionTest {

    private val now = 1_700_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val megabyte = 1024L * 1024

    @Test
    fun deletesExpiredRecordingsOnly() {
        val expired = recording(now - 10 * day, 100)
        val yesterday = recording(now - day, 100)
        val latest = recording(now - 1_000, 100)
        val settings = RecordingSettings(
            segmentMinutes = 0,
            segmentMegabytes = 0,
            retentionDays = 5,
            retentionMegabytes = 0
        )

        val plan = RecordingStorage.planRetention(listOf(latest, expired, yesterday), now, settings)

        assertEquals(listOf(expired), plan)
    }

    @Test
    fun deletesOldestUntilCapacityFitsButKeepsNewest() {
        val oldest = recording(now - 3_000, 60 * megabyte)
        val middle = recording(now - 2_000, 60 * megabyte)
        val newest = recording(now - 1_000, 60 * megabyte)
        val settings = RecordingSettings(
            segmentMinutes = 0,
            segmentMegabytes = 0,
            retentionDays = 0,
            retentionMegabytes = 100
        )

        val plan = RecordingStorage.planRetention(listOf(newest, oldest, middle), now, settings)

        assertEquals(listOf(oldest, middle), plan)
    }

    @Test
    fun capacityLimitNeverDeletesTheOnlyRecording() {
        val only = recording(now - 30 * day, 500 * megabyte)
        val settings = RecordingSettings(
            segmentMinutes = 0,
            segmentMegabytes = 0,
            retentionDays = 0,
            retentionMegabytes = 1
        )

        assertTrue(RecordingStorage.planRetention(listOf(only), now, settings).isEmpty())
    }

    @Test
    fun expiredRecordingIsDeletedEvenIfItIsTheOnlyOne() {
        val only = recording(now - 30 * day, 500 * megabyte)
        val settings = RecordingSettings(
            segmentMinutes = 0,
            segmentMegabytes = 0,
            retentionDays = 1,
            retentionMegabytes = 0
        )

        assertEquals(listOf(only), RecordingStorage.planRetention(listOf(only), now, settings))
    }

    @Test
    fun disabledPolicyDeletesNothing() {
        val old = recording(now - 100 * day, 500 * megabyte)
        val settings = RecordingSettings(
            segmentMinutes = 0,
            segmentMegabytes = 0,
            retentionDays = 0,
            retentionMegabytes = 0
        )

        assertTrue(RecordingStorage.planRetention(listOf(old), now, settings).isEmpty())
    }

    private fun recording(startedAtMs: Long, sizeBytes: Long) = RecordingFile(
        file = File("/test/${startedAtMs}.mp4"),
        shareName = "smbtest",
        startedAtEpochMs = startedAtMs,
        sizeBytes = sizeBytes
    )
}
