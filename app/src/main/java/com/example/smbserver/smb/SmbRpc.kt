package com.example.smbserver.smb

/**
 * 极简 DCE/RPC（MS-RPCE）编解码，仅覆盖「命名管道上的 srvsvc 共享枚举」这一场景。
 *
 * 客户端（Windows 资源管理器、pysmb、多数安卓文件管理器）列共享的流程是：
 * TREE_CONNECT \\IPC$ → CREATE srvsvc → BIND → NetrShareEnum。
 * 其中 BIND 既能走 WRITE + READ（pysmb），也能走 IOCTL(FSCTL_PIPE_TRANSCEIVE)，
 * 两种方式最终都落到本文件的两个构造函数上。
 */
internal object SmbRpc {

    const val PTYPE_REQUEST = 0x00
    const val PTYPE_RESPONSE = 0x02
    const val PTYPE_BIND = 0x0B
    const val PTYPE_BIND_ACK = 0x0C

    fun ptype(pdu: ByteArray): Int = if (pdu.size >= 4) pdu[2].toInt() and 0xFF else -1

    fun callId(pdu: ByteArray): Long = if (pdu.size >= 16) u32(pdu, 12) else 0L

    /**
     * 构造 bind_ack。不解析请求里的接口 UUID，直接按请求中的 transfer syntax 逐条回「接受」，
     * 这样不同客户端提交的单/多上下文都能对上。
     */
    fun bindAck(request: ByteArray): ByteArray {
        val contexts = parseContexts(request)
        val out = ByteArrayOutputStreamApprox(128)
        out.u8(5)                                   // rpc_vers
        out.u8(0)                                   // rpc_vers_minor
        out.u8(PTYPE_BIND_ACK)
        out.u8(0x03)                                // PFC_FIRST_FRAG | PFC_LAST_FRAG
        out.u32(0x00000010L)                        // drep: little endian / ASCII / IEEE
        out.u16(0)                                  // frag_length（稍后回填）
        out.u16(0)                                  // auth_length
        out.u32(callId(request))

        out.u16(0x10B8)                             // max_xmit_frag
        out.u16(0x10B8)                             // max_recv_frag
        out.u32(0)                                  // assoc_group_id
        out.u16(0)                                  // sec_addr_len
        out.u16(0)                                  // pad（sec_addr 需 4 字节对齐）

        val list = if (contexts.isEmpty()) listOf(Context(0, defaultNdr())) else contexts
        for (ctx in list) {
            out.u16(ctx.id)
            out.u8(1)                               // n_results
            out.u8(0)                               // reserved
            out.u16(0)                              // result: acceptance
            out.u16(0)                              // reason
            out.bytes(ctx.transferSyntax)
        }

        val bytes = out.toByteArray()
        val fragLength = bytes.size
        bytes[8] = fragLength.toByte()
        bytes[9] = (fragLength ushr 8).toByte()
        return bytes
    }

    /**
     * 构造 NetrShareEnum（Level = 1，SHARE_INFO_1）的成功响应，
     * 布局对齐 Windows 服务端的 NDR 序列化结果。
     */
    fun shareEnumResponse(callId: Long, shares: List<Pair<String, String>>): ByteArray {
        val count = shares.size
        val stub = ByteArrayOutputStreamApprox(256 + count * 64)

        // MS-SRVS 的 NetrShareEnum 响应：InfoStruct（结构体按值）→ TotalEntries（标量）
        // → ResumeHandle（unique 指针）→ 返回值（NDR 把返回值放在最后）。
        // InfoStruct 内部是 SHARE_ENUM_UNION，NDR 里判别值(tag)与 Level 都会出现在线上。
        stub.u32(1)                                 // SHARE_ENUM_STRUCT.Level = 1
        stub.u32(1)                                 // SHARE_ENUM_UNION.tag = 1
        stub.u32(REF_CONTAINER)                     // Level1 容器指针

        // SHARE_INFO_1_CONTAINER 引用：EntriesRead + Buffer 指针
        stub.u32(count.toLong())                    // EntriesRead
        stub.u32(REF_BUFFER)

        // Buffer 是 [size_is(EntriesRead)] 的一致性数组：MaxCount + 元素
        stub.u32(count.toLong())                    // MaxCount

        // 数组元素：SHARE_INFO_1 = { netname 指针, type, remark 指针 }
        var nextRef = REF_FIRST_STRING
        val refs = HashMap<Int, Long>()
        for (i in 0 until count) {
            refs[i * 2] = nextRef.also { nextRef += 4 }
            refs[i * 2 + 1] = nextRef.also { nextRef += 4 }
        }
        for (i in 0 until count) {
            stub.u32(refs[i * 2]!!)
            stub.u32(0)                             // STYPE_DISKTREE
            stub.u32(refs[i * 2 + 1]!!)
        }

        for (i in 0 until count) {
            stub.ndrString(shares[i].first)
            stub.ndrString(shares[i].second)
        }

        // TotalEntries：按标量回填
        stub.u32(count.toLong())

        // ResumeHandle：[in,out,unique] 非空指针 → 回包给引用 ID + 引用值（0）
        stub.u32(REF_RESUME)
        stub.u32(0)

        // 返回值放在最后（NDR 中方法返回值的序列化位置）
        stub.u32(0)                                 // retval = ERROR_SUCCESS

        val stubBytes = stub.toByteArray()
        val out = ByteArrayOutputStreamApprox(24 + stubBytes.size)
        out.u8(5)
        out.u8(0)
        out.u8(PTYPE_RESPONSE)
        out.u8(0x03)
        out.u32(0x00000010L)
        out.u16(24 + stubBytes.size)                // frag_length
        out.u16(0)                                  // auth_length
        out.u32(callId)
        out.u32(stubBytes.size.toLong())            // alloc_hint
        out.u16(0)                                  // p_cont_id
        out.u8(0)                                   // cancel_count
        out.u8(0)                                   // reserved
        out.bytes(stubBytes)
        return out.toByteArray()
    }

