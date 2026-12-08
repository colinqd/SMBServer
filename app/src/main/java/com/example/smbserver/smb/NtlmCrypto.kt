package com.example.smbserver.smb

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * NTLM 认证的密码学部分。
 *
 * 只用于 SMB2 会话建立：把用户口令派生成 NT Hash（MD4）并校验客户端发来的
 * NTLMv2 响应。MD4 不在 Android 的 MessageDigest 里，因此手写一份。
 */
internal object NtlmCrypto {

    const val NTLMSSP_SIGNATURE = "NTLMSSP\u0000"

    /** NT Hash = MD4(UTF-16LE(password))，返回 16 字节。 */
    fun ntHash(password: String): ByteArray = md4(password.toByteArray(Charsets.UTF_16LE))

    fun ntHashHex(password: String): String = ntHash(password).toHex()

    /**
     * 校验 NTLMv2 响应。
     *
     * @param ntHash 已存的 NT Hash
     * @param userName 客户端上报的用户名
     * @param domain 客户端上报的域
     * @param ntResponse NTLMv2 响应（至少 16+字节）
     * @param serverChallenge 服务端发出的 8 字节挑战
     * @return 成功时返回 SessionBaseKey（16 字节），否则 null
     */
    fun verifyNtlmV2(
        ntHash: ByteArray,
        userName: String,
        domain: String,
        ntResponse: ByteArray,
        serverChallenge: ByteArray
    ): ByteArray? {
        if (ntResponse.size < 24) return null

        val ntProof = ntResponse.copyOfRange(0, 16)
        val blob = ntResponse.copyOfRange(16, ntResponse.size)

        // NTLMv2 hash = HMAC-MD5(NtHash, UPPER(user) + domain)
        val v2Hash = hmacMd5(ntHash, (userName.uppercase() + domain).toByteArray(Charsets.UTF_16LE))

        // expected = HMAC-MD5(v2Hash, serverChallenge || blob)
        val message = ByteArray(serverChallenge.size + blob.size)
        System.arraycopy(serverChallenge, 0, message, 0, serverChallenge.size)
        System.arraycopy(blob, 0, message, serverChallenge.size, blob.size)
        val expected = hmacMd5(v2Hash, message)

        if (!MessageDigest.isEqual(expected, ntProof)) return null

        // SessionBaseKey = HMAC-MD5(v2Hash, ntProofStr)
        return hmacMd5(v2Hash, ntProof)
    }

    /** 校验 NTLMv1 响应（兼容旧客户端）：24 字节 = 3 个 DES 块，密钥为 NT Hash 补全到 21 字节。 */
    fun verifyNtlmV1(
        ntHash: ByteArray,
        ntResponse: ByteArray,
        serverChallenge: ByteArray
    ): ByteArray? {
        if (ntResponse.size != 24 || ntHash.size < 16) return null

        val keyMaterial = ByteArray(21)
        System.arraycopy(ntHash, 0, keyMaterial, 0, 16)

        val expected = ByteArray(24)
        for (block in 0 until 3) {
            val key = keyMaterial.copyOfRange(block * 7, block * 7 + 7)
            val encrypted = desEncrypt(key, serverChallenge) ?: return null
            System.arraycopy(encrypted, 0, expected, block * 8, 8)
        }
        return if (MessageDigest.isEqual(expected, ntResponse)) ntHash.copyOf(16) else null
    }

