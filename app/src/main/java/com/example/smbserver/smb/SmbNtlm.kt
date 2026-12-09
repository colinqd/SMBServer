package com.example.smbserver.smb

/**
 * NTLMSSP 报文解析与构造，以及 SMB2 会话建立用的最小 SPNEGO 包装。
 *
 * 说明：SMB2 的 SESSION_SETUP 安全缓冲区是 SPNEGO（GSS-API）包，
 * 真正的认证在里面的 NTLMSSP 消息里。SPNEGO 解析只做一件事：
 * 定位 "NTLMSSP\0" 签名并取其后的整段作为 NTLMSSP 消息，
 * 因为 mechToken 总是位于包的尾部。
 */
internal object SmbNtlm {

    private const val MSG_NEGOTIATE = 1
    private const val MSG_CHALLENGE = 2
    private const val MSG_AUTHENTICATE = 3

    // NTLMSSP NegotiateFlags
    private const val FLAG_UNICODE = 0x00000001
    private const val FLAG_REQUEST_TARGET = 0x00000004
    private const val FLAG_NTLM = 0x00000200
    private const val FLAG_ALWAYS_SIGN = 0x00008000
    private const val FLAG_EXTENDED_SESSION_SECURITY = 0x00080000
    private const val FLAG_TARGET_INFO = 0x00800000
    private const val FLAG_VERSION = 0x02000000
    private const val FLAG_128 = 0x20000000
    private const val FLAG_56 = 0x80000000.toInt()

    // NTLMSSP 版本号：10.0.19041，仅作信息展示
    private val VERSION = byteArrayOf(0x0A, 0x00, 0x4A, 0x38, 0x00, 0x00, 0x00, 0x0F)

    /** 从 SPNEGO / 原生 NTLMSSP 安全缓冲区里取出 NTLMSSP 消息。 */
    fun extractNtlmMessage(blob: ByteArray): ByteArray? {
        if (blob.isEmpty()) return null
        val sig = NtlmCrypto.NTLMSSP_SIGNATURE.toByteArray(Charsets.ISO_8859_1)
        val index = indexOf(blob, sig)
        if (index >= 0) return blob.copyOfRange(index, blob.size)
        return null
    }

    fun messageType(message: ByteArray): Int {
        if (message.size < 12) return -1
        return readIntLE(message, 8)
    }

    fun isNegotiate(message: ByteArray): Boolean = messageType(message) == MSG_NEGOTIATE

    fun isAuthenticate(message: ByteArray): Boolean = messageType(message) == MSG_AUTHENTICATE

    /** 解析 NTLMSSP AUTHENTICATE 消息。 */
    fun parseAuthenticate(message: ByteArray): AuthenticateMessage? {
        if (message.size < 52 || !isAuthenticate(message)) return null
        return try {
            AuthenticateMessage(
                lmResponse = readSecurityBuffer(message, 12),
                ntResponse = readSecurityBuffer(message, 20),
                domain = readSecurityBuffer(message, 28).toString(Charsets.UTF_16LE),
                userName = readSecurityBuffer(message, 36).toString(Charsets.UTF_16LE),
                workstation = readSecurityBuffer(message, 44).toString(Charsets.UTF_16LE),
                negotiatedFlags = readIntLE(message, 60)
            )
        } catch (e: Exception) {
            null
        }
    }

    data class AuthenticateMessage(
        val lmResponse: ByteArray,
        val ntResponse: ByteArray,
        val domain: String,
        val userName: String,
        val workstation: String,
        val negotiatedFlags: Int
    )

    /** 构造 NTLMSSP CHALLENGE 消息。 */
    fun buildChallenge(serverChallenge: ByteArray, domain: String, serverName: String): ByteArray {
        val targetName = domain.toByteArray(Charsets.UTF_16LE)
        val targetInfo = buildTargetInfo(domain, serverName)

        val flags = FLAG_UNICODE or FLAG_REQUEST_TARGET or FLAG_NTLM or FLAG_ALWAYS_SIGN or
            FLAG_EXTENDED_SESSION_SECURITY or FLAG_TARGET_INFO or FLAG_VERSION or FLAG_128 or FLAG_56

        val header = LeBuf(64)
        header.bytes(NtlmCrypto.NTLMSSP_SIGNATURE.toByteArray(Charsets.ISO_8859_1))
        header.u32(MSG_CHALLENGE)
        // TargetNameFields
        header.u16(targetName.size).u16(targetName.size).u32(56)
        header.u32(flags)
        header.bytes(serverChallenge)
        header.zeros(8) // Reserved
        // TargetInfoFields
        header.u16(targetInfo.size).u16(targetInfo.size).u32(56 + targetName.size)
        header.bytes(VERSION)
        header.bytes(targetName)
        header.bytes(targetInfo)
        return header.toByteArray()
    }

