package com.example.smbserver.smb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SMB 2.1 报文签名（HMAC-SHA256）的单元测试。
 *
 * 参考向量由 .NET HMACSHA256 对「0x00..0x3F 且 48..63 归零」的 64 字节报文、
 * 密钥 0x00..0x0F 计算得出，确保实现与标准算法一致。
 */
class SmbSigningTest {

    private val key = ByteArray(16) { it.toByte() }

    /** 构造一个 64 字节 SMB2 头，Signature 域先填非零值以验证签名前会被清零。 */
    private fun header(): ByteArray = ByteArray(64) { it.toByte() }

    @Test
    fun `签名结果与参考向量一致`() {
        val signed = SmbSigning.sign(header(), key)
        val expected = hex("c3ce002dbc43b91e0ef678a6c92d6a5b")
        assertArrayEquals(expected, signed.copyOfRange(48, 64))
    }

    @Test
    fun `签名可被自身校验通过`() {
        assertTrue(SmbSigning.verify(SmbSigning.sign(header(), key), key))
    }

    @Test
    fun `篡改报文后校验失败`() {
        val signed = SmbSigning.sign(header(), key)
        signed[30] = (signed[30].toInt() xor 0xFF).toByte()
        assertFalse(SmbSigning.verify(signed, key))
    }

    @Test
    fun `篡改签名后校验失败`() {
        val signed = SmbSigning.sign(header(), key)
        signed[48] = (signed[48].toInt() xor 0x01).toByte()
        assertFalse(SmbSigning.verify(signed, key))
    }

    @Test
    fun `不同密钥产生不同签名`() {
        val other = ByteArray(16) { (it + 1).toByte() }
        val a = SmbSigning.sign(header(), key)
        val b = SmbSigning.sign(header(), other)
        assertFalse(a.contentEquals(b))
    }

    private fun hex(text: String): ByteArray =
        ByteArray(text.length / 2) { i -> text.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}
