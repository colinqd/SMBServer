package com.example.smbserver.camera

/** AAC LC 的 7 字节 ADTS 头，无 CRC。 */
object AdtsAac {

    private val SAMPLE_RATES = intArrayOf(
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
        16000, 12000, 11025, 8000, 7350
    )

    /** 采样率不在 ADTS 索引表内时返回 null，避免写出无法解码的音频帧。 */
    fun makeHeader(sampleRate: Int, channels: Int, payloadLength: Int): ByteArray? {
        val frequencyIndex = SAMPLE_RATES.indexOfFirst { it == sampleRate }
        if (frequencyIndex < 0) return null
        val channelConfig = channels.coerceIn(1, 7)
        val frameLength = payloadLength + 7
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(), // MPEG-4, Layer 0, no CRC
            ((1 shl 6) or (frequencyIndex shl 2) or (channelConfig ushr 2)).toByte(),
            (((channelConfig and 3) shl 6) or (frameLength ushr 11)).toByte(),
            ((frameLength ushr 3) and 0xFF).toByte(),
            (((frameLength and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte() // buffer fullness 0x7FF的低6位 + number_of_raw_data_blocks=0
        )
    }
}
