package com.alexvas.rtsp.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RtcpSenderReportTest {

    @Test
    fun parsesSenderReport() {
        val packet = senderReport(
            ssrc = 0x12345678L,
            ntpSeconds = 3_900_000_000L,
            ntpFraction = 0x80000000L,
            rtpTimestamp = 0x01020304L
        )
        val header = RtpHeaderParser.RtpHeader()

        assertTrue(RtpHeaderParser.fillSenderReport(packet, packet.size, header))
        assertTrue(header.hasSenderReport)
        assertEquals(0x12345678L, header.ssrc)
        assertEquals(0x01020304L, header.timeStamp)
        // (3_900_000_000 - 2_208_988_800) 秒 + 0.5 秒
        assertEquals(1_691_011_200_500_000L, header.ntpTimestampUs)
    }

    @Test
    fun ignoresPacketsWithoutSenderReport() {
        val receiverReport = senderReport(1L, 3_900_000_000L, 0L, 0L)
        receiverReport[1] = 201.toByte()
        val header = RtpHeaderParser.RtpHeader()

        assertFalse(RtpHeaderParser.fillSenderReport(receiverReport, receiverReport.size, header))
        assertFalse(header.hasSenderReport)
    }

    @Test
    fun ignoresInvalidNtpTime() {
        val packet = senderReport(1L, 1_000L, 0L, 0L)
        val header = RtpHeaderParser.RtpHeader()

        assertFalse(RtpHeaderParser.fillSenderReport(packet, packet.size, header))
    }

    /** 构造一个 28 字节、无报告块的 RTCP SR。 */
    private fun senderReport(
        ssrc: Long,
        ntpSeconds: Long,
        ntpFraction: Long,
        rtpTimestamp: Long
    ): ByteArray {
        val packet = ByteArray(28)
        packet[0] = 0x80.toByte()
        packet[1] = 200.toByte()
        packet[2] = 0
        packet[3] = 6
        writeU32(packet, 4, ssrc)
        writeU32(packet, 8, ntpSeconds)
        writeU32(packet, 12, ntpFraction)
        writeU32(packet, 16, rtpTimestamp)
        return packet
    }

    private fun writeU32(target: ByteArray, offset: Int, value: Long) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }
}
