package com.example.smbserver.util

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * 口令哈希工具。
 *
 * 只存储 PBKDF2 派生值，不存明文；存储格式：
 * `pbkdf2$<iterations>$<saltHex>$<hashHex>`
 *
 * 说明：NTLM 服务端校验需要口令的 NT Hash，将在协议层落地时另行处理，
 * 届时可在此处增加 NT Hash 派生，不影响现有校验逻辑。
 */
object PasswordHasher {

    private const val PREFIX = "pbkdf2"
    private const val ALGORITHM = "PBKDF2WithHmacSHA1"
    private const val ITERATIONS = 120_000
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16

    fun hash(password: String): String {
        val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
        val derived = derive(password, salt, ITERATIONS)
        return "$PREFIX\$$ITERATIONS\$${salt.toHex()}\$${derived.toHex()}"
    }

    fun isHashed(stored: String): Boolean = stored.startsWith("$PREFIX\$")

    /** 校验明文口令与存储值是否匹配；兼容旧版本遗留的明文值。 */
    fun verify(password: String, stored: String): Boolean {
        if (stored.isEmpty()) return password.isEmpty()
        if (!isHashed(stored)) return constantTimeEquals(password.toByteArray(), stored.toByteArray())

        val parts = stored.split('$')
        if (parts.size != 4) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        val salt = parts[2].hexToBytes() ?: return false
        val expected = parts[3].hexToBytes() ?: return false
        val actual = derive(password, salt, iterations)
        return MessageDigest.isEqual(actual, expected)
    }

    private fun derive(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_LENGTH_BITS)
        return try {
            SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        a.size == b.size && MessageDigest.isEqual(a, b)

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (byte in this@toHex) {
            val value = byte.toInt() and 0xFF
            append(HEX_CHARS[value ushr 4])
            append(HEX_CHARS[value and 0x0F])
        }
    }

    private fun String.hexToBytes(): ByteArray? {
        if (length % 2 != 0) return null
        val result = ByteArray(length / 2)
        for (i in result.indices) {
            val high = Character.digit(this[i * 2], 16)
            val low = Character.digit(this[i * 2 + 1], 16)
            if (high < 0 || low < 0) return null
            result[i] = ((high shl 4) or low).toByte()
        }
        return result
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
