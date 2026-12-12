package com.example.smbserver.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdtsAacTest {

    @Test
    fun header_44100_mono_matchesAdtsLayout() {
        val header = AdtsAac.makeHeader(44_100, 1, 100)!!
        assertEquals(7, header.size)
        // Syncword 12 位全 1，MPEG-4，无 CRC。
        assertEquals(0xFF, header[0].toInt() and 0xFF)
        assertEquals(0xF1, header[1].toInt() and 0xFF)
        // profile=1(AAC LC)、采样率索引 4、声道 1。
        assertEquals(1, (header[2].toInt() and 0xFF) shr 6)
        assertEquals(4, ((header[2].toInt() and 0xFF) shr 2) and 0x0F)
        assertEquals(1, (((header[2].toInt() and 0xFF) and 0x01) shl 2) or
            ((header[3].toInt() and 0xFF) shr 6))
        // 帧长度 = payload + 7 字节头。
        val frameLength = ((header[3].toInt() and 0x03) shl 11) or
            ((header[4].toInt() and 0xFF) shl 3) or
            ((header[5].toInt() and 0xFF) shr 5)
        assertEquals(107, frameLength)
    }

    @Test
    fun header_unsupportedSampleRate_returnsNull() {
        assertNull(AdtsAac.makeHeader(37_000, 1, 100))
    }

    @Test
    fun annexB_splitAndNormalize() {
        val nal1 = byteArrayOf(0x65, 0x11, 0x22)
        val nal2 = byteArrayOf(0x41, 0x33)
        val stream = byteArrayOf(
            0, 0, 0, 1, *nal1,
            0, 0, 1, *nal2
        )
        val nals = AnnexB.split(stream, 0, stream.size)
        assertEquals(2, nals.size)
        assertEquals(5, nals[0].type)
        assertEquals(1, nals[1].type)
        assertArrayEquals(nal1, nals[0].data)
        assertArrayEquals(nal2, nals[1].data)
        assertTrue(AnnexB.withStartCode(nal2).let {
            it.size == 6 && it[0].toInt() == 0 && it[3].toInt() == 1
        })
    }
}