    private fun buildTargetInfo(domain: String, serverName: String): ByteArray {
        val buf = LeBuf(64)
        fun av(id: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_16LE)
            buf.u16(id).u16(bytes.size).bytes(bytes)
        }
        av(2, domain)            // MsvAvNbDomainName
        av(1, serverName)        // MsvAvNbComputerName
        av(4, domain)            // MsvAvDnsDomainName
        av(3, serverName)        // MsvAvDnsComputerName

        // MsvAvTimestamp
        buf.u16(7).u16(8).u64(Smb2.toFileTime(System.currentTimeMillis()))
        buf.u16(0).u16(0)        // MsvAvEOL
        return buf.toByteArray()
    }

    // ---------------------------------------------------------------- SPNEGO

    private val NTLM_OID = byteArrayOf(0x06, 0x0A, 0x2B, 0x06, 0x01, 0x04, 0x01, 0x82.toByte(), 0x37, 0x02, 0x02, 0x0A)
    private val SPNEGO_OID = byteArrayOf(0x06, 0x06, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x02)

    /**
     * NEGOTIATE 应答里的 SPNEGO NegTokenInit：GSS-API InitialContextToken 包住
     * NegTokenInit，mechTypes 只列 NTLMSSP。
     */
    fun spnegoNegotiateBlob(): ByteArray {
        // NegTokenInit ::= SEQUENCE { mechTypes [0] MechTypeList, ... }
        // MechTypeList ::= SEQUENCE OF MechType，所以 [0] 内只能有一层 SEQUENCE。
        val mechList = derSequence(NTLM_OID)
        val mechTypes = derTagged(0, mechList)
        val negTokenInit = derSequence(mechTypes)

        val inner = LeBuf(64)
        inner.bytes(SPNEGO_OID)
        // GSS-API InitialContextToken 的第二个字段是 innerContextToken，
        // SPNEGO 里固定是 CHOICE 的 negTokenInit [0]（显式标签），
        // 即 0x60 { OID, [0] { SEQUENCE { ... } } }。缺了这层 [0] 时
        // jcifs-ng 会在 NegTokenInit.parse 里把 SEQUENCE 强转成 ASN1TaggedObject 而抛异常。
        inner.bytes(derTagged(0, negTokenInit))
        return der(0x60, inner.toByteArray()) // GSS-API InitialContextToken
    }

    /**
     * SESSION_SETUP 的 SPNEGO 应答：NegTokenResp。
     *
     * @param negState 0=accept-completed, 1=accept-incomplete
     * @param responseToken 需要携带的 NTLMSSP 消息（ challenged 时）
     */
    fun spnegoResponse(negState: Int, responseToken: ByteArray?): ByteArray {
        val body = LeBuf(256)
        body.bytes(derTagged(0, derEnumerated(negState)))
        if (responseToken != null) {
            body.bytes(derTagged(1, NTLM_OID))
            body.bytes(derTagged(2, derOctetString(responseToken)))
        }
        return derTagged(1, derSequence(body.toByteArray())) // [1] NegTokenResp
    }

    // ------------------------------------------------------------ DER 工具

    private fun derLength(length: Int): ByteArray = when {
        length < 0x80 -> byteArrayOf(length.toByte())
        length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
        length < 0x10000 -> byteArrayOf(0x82.toByte(), (length ushr 8).toByte(), length.toByte())
        else -> byteArrayOf(
            0x83.toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte()
        )
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = LeBuf(content.size + 6)
        out.u8(tag)
        out.bytes(derLength(content.size))
        out.bytes(content)
        return out.toByteArray()
    }

    private fun derSequence(content: ByteArray) = der(0x30, content)

    private fun derEnumerated(value: Int) = der(0x0A, byteArrayOf(value.toByte()))

    private fun derOctetString(content: ByteArray) = der(0x04, content)

    private fun derTagged(tag: Int, content: ByteArray) = der(0xA0 or tag, content)

    // ------------------------------------------------------------ 基础工具

    private fun readSecurityBuffer(message: ByteArray, offset: Int): ByteArray {
        val length = readShortLE(message, offset)
        val dataOffset = readIntLE(message, offset + 4)
        if (length <= 0) return ByteArray(0)
        val end = minOf(dataOffset + length, message.size)
        if (dataOffset >= end) return ByteArray(0)
        return message.copyOfRange(dataOffset, end)
    }

    private fun readShortLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun readIntLE(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
