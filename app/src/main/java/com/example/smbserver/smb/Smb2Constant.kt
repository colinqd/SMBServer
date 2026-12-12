package com.example.smbserver.smb

/** SMB2 协议常量（MS-SMB2 / MS-FSCC）与少量工具函数。 */
internal object Smb2 {

    const val HEADER_SIZE = 64
    const val PREAUTH_SIZE = 0

    // 协议签名：FE 'S' 'M' 'B'
    val PROTOCOL_ID = byteArrayOf(0xFE.toByte(), 0x53, 0x4D, 0x42)

    // ------------------------------------------------------------------ Command
    const val CMD_NEGOTIATE = 0x0000
    const val CMD_SESSION_SETUP = 0x0001
    const val CMD_LOGOFF = 0x0002
    const val CMD_TREE_CONNECT = 0x0003
    const val CMD_TREE_DISCONNECT = 0x0004
    const val CMD_CREATE = 0x0005
    const val CMD_CLOSE = 0x0006
    const val CMD_FLUSH = 0x0007
    const val CMD_READ = 0x0008
    const val CMD_WRITE = 0x0009
    const val CMD_LOCK = 0x000A
    const val CMD_IOCTL = 0x000B
    const val CMD_CANCEL = 0x000C
    const val CMD_ECHO = 0x000D
    const val CMD_QUERY_DIRECTORY = 0x000E
    const val CMD_CHANGE_NOTIFY = 0x000F
    const val CMD_QUERY_INFO = 0x0010
    const val CMD_SET_INFO = 0x0011
    const val CMD_OPLOCK_BREAK = 0x0012

    // ------------------------------------------------------------------ Flags
    const val FLAG_SERVER_TO_REDIR = 0x00000001
    const val FLAG_ASYNC_COMMAND = 0x00000002
    const val FLAG_RELATED_OPERATIONS = 0x00000004
    const val FLAG_SIGNED = 0x00000008

    // ------------------------------------------------------------- Negotiate
    const val SIGNING_ENABLED = 0x0001
    const val SIGNING_REQUIRED = 0x0002

    const val DIALECT_2_0_2 = 0x0202
    const val DIALECT_2_1 = 0x0210

    /** SMB 2.??? 通配方言，用于 SMB1 ComNegotiate → SMB2 引导。 */
    const val DIALECT_2_WILDCARD = 0x02FF

    const val GLOBAL_CAP_DFS = 0x00000001
    const val GLOBAL_CAP_LARGE_MTU = 0x00000004

    // ------------------------------------------------------------------ Status
    const val STATUS_SUCCESS = 0x00000000
    const val STATUS_PENDING = 0x00000103
    const val STATUS_NOT_IMPLEMENTED = -1073741822 // 0xC0000002
    const val STATUS_INVALID_HANDLE = -1073741816 // 0xC0000008
    const val STATUS_INVALID_PARAMETER = -1073741811 // 0xC000000D
    const val STATUS_NOT_SUPPORTED = -1073741637 // 0xC00000BB
    const val STATUS_NO_MORE_FILES = -2147483642 // 0x80000006
    const val STATUS_END_OF_FILE = -1073741807 // 0xC0000011
    const val STATUS_MORE_PROCESSING_REQUIRED = -1073741802 // 0xC0000016
    const val STATUS_ACCESS_DENIED = -1073741790 // 0xC0000022
    const val STATUS_OBJECT_NAME_INVALID = -1073741773 // 0xC0000033
    const val STATUS_OBJECT_NAME_NOT_FOUND = -1073741772 // 0xC0000034
    const val STATUS_OBJECT_NAME_COLLISION = -1073741771 // 0xC0000035
    const val STATUS_OBJECT_PATH_NOT_FOUND = -1073741766 // 0xC000003A
    const val STATUS_BUFFER_OVERFLOW = -2147483643 // 0x80000005
    const val STATUS_LOGON_FAILURE = -1073741715 // 0xC000006D
    const val STATUS_BAD_NETWORK_NAME = -1073741620 // 0xC00000CC
    const val STATUS_USER_SESSION_DELETED = -1073741309 // 0xC0000203
    const val STATUS_FILE_CLOSED = -1073741528 // 0xC0000128
    const val STATUS_DIRECTORY_NOT_EMPTY = -1073741567 // 0xC0000101
    const val STATUS_DELETE_PENDING = -1073741738 // 0xC0000056
    const val STATUS_FILE_IS_A_DIRECTORY = -1073741638 // 0xC00000BA
    const val STATUS_NOT_A_DIRECTORY = -1073741565 // 0xC0000103
    const val STATUS_INSUFFICIENT_RESOURCES = -1073741801 // 0xC0000017
    const val STATUS_FS_DRIVER_REQUIRED = -1073740697 // 0xC0000467