    // ------------------------------------------------------------- internals

    private class Context(val id: Int, val transferSyntax: ByteArray)

    private fun defaultNdr(): ByteArray {
        // 8a885d04-1ceb-11c9-9fe8-08002b104860 v2.0
        val uuid = hex("045D888AEB1CC9119FE808002B104860")
        val out = ByteArrayOutputStreamApprox(20)
        out.bytes(uuid)
        out.u32(2)
        return out.toByteArray()
    }

    private fun parseContexts(request: ByteArray): List<Context> {
        if (request.size < 28) return emptyList()
        val count = request[24].toInt() and 0xFF
        var pos = 28
        val result = ArrayList<Context>(count)
        repeat(count) {
            if (pos + 24 > request.size) return result
            val id = u16(request, pos)
            val nTransfer = request[pos + 2].toInt() and 0xFF
            pos += 4 + 20
            val transferSyntax = if (pos + 20 <= request.size) {
                request.copyOfRange(pos, pos + 20)
            } else {
                defaultNdr()
            }
            pos += 20 * nTransfer
            result += Context(id, transferSyntax)
        }
        return result
    }

    private fun hex(text: String): ByteArray {
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            out[i] = text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(data: ByteArray, offset: Int): Long =
        (u16(data, offset).toLong()) or (u16(data, offset + 2).toLong() shl 16)

    private const val REF_CONTAINER = 0x00020000L
    private const val REF_BUFFER = 0x00020004L
    private const val REF_FIRST_STRING = 0x00020008L
    private const val REF_RESUME = 0x00020020L
}

/** 简易小端写缓冲，避免依赖协议层的 LeBuf（它是 internal 且语义不同）。 */
internal class ByteArrayOutputStreamApprox(capacity: Int) {
    private var buf = ByteArray(if (capacity < 16) 16 else capacity)
    private var len = 0

    private fun ensure(extra: Int) {
        if (len + extra <= buf.size) return
        var size = buf.size
        while (size < len + extra) size = size shl 1
        buf = buf.copyOf(size)
    }

    fun u8(value: Int): ByteArrayOutputStreamApprox {
        ensure(1); buf[len++] = value.toByte(); return this
    }

    fun u16(value: Int): ByteArrayOutputStreamApprox {
        ensure(2)
        buf[len++] = value.toByte()
        buf[len++] = (value ushr 8).toByte()
        return this
    }

    fun u32(value: Long): ByteArrayOutputStreamApprox {
        u16((value and 0xFFFF).toInt())
        u16(((value ushr 16) and 0xFFFF).toInt())
        return this
    }

    fun bytes(data: ByteArray): ByteArrayOutputStreamApprox {
        ensure(data.size)
        System.arraycopy(data, 0, buf, len, data.size)
        len += data.size
        return this
    }

    /** NDR 一致字符串：max_count / offset / actual_count + UTF-16LE（含结尾 0）+ 4 字节对齐。 */
    fun ndrString(text: String): ByteArrayOutputStreamApprox {
        val chars = text.length + 1
        u32(chars.toLong())
        u32(0)
        u32(chars.toLong())
        bytes(text.toByteArray(Charsets.UTF_16LE))
        u16(0)
        if (len % 4 != 0) u16(0)
        return this
    }

    fun toByteArray(): ByteArray = buf.copyOf(len)
}