    fun hmacMd5(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(key, "HmacMD5"))
        return mac.doFinal(message)
    }

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (b in this@toHex) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }

    // ---------------------------------------------------------------- MD4

    /** RFC 1320 MD4。 */
    fun md4(input: ByteArray): ByteArray {
        val padded = pad(input)
        val a0 = 0x67452301
        val b0 = -0x10325477 // 0xEFCDAB89
        val c0 = -0x67452302 // 0x98BADCFE
        val d0 = 0x10325476

        var a = a0
        var b = b0
        var c = c0
        var d = d0
        val x = IntArray(16)

        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) {
                val p = offset + i * 4
                x[i] = (padded[p].toInt() and 0xFF) or
                    ((padded[p + 1].toInt() and 0xFF) shl 8) or
                    ((padded[p + 2].toInt() and 0xFF) shl 16) or
                    ((padded[p + 3].toInt() and 0xFF) shl 24)
            }

            val aa = a
            val bb = b
            val cc = c
            val dd = d

            // Round 1
            a = rotl(a + f(b, c, d) + x[0], 3)
            d = rotl(d + f(a, b, c) + x[1], 7)
            c = rotl(c + f(d, a, b) + x[2], 11)
            b = rotl(b + f(c, d, a) + x[3], 19)
            a = rotl(a + f(b, c, d) + x[4], 3)
            d = rotl(d + f(a, b, c) + x[5], 7)
            c = rotl(c + f(d, a, b) + x[6], 11)
            b = rotl(b + f(c, d, a) + x[7], 19)
            a = rotl(a + f(b, c, d) + x[8], 3)
            d = rotl(d + f(a, b, c) + x[9], 7)
            c = rotl(c + f(d, a, b) + x[10], 11)
            b = rotl(b + f(c, d, a) + x[11], 19)
            a = rotl(a + f(b, c, d) + x[12], 3)
            d = rotl(d + f(a, b, c) + x[13], 7)
            c = rotl(c + f(d, a, b) + x[14], 11)
            b = rotl(b + f(c, d, a) + x[15], 19)

            // Round 2
            a = rotl(a + g(b, c, d) + x[0] + 0x5A827999, 3)
            d = rotl(d + g(a, b, c) + x[4] + 0x5A827999, 5)
            c = rotl(c + g(d, a, b) + x[8] + 0x5A827999, 9)
            b = rotl(b + g(c, d, a) + x[12] + 0x5A827999, 13)
            a = rotl(a + g(b, c, d) + x[1] + 0x5A827999, 3)
            d = rotl(d + g(a, b, c) + x[5] + 0x5A827999, 5)
            c = rotl(c + g(d, a, b) + x[9] + 0x5A827999, 9)
            b = rotl(b + g(c, d, a) + x[13] + 0x5A827999, 13)
            a = rotl(a + g(b, c, d) + x[2] + 0x5A827999, 3)
            d = rotl(d + g(a, b, c) + x[6] + 0x5A827999, 5)
            c = rotl(c + g(d, a, b) + x[10] + 0x5A827999, 9)
            b = rotl(b + g(c, d, a) + x[14] + 0x5A827999, 13)
            a = rotl(a + g(b, c, d) + x[3] + 0x5A827999, 3)
            d = rotl(d + g(a, b, c) + x[7] + 0x5A827999, 5)
            c = rotl(c + g(d, a, b) + x[11] + 0x5A827999, 9)
            b = rotl(b + g(c, d, a) + x[15] + 0x5A827999, 13)

            // Round 3
            a = rotl(a + h(b, c, d) + x[0] + 0x6ED9EBA1, 3)
            d = rotl(d + h(a, b, c) + x[8] + 0x6ED9EBA1, 9)
            c = rotl(c + h(d, a, b) + x[4] + 0x6ED9EBA1, 11)
            b = rotl(b + h(c, d, a) + x[12] + 0x6ED9EBA1, 15)
            a = rotl(a + h(b, c, d) + x[2] + 0x6ED9EBA1, 3)
            d = rotl(d + h(a, b, c) + x[10] + 0x6ED9EBA1, 9)
            c = rotl(c + h(d, a, b) + x[6] + 0x6ED9EBA1, 11)
            b = rotl(b + h(c, d, a) + x[14] + 0x6ED9EBA1, 15)
            a = rotl(a + h(b, c, d) + x[1] + 0x6ED9EBA1, 3)
            d = rotl(d + h(a, b, c) + x[9] + 0x6ED9EBA1, 9)
            c = rotl(c + h(d, a, b) + x[5] + 0x6ED9EBA1, 11)
            b = rotl(b + h(c, d, a) + x[13] + 0x6ED9EBA1, 15)
            a = rotl(a + h(b, c, d) + x[3] + 0x6ED9EBA1, 3)
            d = rotl(d + h(a, b, c) + x[11] + 0x6ED9EBA1, 9)
            c = rotl(c + h(d, a, b) + x[7] + 0x6ED9EBA1, 11)
            b = rotl(b + h(c, d, a) + x[15] + 0x6ED9EBA1, 15)

            a += aa
            b += bb
            c += cc
            d += dd
            offset += 64
        }

        val out = ByteArray(16)
        writeIntLE(out, 0, a)
        writeIntLE(out, 4, b)
        writeIntLE(out, 8, c)
        writeIntLE(out, 12, d)
        return out
    }

    private fun f(x: Int, y: Int, z: Int) = (x and y) or (x.inv() and z)
    private fun g(x: Int, y: Int, z: Int) = (x and y) or (x and z) or (y and z)
    private fun h(x: Int, y: Int, z: Int) = x xor y xor z
    private fun rotl(value: Int, bits: Int) = (value shl bits) or (value ushr (32 - bits))

    private fun pad(input: ByteArray): ByteArray {
        val padLen = (input.size + 8) / 64 * 64 + 64 - input.size
        val out = ByteArray(input.size + padLen)
        System.arraycopy(input, 0, out, 0, input.size)
        out[input.size] = 0x80.toByte()
        val bitLen = input.size.toLong() * 8
        for (i in 0 until 8) {
            out[out.size - 8 + i] = ((bitLen ushr (8 * i)) and 0xFF).toByte()
        }
        return out
    }

    private fun writeIntLE(target: ByteArray, offset: Int, value: Int) {
        target[offset] = value.toByte()
        target[offset + 1] = (value ushr 8).toByte()
        target[offset + 2] = (value ushr 16).toByte()
        target[offset + 3] = (value ushr 24).toByte()
    }

    // ---------------------------------------------------------------- DES

    /** NTLMv1 的 DES 块：7 字节密钥（带奇偶校验）+ 8 字节明文。 */
    private fun desEncrypt(key: ByteArray, data: ByteArray): ByteArray? {
        return try {
            val cipher = javax.crypto.Cipher.getInstance("DES/ECB/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, SecretKeySpec(expandDesKey(key), "DES"))
            cipher.doFinal(data.copyOf(8))
        } catch (e: Exception) {
            null
        }
    }

    private fun expandDesKey(raw: ByteArray): ByteArray {
        val key = ByteArray(8)
        System.arraycopy(raw, 0, key, 0, 7)
        key[7] = 0
        // 修正奇偶校验位
        for (i in 0 until 8) {
            var b = key[i].toInt() and 0xFE
            var parity = 0
            var v = b
            while (v != 0) {
                parity = parity xor (v and 1)
                v = v ushr 1
            }
            if (parity == 0) b = b or 1
            key[i] = b.toByte()
        }
        return key
    }
}