    // ------------------------------------------------------------- CreateAction
    const val FILE_SUPERSEDED = 0
    const val FILE_OPENED = 1
    const val FILE_CREATED = 2
    const val FILE_OVERWRITTEN = 3

    // ----------------------------------------------------------- CreateOptions
    const val FILE_DIRECTORY_FILE = 0x00000001
    const val FILE_NON_DIRECTORY_FILE = 0x00000040
    const val FILE_DELETE_ON_CLOSE = 0x00001000

    // --------------------------------------------------------- CreateDisposition
    const val FILE_SUPERSEDE = 0
    const val FILE_OPEN = 1
    const val FILE_CREATE = 2
    const val FILE_OPEN_IF = 3
    const val FILE_OVERWRITE = 4
    const val FILE_OVERWRITE_IF = 5

    // --------------------------------------------------------------- FileAttributes
    const val FILE_ATTRIBUTE_READONLY = 0x00000001
    const val FILE_ATTRIBUTE_DIRECTORY = 0x00000010
    const val FILE_ATTRIBUTE_ARCHIVE = 0x00000020
    const val FILE_ATTRIBUTE_NORMAL = 0x00000080

    // --------------------------------------------------------------- InfoClass
    const val FS_FILE_DIRECTORY_INFORMATION = 0x01
    const val FS_FILE_BASIC_INFORMATION = 0x04
    const val FS_FILE_STANDARD_INFORMATION = 0x05
    const val FS_FILE_INTERNAL_INFORMATION = 0x06
    const val FS_FILE_EA_INFORMATION = 0x07
    const val FS_FILE_ACCESS_INFORMATION = 0x08
    const val FS_FILE_NAME_INFORMATION = 0x09
    const val FS_FILE_ALL_INFORMATION = 0x12
    const val FS_FILE_END_OF_FILE_INFORMATION = 0x14
    const val FS_FILE_POSITION_INFORMATION = 0x0E
    const val FS_FILE_MODE_INFORMATION = 0x10
    const val FS_FILE_ALIGNMENT_INFORMATION = 0x11
    const val FS_FILE_NETWORK_OPEN_INFORMATION = 0x22
    const val FS_FILE_BOTH_DIRECTORY_INFORMATION = 0x03
    const val FS_FILE_ID_BOTH_DIRECTORY_INFORMATION = 0x25
    const val FS_FILE_ID_FULL_DIRECTORY_INFORMATION = 0x26
    const val FS_FILE_FULL_DIRECTORY_INFORMATION = 0x02
    const val FS_FILE_NAMES_INFORMATION = 0x0C
    const val FS_FILE_DISPOSITION_INFORMATION = 0x0D
    const val FS_FILE_RENAME_INFORMATION = 0x0A

    const val FS_VOLUME_INFORMATION = 0x01
    const val FS_SIZE_INFORMATION = 0x03
    const val FS_DEVICE_INFORMATION = 0x04
    const val FS_ATTRIBUTE_INFORMATION = 0x05
    const val FS_FULL_SIZE_INFORMATION = 0x07

    // Windows FILETIME 纪元（1601-01-01）与 Unix 纪元的差，单位毫秒
    private const val EPOCH_DIFF_MILLIS = 11644473600000L

    fun toFileTime(millis: Long): Long {
        if (millis <= 0L) return 0L
        return (millis + EPOCH_DIFF_MILLIS) * 10_000L
    }

    fun fromFileTime(fileTime: Long): Long {
        if (fileTime <= 0L) return 0L
        return fileTime / 10_000L - EPOCH_DIFF_MILLIS
    }
}

/**
 * SMB 2.1 报文签名（HMAC-SHA256）。
 *
 * 签名覆盖整段 SMB2 报文（含头部），计算前把 Signature 域清零，取结果前 16 字节。
 * SMB 3.x 改用 AES-CMAC，本服务端只协商到 2.1，因此只需这一种算法。
 */
internal object SmbSigning {

    const val SIGNATURE_OFFSET = 48
    const val SIGNATURE_LENGTH = 16

    fun compute(message: ByteArray, sessionKey: ByteArray): ByteArray {
        require(message.size >= Smb2.HEADER_SIZE) { "报文长度不足一个 SMB2 头" }
        val blank = message.copyOf()
        java.util.Arrays.fill(blank, SIGNATURE_OFFSET, SIGNATURE_OFFSET + SIGNATURE_LENGTH, 0)
        return NtlmCrypto.hmacSha256(sessionKey, blank).copyOf(SIGNATURE_LENGTH)
    }

    /** 返回带签名的报文副本（不修改入参）。 */
    fun sign(message: ByteArray, sessionKey: ByteArray): ByteArray {
        val signature = compute(message, sessionKey)
        val signed = message.copyOf()
        System.arraycopy(signature, 0, signed, SIGNATURE_OFFSET, SIGNATURE_LENGTH)
        return signed
    }

    fun verify(message: ByteArray, sessionKey: ByteArray): Boolean {
        if (message.size < Smb2.HEADER_SIZE) return false
        val actual = message.copyOfRange(SIGNATURE_OFFSET, SIGNATURE_OFFSET + SIGNATURE_LENGTH)
        return java.security.MessageDigest.isEqual(compute(message, sessionKey), actual)
    }
}

/** 小端字节缓冲，用于拼装 SMB2 响应体。 */
internal class LeBuf(initial: Int = 128) {

    private var buf = ByteArray(initial)
    private var len = 0

    val size: Int get() = len

    private fun ensure(extra: Int) {
        if (len + extra > buf.size) {
            var newSize = buf.size * 2
            while (newSize < len + extra) newSize *= 2
            buf = buf.copyOf(newSize)
        }
    }

    fun u8(value: Int): LeBuf {
        ensure(1)
        buf[len++] = value.toByte()
        return this
    }

    fun u16(value: Int): LeBuf {
        ensure(2)
        buf[len++] = value.toByte()
        buf[len++] = (value ushr 8).toByte()
        return this
    }

    fun u32(value: Long): LeBuf {
        u16((value and 0xFFFF).toInt())
        u16(((value ushr 16) and 0xFFFF).toInt())
        return this
    }

    fun u32(value: Int): LeBuf = u32(value.toLong() and 0xFFFFFFFFL)

    fun u64(value: Long): LeBuf {
        u32(value and 0xFFFFFFFFL)
        u32((value ushr 32) and 0xFFFFFFFFL)
        return this
    }

    fun bytes(data: ByteArray): LeBuf {
        ensure(data.size)
        System.arraycopy(data, 0, buf, len, data.size)
        len += data.size
        return this
    }

    fun zeros(count: Int): LeBuf {
        ensure(count)
        len += count
        return this
    }

    fun utf16(text: String): LeBuf = bytes(text.toByteArray(Charsets.UTF_16LE))

    fun setU16(offset: Int, value: Int) {
        buf[offset] = value.toByte()
        buf[offset + 1] = (value ushr 8).toByte()
    }

    fun setU32(offset: Int, value: Long) {
        setU16(offset, (value and 0xFFFF).toInt())
        setU16(offset + 2, ((value ushr 16) and 0xFFFF).toInt())
    }

    fun toByteArray(): ByteArray = buf.copyOf(len)
}

/** 小端只读游标，用于解析请求。 */
internal class SmbReq(private val data: ByteArray, private val base: Int, var limit: Int) {

    var position: Int = base

    fun u8(): Int {
        check(position + 1 <= limit)
        return data[position++].toInt() and 0xFF
    }

    fun u16(): Int {
        check(position + 2 <= limit)
        val v = (data[position].toInt() and 0xFF) or ((data[position + 1].toInt() and 0xFF) shl 8)
        position += 2
        return v
    }

    fun u32(): Long {
        val lo = u16().toLong()
        val hi = u16().toLong()
        return lo or (hi shl 16)
    }

    fun u64(): Long {
        val lo = u32()
        val hi = u32()
        return lo or (hi shl 32)
    }

    fun skip(count: Int) {
        position += count
    }

    fun seek(pos: Int) {
        position = pos
    }

    fun bytes(count: Int): ByteArray {
        val end = minOf(position + count, limit)
        val out = data.copyOfRange(position, end)
        position = end
        return out
    }

    /** 读取 offset/length 描述的可变区（offset 相对 SMB2 协议起始位置）。 */
    fun slice(offset: Int, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val start = base + offset
        val end = minOf(start + length, limit)
        if (start >= end) return ByteArray(0)
        return data.copyOfRange(start, end)
    }
}
