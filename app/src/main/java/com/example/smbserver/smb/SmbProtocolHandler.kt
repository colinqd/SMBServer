package com.example.smbserver.smb

import android.util.Log
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 单个客户端连接的 SMB2 协议状态机。
 *
 * 实现范围（SMB 2.0.2 / 2.1，不带加密，支持 SMB 2.1 签名 HMAC-SHA256）：
 * NEGOTIATE / SESSION_SETUP(NTLMv2) / LOGOFF / TREE_CONNECT / TREE_DISCONNECT /
 * CREATE / CLOSE / FLUSH / READ / WRITE / QUERY_DIRECTORY / QUERY_INFO / SET_INFO / ECHO。
 *
 * 签名说明：Windows 11 默认强制 SMB 签名（RequireSecuritySignature=True），
 * 服务端在 NEGOTIATE 应答中置 SIGNING_ENABLED，客户端一旦启用即逐包校验请求签名、
 * 并给除 NEGOTIATE 外的所有响应附加签名（会话密钥取 NTLMv2 的 SessionBaseKey）。
 *
 * 设计：一个连接一个实例，会话/树/句柄状态随连接生命周期存在；
 * 接收方向做了 NBSS 帧重组，因此上层可以任意分片读取。
 */
class SmbProtocolHandler(
    private val authenticator: AndroidAuthenticator,
    private val shareProviders: () -> Map<String, AndroidFileAdapter>,
    private val serverConfig: () -> ServerConfig
) {

    private val tag = "SmbProtocolHandler"

    // ------------------------------------------------------------------ 连接状态

    private var dialect = 0
    private var session: Session? = null
    private var authPending = false
    /** 客户端在 NEGOTIATE 中声明启用了签名，且服务端也支持。 */
    private var signingEnabled = false
    /** 客户端要求必须签名（SIGNING_REQUIRED），未签名的请求一律拒绝。 */
    private var signingRequired = false
    private val serverChallenge = ByteArray(8)
    private val serverGuid = ByteArray(16).also { SecureRandom().nextBytes(it) }

    private val trees = ConcurrentHashMap<Int, Tree>()
    private val handles = ConcurrentHashMap<Long, OpenHandle>()
    private val nextTreeId = AtomicInteger(1)
    private val nextHandleId = AtomicLong(1)

    private var inbound = ByteArray(0)

    /** 同一复合请求里最近一次 CREATE 打开的句柄，用于解析 related 操作的 FileId。 */
    private var relatedHandleId = 0L

    private class Session(
        val id: Long,
        val info: AndroidAuthenticator.SessionInfo,
        val sessionKey: ByteArray?
    )

    private class Tree(
        val id: Int,
        val shareName: String,
        val adapter: AndroidFileAdapter?,
        val isIpc: Boolean = false
    )

    private class OpenHandle(
        val id: Long,
        val treeId: Int,
        val shareName: String,
        val relPath: String,
        val name: String,
        val isDirectory: Boolean,
        val adapterFileId: String?,
        val readOnly: Boolean,
        var dirCursor: Int = 0,
        var deleteOnClose: Boolean = false,
        val isPipe: Boolean = false
    ) {
        /** 命名管道（IPC$）的待读数据：客户端先写请求，再读响应。 */
        val pipeInbox = ArrayDeque<ByteArray>()
    }

    private class Response(val status: Int, val body: ByteArray, val treeId: Int? = null)

    // ------------------------------------------------------------------ 入口

    /**
     * 喂入任意分片的字节流，返回可直接写给 socket 的响应（已带 NBSS 头）。
     */
    fun process(chunk: ByteArray): ByteArray? {
        inbound = if (inbound.isEmpty()) chunk else inbound + chunk
        val out = ByteArrayOutputStream()

        while (inbound.size >= 4) {
            val payloadLength = ((inbound[1].toInt() and 0xFF) shl 16) or
                ((inbound[2].toInt() and 0xFF) shl 8) or
                (inbound[3].toInt() and 0xFF)
            if (payloadLength <= 0) {
                // 非法帧，丢掉防止死循环
                inbound = ByteArray(0)
                break
            }
            if (inbound.size < 4 + payloadLength) break

            val payload = inbound.copyOfRange(4, 4 + payloadLength)
            inbound = inbound.copyOfRange(4 + payloadLength, inbound.size)

            val response = try {
                handlePacket(payload)
            } catch (e: Exception) {
                Log.e(tag, "处理 SMB2 报文失败", e)
                null
            }
            if (response != null && response.isNotEmpty()) {
                out.write(0)
                out.write((response.size ushr 16) and 0xFF)
                out.write((response.size ushr 8) and 0xFF)
                out.write(response.size and 0xFF)
                out.write(response)
            }
        }

        return if (out.size() > 0) out.toByteArray() else null
    }

    fun close() {
        handles.values.forEach { handle ->
            handle.adapterFileId?.let { id -> shareProviders()[handle.shareName]?.closeFile(id) }
        }
        handles.clear()
        trees.clear()
        session?.let { authenticator.disconnectSession(it.info.sessionId) }
        session = null
    }

    // ------------------------------------------------------------------ 报文组包

    private fun handlePacket(packet: ByteArray): ByteArray? {
        // SMB1 协商请求远短于 SMB2 头部，必须在长度检查之前处理
        if (isSmb1(packet)) return handleSmb1(packet)
        if (packet.size < Smb2.HEADER_SIZE) return null
        for (i in 0 until 4) {
            if (packet[i] != Smb2.PROTOCOL_ID[i]) {
                Log.w(tag, "非 SMB2 报文，忽略（首字节 0x${(packet[0].toInt() and 0xFF).toString(16)}）")
                return null
            }
        }

        val frames = mutableListOf<ByteArray>()
        relatedHandleId = 0L
        var offset = 0

        while (offset + Smb2.HEADER_SIZE <= packet.size) {
            val command = readU16(packet, offset + 12)
            val nextCommand = readU32(packet, offset + 20)
            val messageId = readU64(packet, offset + 24)
            val treeId = readU32(packet, offset + 36).toInt()
            val sessionId = readU64(packet, offset + 40)

            val payloadEnd = if (nextCommand == 0L) packet.size else minOf(offset + nextCommand.toInt(), packet.size)
            val body = packet.copyOfRange(offset, payloadEnd)
            Log.i(tag, "收到命令 0x${command.toString(16)} msgId=$messageId treeId=$treeId bodyLen=${body.size} next=$nextCommand signed=${isSigned(body)}")

            val signatureError = verifySignature(command, body)
            val response = signatureError ?: try {
                dispatch(command, body, treeId, sessionId)
            } catch (e: Exception) {
                Log.e(tag, "命令 0x${command.toString(16)} 处理异常", e)
                Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
            }

            // 复合响应里 NextCommand 必须等于本条响应实际占用（含 8 字节对齐填充）的字节数，
            // 而签名覆盖整段带填充的报文，所以先算好长度再组包、签名。
            val frameLength = Smb2.HEADER_SIZE + response.body.size
            val alignedLength = (frameLength + 7) / 8 * 8
            val next = if (nextCommand == 0L) 0 else alignedLength
            frames += buildFrame(
                command = command,
                response = response,
                messageId = messageId,
                treeId = response.treeId ?: treeId,
                sessionId = if (session != null) session!!.id else sessionId,
                nextCommand = next,
                sign = shouldSignResponse(command)
            )

            if (nextCommand == 0L) break
            offset += nextCommand.toInt()
        }

        if (frames.isEmpty()) return null
        if (frames.size == 1) return frames[0]

        // 复合响应：每条都已按 NextCommand 补齐并签名，直接拼接即可
        val out = ByteArrayOutputStream()
        frames.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun buildFrame(
        command: Int,
        response: Response,
        messageId: Long,
        treeId: Int,
        sessionId: Long,
        nextCommand: Int,
        sign: Boolean
    ): ByteArray {
        val bodyLength = Smb2.HEADER_SIZE + response.body.size
        val totalLength = if (nextCommand > 0) (bodyLength + 7) / 8 * 8 else bodyLength
        val buf = LeBuf(totalLength)
        buf.bytes(Smb2.PROTOCOL_ID)
        buf.u16(Smb2.HEADER_SIZE)
        buf.u16(1)                                  // CreditCharge
        buf.u32(response.status)
        buf.u16(command)
        buf.u16(64)                                 // CreditResponse
        buf.u32((Smb2.FLAG_SERVER_TO_REDIR or (if (sign) Smb2.FLAG_SIGNED else 0)).toLong())
        buf.u32(nextCommand.toLong())               // NextCommand
        buf.u64(messageId)
        buf.u32(0)                                  // ProcessId / async
        buf.u32(treeId)
        buf.u64(sessionId)
        buf.zeros(16)                               // Signature
        buf.bytes(response.body)
        if (totalLength > bodyLength) buf.zeros(totalLength - bodyLength)
        val frame = buf.toByteArray()
        return if (sign) signMessage(frame) else frame
    }

    private fun errorBody(): ByteArray {
        val buf = LeBuf(8)
        buf.u16(9)
        buf.u8(0)
        buf.u8(0)
        buf.u32(0)
        return buf.toByteArray()
    }

    // ------------------------------------------------------------------ 分发

    private fun dispatch(command: Int, message: ByteArray, treeId: Int, sessionId: Long): Response {
        if (command == Smb2.CMD_NEGOTIATE) return onNegotiate(message)
        if (command == Smb2.CMD_SESSION_SETUP) return onSessionSetup(message)

        val current = session
        if (current == null) {
            return Response(Smb2.STATUS_USER_SESSION_DELETED, errorBody())
        }
        if (sessionId != 0L && sessionId != current.id) {
            return Response(Smb2.STATUS_USER_SESSION_DELETED, errorBody())
        }

        return when (command) {
            Smb2.CMD_LOGOFF -> onLogoff()
            Smb2.CMD_ECHO -> Response(Smb2.STATUS_SUCCESS, structSize4())
            Smb2.CMD_TREE_CONNECT -> onTreeConnect(message)
            Smb2.CMD_TREE_DISCONNECT -> onTreeDisconnect(treeId)
            Smb2.CMD_CREATE -> onCreate(message, treeId)
            Smb2.CMD_CLOSE -> onClose(message)
            Smb2.CMD_FLUSH -> onFlush(message)
            Smb2.CMD_READ -> onRead(message)
            Smb2.CMD_WRITE -> onWrite(message)
            Smb2.CMD_QUERY_DIRECTORY -> onQueryDirectory(message)
            Smb2.CMD_QUERY_INFO -> onQueryInfo(message)
            Smb2.CMD_SET_INFO -> onSetInfo(message)
            Smb2.CMD_CANCEL -> Response(Smb2.STATUS_SUCCESS, ByteArray(0))
            Smb2.CMD_IOCTL -> onIoctl(message)
            else -> {
                Log.w(tag, "未实现的命令 0x${command.toString(16)}")
                Response(Smb2.STATUS_NOT_SUPPORTED, errorBody())
            }
        }
    }

    // ------------------------------------------------------------------ NEGOTIATE

    private fun onNegotiate(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()                       // StructureSize
        val dialectCount = req.u16()
        val securityMode = req.u16()
        req.seek(100)

        val offered = mutableListOf<Int>()
        repeat(dialectCount) {
            if (req.position + 2 <= message.size) offered += req.u16()
        }

        val chosen = when {
            offered.contains(Smb2.DIALECT_2_1) -> Smb2.DIALECT_2_1
            offered.contains(Smb2.DIALECT_2_0_2) -> Smb2.DIALECT_2_0_2
            else -> 0
        }

        if (chosen == 0) {
            Log.w(tag, "客户端方言不受支持：${offered.map { "0x${it.toString(16)}" }}")
            return Response(Smb2.STATUS_NOT_SUPPORTED, errorBody())
        }

        dialect = chosen
        val config = serverConfig()

        // Windows 11 默认强制 SMB 签名（RequireSecuritySignature=True）。
        // 客户端要求签名时必须启用签名，否则挂载会被拒（ERROR_EXTENDED_ERROR 1208）。
        when {
            securityMode and Smb2.SIGNING_REQUIRED != 0 -> {
                signingEnabled = true
                signingRequired = true
            }
            securityMode and Smb2.SIGNING_ENABLED != 0 -> {
                signingEnabled = true
                signingRequired = false
            }
            else -> {
                signingEnabled = false
                signingRequired = false
                Log.w(tag, "客户端未启用签名，按无签名模式服务")
            }
        }
        Log.i(
            tag,
            "协商完成：方言 0x${chosen.toString(16)}，服务器 ${config.serverName}，" +
                "签名=${if (signingEnabled) if (signingRequired) "必需" else "启用" else "关闭"}"
        )
        return Response(Smb2.STATUS_SUCCESS, negotiateBody(chosen))
    }

    /** 构造 NEGOTIATE 响应体（纯 SMB2 与 SMB1 包裹的协商共用）。 */
    private fun negotiateBody(chosen: Int): ByteArray {
        val spnego = SmbNtlm.spnegoNegotiateBlob()

        val body = LeBuf(128)
        body.u16(65)
        body.u16(Smb2.SIGNING_ENABLED)
        body.u16(chosen)
        body.u16(0)
        body.bytes(serverGuid)
        body.u32(Smb2.GLOBAL_CAP_LARGE_MTU.toLong())
        body.u32(MAX_TRANSACT_SIZE)
        body.u32(MAX_READ_SIZE)
        body.u32(MAX_WRITE_SIZE)
        body.u64(Smb2.toFileTime(System.currentTimeMillis()))
        body.u64(Smb2.toFileTime(System.currentTimeMillis()))
        body.u16(Smb2.HEADER_SIZE + 64)
        body.u16(spnego.size)
        body.u32(0)
        body.bytes(spnego)
        return body.toByteArray()
    }

    // -------------------------------------------------- SMB1 协商兼容（0xFFSMB）

    /**
     * 不少客户端（Windows 资源管理器、pysmb、部分安卓文件管理器）会先用 SMB1 报文头
     * 携带 SMB2 方言列表做探测，期望服务端直接用 SMB2 NEGOTIATE 响应回复。
     * 只识别 0xFF 'S' 'M' 'B'，其余一律不处理。
     */
    private fun isSmb1(packet: ByteArray): Boolean =
        packet.size >= 32 &&
            (packet[0].toInt() and 0xFF) == 0xFF &&
            packet[1] == 'S'.code.toByte() &&
            packet[2] == 'M'.code.toByte() &&
            packet[3] == 'B'.code.toByte()

    private fun handleSmb1(packet: ByteArray): ByteArray? {
        val command = packet[4].toInt() and 0xFF
        if (command != SMB1_CMD_NEGOTIATE) {
            Log.w(tag, "收到不支持的 SMB1 命令 0x${command.toString(16)}，返回 STATUS_NOT_SUPPORTED")
            return smb1Error(packet, Smb2.STATUS_NOT_SUPPORTED)
        }

        val dialects = parseSmb1Dialects(packet)
        Log.i(tag, "收到 SMB1 协商请求，方言：$dialects")

        val offersSmb2 = dialects.contains(SMB1_DIALECT_SMB2_WILDCARD) ||
            dialects.contains(SMB1_DIALECT_SMB2_202)
        if (!offersSmb2) {
            // 部分客户端（如 jcifs-ng 默认配置）只用 NT LM 0.12 探测，但实际具备 SMB2 能力。
            // 仍回 SMB 2.??? 通配引导其切换到 SMB2；真正的 SMB1-only 客户端本来也无法服务。
            Log.w(tag, "SMB1 方言未声明 SMB2，仍按 SMB 2.??? 引导切换")
        }

        // 按 MS-SMB2 3.3.5.3.1：回 DialectRevision=0x02FF（SMB 2.???），
        // 客户端随后会再发一个完整的 SMB2 NEGOTIATE。
        // 关键：这里绝不能回 0x0210 或 0xFFFF —— jcifs-ng 只在收到 0x02FF/0x0202 时才继续，
        // 否则抛 “This client does not support the negotiated dialect.”
        dialect = Smb2.DIALECT_2_1
        Log.i(tag, "SMB1 协商→SMB2 通配 0x02FF，等待 SMB2 NEGOTIATE")
        return buildFrame(
            command = Smb2.CMD_NEGOTIATE,
            response = Response(Smb2.STATUS_SUCCESS, negotiateBody(Smb2.DIALECT_2_WILDCARD)),
            messageId = 0L,
            treeId = 0,
            sessionId = 0L,
            nextCommand = 0,
            sign = false
        )
    }

    /** 解析 SMB1 NEGOTIATE 请求中的方言字符串。 */
    private fun parseSmb1Dialects(packet: ByteArray): List<String> {
        if (packet.size < 35) return emptyList()
        val byteCount = readU16(packet, 33)
        var pos = 35
        val end = minOf(35 + byteCount, packet.size)
        val result = mutableListOf<String>()
        while (pos < end) {
            val marker = packet[pos].toInt() and 0xFF
            pos++
            if (marker != 0x02) break
            val start = pos
            while (pos < end && packet[pos].toInt() != 0) pos++
            if (pos > end) break
            result += String(packet, start, pos - start, Charsets.US_ASCII)
            pos++ // 跳过结尾的 0 字节
        }
        return result
    }

    /** 通用 SMB1 错误响应（32 字节头 + WordCount=0 + ByteCount=0）。 */
    private fun smb1Error(packet: ByteArray, status: Int): ByteArray {
        val out = ByteArray(35)
        System.arraycopy(packet, 0, out, 0, 32)
        writeU32(out, 5, (status.toLong() and 0xFFFFFFFFL))
        out[9] = ((packet[9].toInt() or 0x80) and 0xFF).toByte()
        out[32] = 0                                // WordCount = 0
        out[33] = 0                                // ByteCount = 0
        out[34] = 0
        return out
    }

    // ------------------------------------------------------------- SESSION_SETUP

    private fun onSessionSetup(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()                                   // StructureSize
        req.u8()                                    // Flags
        req.u8()                                    // SecurityMode
        req.u32()                                   // Capabilities
        req.u32()                                   // Channel
        val secOffset = req.u16()
        val secLength = req.u16()
        val blob = req.slice(secOffset, secLength)

        val ntlmMessage = SmbNtlm.extractNtlmMessage(blob)
            ?: return Response(Smb2.STATUS_LOGON_FAILURE, errorBody())

        if (SmbNtlm.isNegotiate(ntlmMessage)) {
            SecureRandom().nextBytes(serverChallenge)
            authPending = true
            val config = serverConfig()
            val challenge = SmbNtlm.buildChallenge(serverChallenge, config.workgroup, config.serverName)
            val token = SmbNtlm.spnegoResponse(1, challenge)

            val body = LeBuf(64)
            body.u16(9)
            body.u16(0)                              // SessionFlags
            body.u16(Smb2.HEADER_SIZE + 8)
            body.u16(token.size)
            body.bytes(token)
            return Response(Smb2.STATUS_MORE_PROCESSING_REQUIRED, body.toByteArray())
        }

        if (!SmbNtlm.isAuthenticate(ntlmMessage)) {
            return Response(Smb2.STATUS_LOGON_FAILURE, errorBody())
        }

        if (!authPending) {
            return Response(Smb2.STATUS_LOGON_FAILURE, errorBody())
        }

        val auth = SmbNtlm.parseAuthenticate(ntlmMessage)
            ?: return Response(Smb2.STATUS_LOGON_FAILURE, errorBody())

        val resolved = resolveCredentials(auth)
            ?: run {
                Log.w(tag, "登录失败：用户 ${auth.userName} 凭据无效")
                authPending = false
                return Response(Smb2.STATUS_LOGON_FAILURE, errorBody())
            }

        authPending = false
        val info = authenticator.registerSession(resolved.username)
        val newSession = Session(newSessionId(), info, resolved.sessionKey)
        session = newSession
        Log.i(
            tag,
            "会话已建立：${resolved.username}（${if (signingEnabled) "已启用签名" else "无签名"}，密钥长度=${resolved.sessionKey?.size ?: 0}）"
        )

        val token = SmbNtlm.spnegoResponse(0, null)
        val body = LeBuf(32)
        body.u16(9)
        body.u16(if (resolved.anonymous) 2 else 0)
        body.u16(Smb2.HEADER_SIZE + 8)
        body.u16(token.size)
        body.bytes(token)
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    private class Credentials(val username: String, val sessionKey: ByteArray?, val anonymous: Boolean)

    private fun resolveCredentials(auth: SmbNtlm.AuthenticateMessage): Credentials? {
        // 匿名：无 NT 响应且未开允许访客 -> 拒绝
        if (auth.ntResponse.isEmpty()) {
            if (auth.userName.isEmpty() && authenticator.allowsAnonymous()) {
                return Credentials(AndroidAuthenticator.ANONYMOUS_USER, null, true)
            }
            return null
        }

        val user: UserConfig = authenticator.findUser(auth.userName) ?: return null
        if (!user.canLogin) {
            Log.w(tag, "用户 ${user.username} 缺少 NT Hash，请重设一次口令")
            return null
        }

        val ntHash = hexToBytes(user.ntHash) ?: return null

        val key = if (auth.ntResponse.size == 24) {
            NtlmCrypto.verifyNtlmV1(ntHash, auth.ntResponse, serverChallenge)
        } else {
            // 客户端可能用空域名、自己填的域名或我们的工作组名计算 NTLMv2 哈希，逐个尝试
            val domains = LinkedHashSet(listOf(auth.domain, serverConfig().workgroup, ""))
            domains.asSequence()
                .mapNotNull { d ->
                    NtlmCrypto.verifyNtlmV2(ntHash, user.username, d, auth.ntResponse, serverChallenge)
                }
                .firstOrNull()
        }
        if (key == null) {
            Log.w(
                tag,
                "NTLM 校验失败：user=${auth.userName} domain='${auth.domain}' " +
                    "ntLen=${auth.ntResponse.size} lmLen=${auth.lmResponse.size}"
            )
        }
        return key?.let { Credentials(user.username, it, false) }
    }

    private fun onLogoff(): Response {
        session?.let { current ->
            trees.keys.forEach { treeId ->
                trees.remove(treeId)?.adapter?.closeAllFiles()
            }
            handles.clear()
            authenticator.disconnectSession(current.info.sessionId)
        }
        session = null
        return Response(Smb2.STATUS_SUCCESS, structSize4())
    }

    // ------------------------------------------------------------- TREE_CONNECT

    private fun onTreeConnect(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()
        req.u16()
        val pathOffset = req.u16()
        val pathLength = req.u16()
        val path = req.slice(pathOffset, pathLength).toString(Charsets.UTF_16LE)

        val shareName = path.trimEnd('\\').substringAfterLast('\\')

        // IPC$ 是 SMB 的约定虚拟共享（命名管道入口），客户端列共享、查询服务器信息都靠它。
        // 它不对应任何磁盘目录，要单独当虚拟树处理。
        if (shareName.equals(IPC_SHARE, ignoreCase = true)) {
            if (session == null) return Response(Smb2.STATUS_USER_SESSION_DELETED, errorBody())
            val treeId = nextTreeId.getAndIncrement()
            trees[treeId] = Tree(treeId, IPC_SHARE, adapter = null, isIpc = true)
            Log.i(tag, "树连接：\\${serverConfig().serverName}$IPC_SHARE（命名管道，treeId=$treeId）")
            val body = LeBuf(32)
            body.u16(16)
            body.u8(2)                              // ShareType: pipe
            body.u8(0)
            body.u32(0)
            body.u32(0)
            body.u32(0x001F01FF)
            return Response(Smb2.STATUS_SUCCESS, body.toByteArray(), treeId)
        }

        // 共享名大小写不敏感（客户端常传大写 UNC），但内部句柄/适配器都以
        // shareProviders 的真实键为准，否则后续 shareProviders()[handle.shareName] 会查不到。
        val shareEntry = shareProviders().entries.firstOrNull { it.key.equals(shareName, ignoreCase = true) }
            ?: return Response(Smb2.STATUS_BAD_NETWORK_NAME, errorBody())
        val canonicalShare = shareEntry.key
        val adapter = shareEntry.value

        if (!authenticator.authorize(session?.info, canonicalShare, false)) {
            return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
        }

        val treeId = nextTreeId.getAndIncrement()
        trees[treeId] = Tree(treeId, canonicalShare, adapter)
        Log.i(tag, "树连接：\\${serverConfig().serverName}\\$canonicalShare (treeId=$treeId)")

        val body = LeBuf(32)
        body.u16(16)
        body.u8(1)                                  // ShareType: disk
        body.u8(0)
        body.u32(0)                                 // ShareFlags
        body.u32(0)                                 // Capabilities
        body.u32(0x001F01FF)                        // MaximalAccess: full
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray(), treeId)
    }

    private fun onTreeDisconnect(treeId: Int): Response {
        val tree = trees.remove(treeId)
            ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
        handles.values.filter { it.treeId == treeId }.forEach { handle ->
            handle.adapterFileId?.let { tree.adapter?.closeFile(it) }
            handles.remove(handle.id)
        }
        return Response(Smb2.STATUS_SUCCESS, structSize4())
    }

    // ------------------------------------------------------------------ CREATE

    private fun onCreate(message: ByteArray, treeId: Int): Response {
        val tree = trees[treeId] ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())

        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()                                   // StructureSize
        req.u8()                                    // SecurityFlags
        req.u8()                                    // OplockLevel
        req.u32()                                   // ImpersonationLevel
        req.u64()                                   // CreateFlags
        req.u64()                                   // Reserved
        val desiredAccess = req.u32()
        req.u32()                                   // FileAttributes
        req.u32()                                   // ShareAccess
        val disposition = req.u32().toInt()
        val createOptions = req.u32()
        val nameOffset = req.u16()
        val nameLength = req.u16()

        val rawName = req.slice(nameOffset, nameLength).toString(Charsets.UTF_16LE)
        val relPath = rawName.trim('\\', '/').replace('\\', '/')

        if (tree.isIpc) return onCreatePipe(relPath, tree, treeId)

        val wantDirectory = createOptions and Smb2.FILE_DIRECTORY_FILE.toLong() != 0L
        val deleteOnClose = createOptions and Smb2.FILE_DELETE_ON_CLOSE.toLong() != 0L
        val writeIntent = wantsWrite(desiredAccess) || deleteOnClose

        if (writeIntent && !authenticator.authorize(session?.info, tree.shareName, true)) {
            return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
        }

        val adapter = tree.adapter ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
        val existing = adapter.getFileInfo(relPath)
        val exists = existing != null
        val existsAsDir = existing?.isDirectory == true

        var created = false
        var overwritten = false

        if (wantDirectory || (exists && existsAsDir)) {
            when {
                exists && !existsAsDir -> return Response(Smb2.STATUS_OBJECT_NAME_COLLISION, errorBody())
                !exists -> {
                    if (!canCreate(disposition)) return Response(Smb2.STATUS_OBJECT_NAME_NOT_FOUND, errorBody())
                    if (!adapter.createDirectory(relPath)) return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
                    created = true
                }
            }
            val handleId = nextHandleId.getAndIncrement()
            val name = relPath.substringAfterLast('/').ifEmpty { tree.shareName }
            val handle = OpenHandle(
                id = handleId, treeId = treeId, shareName = tree.shareName,
                relPath = relPath, name = name, isDirectory = true,
                adapterFileId = null, readOnly = adapter.isReadOnly, deleteOnClose = deleteOnClose
            )
            handles[handleId] = handle
            return createSuccess(handle, adapter, if (created) Smb2.FILE_CREATED else Smb2.FILE_OPENED)
        }

        if (exists && existsAsDir) {
            return Response(Smb2.STATUS_FILE_IS_A_DIRECTORY, errorBody())
        }

        val truncate: Boolean
        val create: Boolean
        val exclusive: Boolean
        when (disposition) {
            Smb2.FILE_OPEN -> {
                if (!exists) return Response(Smb2.STATUS_OBJECT_NAME_NOT_FOUND, errorBody())
                if (createOptions and Smb2.FILE_NON_DIRECTORY_FILE.toLong() == 0L && existsAsDir) {
                    return Response(Smb2.STATUS_FILE_IS_A_DIRECTORY, errorBody())
                }
                truncate = false; create = false; exclusive = false
            }
            Smb2.FILE_CREATE -> {
                if (exists) return Response(Smb2.STATUS_OBJECT_NAME_COLLISION, errorBody())
                truncate = false; create = true; exclusive = true
            }
            Smb2.FILE_OPEN_IF -> {
                truncate = false; create = true; exclusive = false
            }
            Smb2.FILE_OVERWRITE -> {
                if (!exists) return Response(Smb2.STATUS_OBJECT_NAME_NOT_FOUND, errorBody())
                truncate = true; create = false; exclusive = false
                overwritten = true
            }
            Smb2.FILE_OVERWRITE_IF, Smb2.FILE_SUPERSEDE -> {
                truncate = exists; create = true; exclusive = false
                created = !exists
                overwritten = exists
            }
            else -> return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
        }

        val readOnlyOpen = !wantsWrite(desiredAccess)
        val adapterFileId = adapter.open(relPath, write = !readOnlyOpen, create = create, truncate = truncate, exclusive = exclusive && !exists)
            ?: return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())

        val handleId = nextHandleId.getAndIncrement()
        val name = relPath.substringAfterLast('/').ifEmpty { tree.shareName }
        val handle = OpenHandle(
            id = handleId, treeId = treeId, shareName = tree.shareName,
            relPath = relPath, name = name, isDirectory = false,
            adapterFileId = adapterFileId, readOnly = readOnlyOpen || adapter.isReadOnly,
            deleteOnClose = deleteOnClose
        )
        handles[handleId] = handle

        val action = when {
            created -> Smb2.FILE_CREATED
            overwritten && truncate -> Smb2.FILE_OVERWRITTEN
            else -> Smb2.FILE_OPENED
        }
        return createSuccess(handle, adapter, action)
    }

    private fun canCreate(disposition: Int): Boolean = when (disposition) {
        Smb2.FILE_CREATE, Smb2.FILE_OPEN_IF, Smb2.FILE_OVERWRITE_IF, Smb2.FILE_SUPERSEDE -> true
        else -> false
    }

    private fun createSuccess(handle: OpenHandle, adapter: AndroidFileAdapter, action: Int): Response {
        relatedHandleId = handle.id
        val info = adapter.getFileInfo(handle.relPath)
        val size = info?.size ?: 0L
        val modified = info?.lastModified ?: System.currentTimeMillis()
        val attributes = if (handle.isDirectory) Smb2.FILE_ATTRIBUTE_DIRECTORY else Smb2.FILE_ATTRIBUTE_ARCHIVE

        val body = LeBuf(96)
        body.u16(89)
        body.u8(0)                                          // OplockLevel: none
        body.u8(0)                                          // Flags
        body.u32(action.toLong())
        body.u64(Smb2.toFileTime(modified))
        body.u64(Smb2.toFileTime(modified))
        body.u64(Smb2.toFileTime(modified))
        body.u64(Smb2.toFileTime(modified))
        body.u64(allocationSize(size))
        body.u64(size)
        body.u32(attributes.toLong())
        body.u32(0)
        body.u64(handle.id)
        body.u64(handle.id)
        body.u32(0)                                         // CreateContextsOffset
        body.u32(0)                                         // CreateContextsLength
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    /**
     * IPC$ 下的命名管道。只实现共享枚举链路用到的几个端点（主要是 srvsvc），
     * 其余名字统一回 OBJECT_NAME_NOT_FOUND，让客户端自己回退。
     */
    private fun onCreatePipe(pipeName: String, tree: Tree, treeId: Int): Response {
        val name = pipeName.trim('\\', '/').lowercase()
        if (name !in SUPPORTED_PIPES) {
            Log.w(tag, "IPC$ 不支持的管道：$name")
            return Response(Smb2.STATUS_OBJECT_NAME_NOT_FOUND, errorBody())
        }

        val handleId = nextHandleId.getAndIncrement()
        val handle = OpenHandle(
            id = handleId, treeId = treeId, shareName = tree.shareName,
            relPath = name, name = name, isDirectory = false,
            adapterFileId = null, readOnly = false, isPipe = true
        )
        handles[handleId] = handle

        val body = LeBuf(96)
        body.u16(89)
        body.u8(0)                                          // OplockLevel: none
        body.u8(0)                                          // Flags
        body.u32(Smb2.FILE_OPENED.toLong())
        body.u64(0); body.u64(0); body.u64(0); body.u64(0)
        body.u64(0)                                         // AllocationSize
        body.u64(0)                                         // EndOfFile
        body.u32(0)                                         // FileAttributes
        body.u32(0)
        body.u64(handle.id)
        body.u64(handle.id)
        body.u32(0)                                         // CreateContextsOffset
        body.u32(0)                                         // CreateContextsLength
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    // ------------------------------------------------------------------ CLOSE

    private fun onClose(message: ByteArray): Response {
        val handleId = readFileId(message)
        val handle = handles.remove(handleId)
            ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())

        val adapter = shareProviders()[handle.shareName]
            ?: shareProviders().entries.firstOrNull { it.key.equals(handle.shareName, true) }?.value

        handle.adapterFileId?.let { adapter?.closeFile(it) }

        val info = adapter?.getFileInfo(handle.relPath)
        val size = info?.size ?: 0L
        val modified = info?.lastModified ?: System.currentTimeMillis()

        if (handle.deleteOnClose) {
            adapter?.deleteFile(handle.relPath)
        }

        val body = LeBuf(64)
        body.u16(60)
        body.u16(0)
        body.u32(0)
        body.u64(Smb2.toFileTime(modified))
        body.u64(Smb2.toFileTime(modified))
        body.u64(Smb2.toFileTime(modified))
        body.u64(Smb2.toFileTime(modified))
        body.u64(allocationSize(size))
        body.u64(size)
        body.u32((if (handle.isDirectory) Smb2.FILE_ATTRIBUTE_DIRECTORY else Smb2.FILE_ATTRIBUTE_ARCHIVE).toLong())
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    private fun onFlush(message: ByteArray): Response {
        val handleId = readFileId(message)
        val handle = handles[handleId] ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())
        handle.adapterFileId?.let { id ->
            shareProviders()[handle.shareName]?.flushFile(id)
        }
        return Response(Smb2.STATUS_SUCCESS, structSize4())
    }

    // ------------------------------------------------------------------ READ

    private fun onRead(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()
        req.u8()
        req.u8()
        val length = req.u32().toInt()
        val offset = req.u64()
        val handleId = readFileId(message)

        val handle = handles[handleId] ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())

        // 命名管道：客户端先写请求、再读响应，这里从队列里取回已生成的应答
        if (handle.isPipe) {
            val queued = handle.pipeInbox.removeFirstOrNull() ?: ByteArray(0)
            val take = if (length in 1 until queued.size) length else queued.size
            return readResponse(queued.copyOf(take))
        }

        if (handle.isDirectory) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
        val adapter = shareProviders()[handle.shareName] ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
        val fileId = handle.adapterFileId ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())

        val requested = length.coerceIn(1, MAX_READ_SIZE)
        val data = adapter.readFile(fileId, offset, requested)
            ?: return Response(Smb2.STATUS_END_OF_FILE, errorBody())

        return readResponse(data)
    }

    private fun readResponse(data: ByteArray): Response {
        val body = LeBuf(16 + data.size)
        body.u16(17)
        body.u8(Smb2.HEADER_SIZE + 16)
        body.u8(0)
        body.u32(data.size)
        body.u32(0)                     // DataRemaining
        body.u32(0)
        body.bytes(data)
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    // ------------------------------------------------------------------ WRITE

    private fun onWrite(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()
        val dataOffset = req.u16()
        val length = req.u32().toInt()
        val offset = req.u64()
        val handleId = readFileId(message)

        val handle = handles[handleId] ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())

        // 命名管道：收到的字节要么是 BIND，要么是 RPC 请求，先生成应答堆到读队列
        if (handle.isPipe) {
            val data = req.slice(dataOffset, length)
            val reply = rpcReply(data)
            if (reply != null) handle.pipeInbox.addLast(reply)
            val body = LeBuf(16)
            body.u16(17)
            body.u16(0)
            body.u32(data.size.toLong())
            body.u32(0)
            body.u16(0)
            body.u16(0)
            return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
        }

        if (!authenticator.authorize(session?.info, handle.shareName, true)) {
            return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
        }
        if (handle.isDirectory) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())

        val adapter = shareProviders()[handle.shareName] ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
        val fileId = handle.adapterFileId ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())

        val data = req.slice(dataOffset, length)
        val written = adapter.writeFile(fileId, offset, data)
        if (written < 0) return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())

        val body = LeBuf(16)
        body.u16(17)
        body.u16(0)
        body.u32(written.toLong())
        body.u32(0)
        body.u16(0)
        body.u16(0)
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    // ---------------------------------------------------------- QUERY_DIRECTORY

    private fun onQueryDirectory(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()
        val infoClass = req.u8()
        val flagsU8 = req.u8()
        req.u32()                                 // FileIndex
        val handleId = readFileId(message)
        val nameOffset = readU16(message, 88)
        val nameLength = readU16(message, 90)
        val outputLength = readU32(message, 92).toInt()
        val pattern = if (nameLength > 0) {
            req.slice(nameOffset, nameLength).toString(Charsets.UTF_16LE)
        } else "*"

        val handle = handles[handleId] ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())
        if (!handle.isDirectory) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())

        val adapter = shareProviders()[handle.shareName] ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())

        if (flagsU8 and 0x01 != 0) handle.dirCursor = 0   // restart scan

        val entries = adapter.listDirectory(handle.relPath)
        val matching = entries.filter { matchesPattern(it.name, pattern) }

        if (handle.dirCursor >= matching.size) {
            handle.dirCursor = 0
            return Response(Smb2.STATUS_NO_MORE_FILES, errorBody())
        }

        // 先按输出缓冲区上限收集条目，再拼接，便于正确回填 NextEntryOffset：
        // 只有确认后面还会追加条目时，才写非 0 的 NextEntryOffset，
        // 并且除最后一条外都补齐到 8 字节对齐（MS-FSCC 要求）。
        val chunks = ArrayList<ByteArray>()
        var index = handle.dirCursor
        var total = 0
        while (index < matching.size) {
            val encoded = encodeDirectoryEntry(infoClass, matching[index])
            val padded = (encoded.size + 7) and 7.inv()
            if (chunks.isNotEmpty() && total + padded > outputLength) break
            chunks.add(encoded)
            total += padded
            index++
        }

        if (chunks.isEmpty()) {
            handle.dirCursor = index
            return Response(Smb2.STATUS_NO_MORE_FILES, errorBody())
        }

        val buffer = LeBuf(total + 8)
        for (i in chunks.indices) {
            val entry = chunks[i]
            val offset = buffer.size
            buffer.bytes(entry)
            if (i < chunks.lastIndex) {
                val padded = (entry.size + 7) and 7.inv()
                if (padded > entry.size) buffer.zeros(padded - entry.size)
                buffer.setU32(offset, (buffer.size - offset).toLong())
            }
        }

        handle.dirCursor = index
        val data = buffer.toByteArray()
        if (data.size > outputLength) {
            return Response(Smb2.STATUS_BUFFER_OVERFLOW, errorBody())
        }

        val body = LeBuf(8 + data.size)
        body.u16(9)
        body.u16(Smb2.HEADER_SIZE + 8)
        body.u32(data.size)
        body.bytes(data)
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    private fun encodeDirectoryEntry(infoClass: Int, info: AndroidFileAdapter.FileInfo): ByteArray {
        val name = info.name.toByteArray(Charsets.UTF_16LE)
        val attributes = if (info.isDirectory) Smb2.FILE_ATTRIBUTE_DIRECTORY else Smb2.FILE_ATTRIBUTE_ARCHIVE
        val size = if (info.isDirectory) 0L else info.size
        val time = Smb2.toFileTime(info.lastModified)

        val buf = LeBuf(128 + name.size)
        when (infoClass) {
            Smb2.FS_FILE_NAMES_INFORMATION -> {
                buf.u32(0)              // NextEntryOffset
                buf.u32(0)              // FileIndex
                buf.u32(name.size.toLong())
                buf.bytes(name)
            }
            Smb2.FS_FILE_DIRECTORY_INFORMATION -> {
                buf.u32(0); buf.u32(0)
                buf.u64(time); buf.u64(time); buf.u64(time); buf.u64(time)
                buf.u64(size); buf.u64(allocationSize(size))
                buf.u32(attributes.toLong())
                buf.u32(name.size.toLong())
                buf.bytes(name)
            }
            Smb2.FS_FILE_ID_BOTH_DIRECTORY_INFORMATION, Smb2.FS_FILE_BOTH_DIRECTORY_INFORMATION,
            Smb2.FS_FILE_ID_FULL_DIRECTORY_INFORMATION, Smb2.FS_FILE_FULL_DIRECTORY_INFORMATION -> {
                val withShortName = infoClass == Smb2.FS_FILE_ID_BOTH_DIRECTORY_INFORMATION ||
                    infoClass == Smb2.FS_FILE_BOTH_DIRECTORY_INFORMATION
                val withFileId = infoClass == Smb2.FS_FILE_ID_BOTH_DIRECTORY_INFORMATION ||
                    infoClass == Smb2.FS_FILE_ID_FULL_DIRECTORY_INFORMATION
                buf.u32(0)              // NextEntryOffset
                buf.u32(0)              // FileIndex
                buf.u64(time); buf.u64(time); buf.u64(time); buf.u64(time)
                buf.u64(size); buf.u64(allocationSize(size))
                buf.u32(attributes.toLong())
                buf.u32(name.size.toLong())
                buf.u32(0)              // EaSize
                if (withShortName) {
                    buf.u8(0)           // ShortNameLength
                    buf.u8(0)           // Reserved1
                    buf.zeros(24)       // ShortName
                }
                if (withFileId) {
                    // FILE_ID_BOTH_DIRECTORY_INFORMATION 在 ShortName 之后还有一个
                    // 2 字节 Reserved2，FileId 起于偏移 96、FileName 起于 104；
                    // 漏写这 2 字节会让客户端按固定偏移解析时整体错位 2 字节。
                    if (withShortName) buf.u16(0)   // Reserved2
                    buf.u64(info.name.hashCode().toLong() and 0xFFFFFFFFL)
                }
                buf.bytes(name)
            }
            else -> {
                buf.u32(0); buf.u32(0)
                buf.u64(time); buf.u64(time); buf.u64(time); buf.u64(time)
                buf.u64(size); buf.u64(allocationSize(size))
                buf.u32(attributes.toLong())
                buf.u32(name.size.toLong())
                buf.bytes(name)
            }
        }
        return buf.toByteArray()
    }

    private fun matchesPattern(name: String, pattern: String): Boolean {
        if (pattern == "*" || pattern == "*.*") return true
        if (name.lowercase() == pattern.lowercase()) return true
        val regex = buildString {
            append('^')
            pattern.forEach { c ->
                when (c) {
                    '*' -> append(".*")
                    '?' -> append('.')
                    '.', '(', ')', '[', ']', '{', '}', '+', '^', '$', '|', '\\' -> append('\\').append(c)
                    else -> append(c)
                }
            }
            append('$')
        }
        return runCatching { Regex(regex, RegexOption.IGNORE_CASE).matches(name) }.getOrDefault(false)
    }

    // ------------------------------------------------------------- QUERY_INFO

    private fun onQueryInfo(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()
        val infoType = req.u8()
        val infoClass = req.u8()
        val outputLength = req.u32().toInt()
        val handleId = readFileId(message)

        val handle = handles[handleId] ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())
        val adapter = shareProviders()[handle.shareName] ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
        val info = adapter.getFileInfo(handle.relPath) ?: return Response(Smb2.STATUS_OBJECT_NAME_NOT_FOUND, errorBody())

        val data = when (infoType) {
            1 -> encodeFileInfo(infoClass, info, handle)
            2 -> encodeFsInfo(infoClass, adapter)
            else -> null
        } ?: return Response(Smb2.STATUS_NOT_SUPPORTED, errorBody())

        val trimmed = if (data.size > outputLength) data.copyOf(outputLength) else data
        val body = LeBuf(8 + trimmed.size)
        body.u16(9)
        body.u16(Smb2.HEADER_SIZE + 8)
        body.u32(trimmed.size)
        body.bytes(trimmed)

        val status = if (data.size > outputLength) Smb2.STATUS_BUFFER_OVERFLOW else Smb2.STATUS_SUCCESS
        return Response(status, body.toByteArray())
    }

    private fun encodeFileInfo(
        infoClass: Int,
        info: AndroidFileAdapter.FileInfo,
        handle: OpenHandle
    ): ByteArray? {
        val time = Smb2.toFileTime(info.lastModified)
        val attributes = if (info.isDirectory) Smb2.FILE_ATTRIBUTE_DIRECTORY else Smb2.FILE_ATTRIBUTE_ARCHIVE
        val size = if (info.isDirectory) 0L else info.size
        val nameBytes = handle.name.toByteArray(Charsets.UTF_16LE)

        val buf = LeBuf(128 + nameBytes.size)
        return when (infoClass) {
            Smb2.FS_FILE_BASIC_INFORMATION -> {
                buf.u64(time); buf.u64(time); buf.u64(time); buf.u64(time)
                buf.u32(attributes.toLong())
                buf.u32(0)
                buf.toByteArray()
            }
            Smb2.FS_FILE_STANDARD_INFORMATION -> {
                buf.u64(allocationSize(size))
                buf.u64(size)
                buf.u32(1)                  // NumberOfLinks
                buf.u8(if (handle.deleteOnClose) 1 else 0)
                buf.u8(if (info.isDirectory) 1 else 0)
                buf.u16(0)
                buf.toByteArray()
            }
            Smb2.FS_FILE_INTERNAL_INFORMATION -> {
                buf.u64(handle.id)
                buf.toByteArray()
            }
            Smb2.FS_FILE_EA_INFORMATION -> {
                buf.u32(0)
                buf.toByteArray()
            }
            Smb2.FS_FILE_ACCESS_INFORMATION -> {
                buf.u32(0x001F01FF)
                buf.toByteArray()
            }
            Smb2.FS_FILE_POSITION_INFORMATION -> {
                buf.u64(0)
                buf.toByteArray()
            }
            Smb2.FS_FILE_MODE_INFORMATION -> {
                buf.u32(0)
                buf.toByteArray()
            }
            Smb2.FS_FILE_ALIGNMENT_INFORMATION -> {
                buf.u32(0)
                buf.toByteArray()
            }
            Smb2.FS_FILE_NAME_INFORMATION, 0x15 -> {   // FileNameInformation / FileAlternateNameInformation
                buf.u32(nameBytes.size.toLong())
                buf.bytes(nameBytes)
                buf.toByteArray()
            }
            Smb2.FS_FILE_NETWORK_OPEN_INFORMATION -> {
                buf.u64(time); buf.u64(time); buf.u64(time); buf.u64(time)
                buf.u64(allocationSize(size))
                buf.u64(size)
                buf.u32(attributes.toLong())
                buf.u32(0)
                buf.toByteArray()
            }
            Smb2.FS_FILE_ALL_INFORMATION -> {
                buf.u64(time); buf.u64(time); buf.u64(time); buf.u64(time)
                buf.u32(attributes.toLong()); buf.u32(0)
                buf.u64(allocationSize(size)); buf.u64(size)
                buf.u32(1); buf.u8(0); buf.u8(if (info.isDirectory) 1 else 0); buf.u16(0)
                buf.u64(handle.id)
                buf.u32(0)
                buf.u32(0x001F01FF)
                buf.u64(0)
                buf.u32(0)
                buf.u32(0)
                buf.u32(nameBytes.size.toLong())
                buf.bytes(nameBytes)
                buf.toByteArray()
            }
            else -> null
        }
    }

    private fun encodeFsInfo(infoClass: Int, adapter: AndroidFileAdapter): ByteArray? {
        val total = adapter.totalSpace()
        val free = adapter.freeSpace()
        val sectorSize = 512L
        val sectorsPerUnit = 8L
        val unit = sectorSize * sectorsPerUnit
        val totalUnits = if (unit > 0) total / unit else 0L
        val freeUnits = if (unit > 0) free / unit else 0L

        val buf = LeBuf(64)
        return when (infoClass) {
            Smb2.FS_VOLUME_INFORMATION -> {
                val label = serverConfig().serverName.toByteArray(Charsets.UTF_16LE)
                buf.u64(Smb2.toFileTime(System.currentTimeMillis()))
                buf.u32(0x12345678L)
                buf.u32(label.size.toLong())
                buf.u8(0)
                buf.u8(0)
                buf.bytes(label)
                buf.toByteArray()
            }
            Smb2.FS_SIZE_INFORMATION -> {
                buf.u64(totalUnits); buf.u64(freeUnits)
                buf.u32(sectorsPerUnit); buf.u32(sectorSize)
                buf.toByteArray()
            }
            Smb2.FS_FULL_SIZE_INFORMATION -> {
                buf.u64(totalUnits); buf.u64(freeUnits); buf.u64(freeUnits)
                buf.u32(sectorsPerUnit); buf.u32(sectorSize)
                buf.toByteArray()
            }
            Smb2.FS_DEVICE_INFORMATION -> {
                buf.u32(7)             // FILE_DEVICE_DISK
                buf.u32(0x20)          // FILE_DEVICE_IS_MOUNTED
                buf.toByteArray()
            }
            Smb2.FS_ATTRIBUTE_INFORMATION -> {
                val fsName = "NTFS".toByteArray(Charsets.UTF_16LE)
                buf.u32(0x00000003)    // FILE_CASE_SENSITIVE_SEARCH | FILE_CASE_PRESERVED_NAMES
                buf.u32(255)           // MaximumComponentNameLength
                buf.u32(fsName.size.toLong())
                buf.bytes(fsName)
                buf.toByteArray()
            }
            else -> null
        }
    }

    // -------------------------------------------------------------- SET_INFO

    private fun onSetInfo(message: ByteArray): Response {
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()
        val infoType = req.u8()
        val infoClass = req.u8()
        val bufferLength = req.u32().toInt()
        val bufferOffset = req.u16()
        val handleId = readFileId(message)

        if (infoType != 1) return Response(Smb2.STATUS_NOT_SUPPORTED, errorBody())

        val handle = handles[handleId] ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())
        val adapter = shareProviders()[handle.shareName] ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
        val data = req.slice(bufferOffset, bufferLength)

        if (!authenticator.authorize(session?.info, handle.shareName, true)) {
            return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
        }

        when (infoClass) {
            Smb2.FS_FILE_BASIC_INFORMATION -> {
                if (data.size < 40) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
                val lastWrite = Smb2.fromFileTime(readU64(data, 16))
                if (lastWrite > 0) adapter.setModified(handle.relPath, lastWrite)
            }
            Smb2.FS_FILE_END_OF_FILE_INFORMATION -> {
                if (data.size < 8) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
                val newSize = readU64(data, 0)
                val fileId = handle.adapterFileId ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())
                if (!adapter.setFileSize(fileId, newSize)) {
                    return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
                }
            }
            Smb2.FS_FILE_DISPOSITION_INFORMATION -> {
                if (data.size < 1) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
                handle.deleteOnClose = data[0].toInt() != 0
            }
            Smb2.FS_FILE_RENAME_INFORMATION -> {
                if (data.size < 20) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
                val replaceIfExists = data[0].toInt() != 0
                val nameLength = readU32(data, 16).toInt()
                if (data.size < 20 + nameLength) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
                val newName = String(data, 20, nameLength, Charsets.UTF_16LE).trim('\\', '/').replace('\\', '/')
                val replaced = adapter.renameFile(handle.relPath, newName, replaceIfExists)
                if (!replaced) return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
            }
            else -> return Response(Smb2.STATUS_NOT_SUPPORTED, errorBody())
        }

        val body = LeBuf(4)
        body.u16(2)
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
    }

    // ------------------------------------------------------------------ 签名

    /**
     * 校验客户端请求签名。返回非 null 表示校验失败，应直接回该错误响应。
     *
     * 规则（MS-SMB2 3.3.5.2.1）：
     * - NEGOTIATE / SESSION_SETUP 阶段还没有会话密钥，不校验；
     * - 未启用签名时不校验；
     * - 客户端声明 SIGNING_REQUIRED 但报文未签名 → 拒绝；
     * - 报文带签名则逐字节比对，失败 → 拒绝。
     */
    private fun verifySignature(command: Int, message: ByteArray): Response? {
        if (!signingEnabled) return null
        if (command == Smb2.CMD_NEGOTIATE || command == Smb2.CMD_SESSION_SETUP) return null
        val key = session?.sessionKey ?: return null
        if (message.size < Smb2.HEADER_SIZE) {
            return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
        }

        if (!isSigned(message)) {
            if (signingRequired) {
                Log.w(tag, "请求未签名，但会话要求签名：命令 0x${command.toString(16)}")
                return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
            }
            return null
        }

        if (!SmbSigning.verify(message, key)) {
            Log.w(tag, "签名校验失败：命令 0x${command.toString(16)}")
            return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
        }
        return null
    }

    /** 会话建立后，除 NEGOTIATE 外所有响应都要签名（含 SESSION_SETUP 的成功应答）。 */
    private fun shouldSignResponse(command: Int): Boolean {
        if (!signingEnabled || command == Smb2.CMD_NEGOTIATE) return false
        return session?.sessionKey != null
    }

    private fun isSigned(message: ByteArray): Boolean =
        message.size >= Smb2.HEADER_SIZE &&
            (readU32(message, 16) and Smb2.FLAG_SIGNED.toLong()) != 0L

    /**
     * SMB 2.1 签名：HMAC-SHA256(SessionKey, 整段报文)，Signature 域先清零，取结果前 16 字节。
     */
    private fun signMessage(message: ByteArray): ByteArray {
        val key = session?.sessionKey ?: return message
        return SmbSigning.sign(message, key)
    }

    // ------------------------------------------------------------------ 工具

    private fun wantsWrite(access: Long): Boolean {
        val writeBits = 0x00000002L or        // FILE_WRITE_DATA
            0x00000004L or                     // FILE_APPEND_DATA
            0x00000100L or                     // FILE_WRITE_EA
            0x00000080L or                     // FILE_WRITE_ATTRIBUTES
            0x00010000L or                     // DELETE
            0x40000000L or                     // GENERIC_WRITE
            0x10000000L or                     // GENERIC_ALL
            0x00000010L                        // FILE_WRITE_ATTRIBUTES (alt)
        return access and writeBits != 0L
    }

    private fun allocationSize(size: Long): Long {
        val cluster = 4096L
        return (size + cluster - 1) / cluster * cluster
    }

    private fun structSize4(): ByteArray {
        val buf = LeBuf(4)
        buf.u16(4)
        buf.u16(0)
        return buf.toByteArray()
    }

    // ---------------------------------------------------------------- IOCTL

    /**
     * IOCTL 兼容子集。安卓/桌面客户端在挂载共享后普遍会做一次协商校验与网卡信息探测，
     * 若这里直接回 STATUS_NOT_SUPPORTED，很多客户端会认为服务器不可用而直接报错。
     */
    private fun onIoctl(message: ByteArray): Response {
        if (message.size < Smb2.HEADER_SIZE + 56) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
        val req = SmbReq(message, 0, message.size)
        req.seek(64)
        req.u16()                                   // StructureSize
        req.u16()                                   // Reserved
        val ctlCode = req.u32()
        val requestFileId = req.u64()               // FileId.Persistent
        req.u64()                                   // FileId.Volatile
        val inputOffset = req.u32().toInt()
        val inputCount = req.u32().toInt()
        req.u32()                                   // MaxInputResponse
        req.u32()                                   // OutputOffset
        req.u32()                                   // OutputCount
        val maxOutputResponse = req.u32().toInt()   // MaxOutputResponse
        req.u32()                                   // Flags
        req.u32()                                   // Reserved2

        return when (ctlCode) {
            FSCTL_VALIDATE_NEGOTIATE_INFO -> {
                val effectiveDialect = if (dialect == 0) Smb2.DIALECT_2_1 else dialect
                // MS-SMB2 2.2.32.6：VALIDATE_NEGOTIATE_INFO 响应固定 24 字节，
                // 只有 Capabilities/Guid/SecurityMode/Dialect，没有 ServerStartTime。
                val out = LeBuf(24)
                // 必须与 NEGOTIATE 应答里公布的能力位一致，否则客户端会认为协商被篡改而断链。
                out.u32(Smb2.GLOBAL_CAP_LARGE_MTU.toLong())   // Capabilities
                out.bytes(serverGuid)
                out.u16(Smb2.SIGNING_ENABLED)        // SecurityMode
                out.u16(effectiveDialect)
                Log.i(
                    tag,
                    "IOCTL 协商校验：方言 0x${effectiveDialect.toString(16)}，" +
                        "fileId=0x${requestFileId.toString(16)}，maxOut=$maxOutputResponse"
                )
                Response(Smb2.STATUS_SUCCESS, ioctlResponse(ctlCode, requestFileId, out.toByteArray()))
            }

            FSCTL_QUERY_NETWORK_INTERFACE_INFO -> {
                Response(Smb2.STATUS_SUCCESS, ioctlResponse(ctlCode, requestFileId, networkInterfaceInfo()))
            }

            FSCTL_SRV_ENUMERATE_SNAPSHOTS -> {
                val out = LeBuf(12)
                out.u32(0L)                          // NumberOfSnapshots
                out.u32(0L)                          // NumberOfSnapshotsReturned
                out.u32(0L)                          // StringLength
                Response(Smb2.STATUS_SUCCESS, ioctlResponse(ctlCode, requestFileId, out.toByteArray()))
            }

            FSCTL_DFS_GET_REFERRALS -> {
                Log.i(tag, "IOCTL DFS 引用请求，按非 DFS 处理")
                Response(Smb2.STATUS_FS_DRIVER_REQUIRED, errorBody())
            }

            FSCTL_PIPE_TRANSCEIVE -> {
                val handleId = readFileId(message)
                if (handles[handleId]?.isPipe != true) {
                    Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
                } else {
                    val inData = if (inputCount > 0 && inputOffset >= 0 &&
                        inputOffset + inputCount <= message.size
                    ) {
                        message.copyOfRange(inputOffset, inputOffset + inputCount)
                    } else {
                        ByteArray(0)
                    }
                    val out = rpcReply(inData) ?: ByteArray(0)
                    Response(Smb2.STATUS_SUCCESS, ioctlResponse(ctlCode, requestFileId, out))
                }
            }

            else -> {
                Log.w(tag, "未实现的 IOCTL 0x${ctlCode.toString(16)}")
                Response(Smb2.STATUS_NOT_SUPPORTED, errorBody())
            }
        }
    }

    /**
     * 构造 IOCTL 响应。响应固定头 48 字节，数据缓冲区紧跟其后（偏移 64 + 48 = 112，8 字节对齐）；
     * 声明偏移必须和实际写入位置一致，否则客户端会读出错位的内容。
     * FileId 必须原样回传请求里的值（FSCTL_VALIDATE_NEGOTIATE_INFO 用全 0xFF）。
     */
    private fun ioctlResponse(ctlCode: Long, fileId: Long, output: ByteArray): ByteArray {
        val bufferOffset = Smb2.HEADER_SIZE + 48
        val body = LeBuf(48 + output.size)
        body.u16(49)                                // StructureSize
        body.u16(0)                                 // Reserved
        body.u32(ctlCode)
        body.u64(fileId)                            // FileId.Persistent
        body.u64(fileId)                            // FileId.Volatile
        body.u32(0)                                 // InputOffset
        body.u32(0)                                 // InputCount
        body.u32(bufferOffset.toLong())             // OutputOffset
        body.u32(output.size.toLong())              // OutputCount
        body.u32(0)                                 // Flags
        body.u32(0)                                 // Reserved2
        body.bytes(output)
        return body.toByteArray()
    }

    /** 根据 RPC PDU 类型生成应答：BIND 回 bind_ack，请求回共享枚举结果。 */
    private fun rpcReply(pdu: ByteArray): ByteArray? = when (SmbRpc.ptype(pdu)) {
        SmbRpc.PTYPE_BIND -> {
            Log.i(tag, "SRVSVC 管道：收到 BIND，返回 bind_ack")
            SmbRpc.bindAck(pdu)
        }
        SmbRpc.PTYPE_REQUEST -> {
            val shares = shareProviders().keys.map { it to "" }
            Log.i(tag, "SRVSVC 管道：收到 RPC 请求 callId=${SmbRpc.callId(pdu)}，返回 ${shares.size} 个共享")
            SmbRpc.shareEnumResponse(SmbRpc.callId(pdu), shares)
        }
        else -> null
    }

    /** 回传一个 IPv4 网卡条目（NETWORK_INTERFACE_INFO，152 字节）。 */
    private fun networkInterfaceInfo(): ByteArray {
        val buf = LeBuf(152)
        buf.u32(0L)                                 // Next
        buf.u32(1L)                                 // IfIndex
        buf.u32(0L)                                 // Capability
        buf.u32(0L)                                 // Reserved
        buf.u64(1_000_000_000L)                     // LinkSpeed
        buf.u16(2)                                  // AF_INET
        buf.u16(445)                                // Port
        buf.bytes(localIpv4())
        buf.zeros(8)                                // sin_zero
        buf.zeros(112)                              // sockaddr_storage 补齐
        return buf.toByteArray()
    }

    private fun localIpv4(): ByteArray {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
                ?: return byteArrayOf(127, 0, 0, 1)
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (address in ni.inetAddresses) {
                    val ip = address as? java.net.Inet4Address ?: continue
                    if (ip.isLoopbackAddress) continue
                    return ip.address
                }
            }
            byteArrayOf(127, 0, 0, 1)
        } catch (e: Exception) {
            byteArrayOf(127, 0, 0, 1)
        }
    }

    private fun readFileId(message: ByteArray): Long {
        val offset = accordingToCommand(message)
        if (offset + 8 > message.size) return 0L
        val raw = readU64(message, offset)
        // 复合（related）操作：客户端把后续请求的 FileId 填成全 0xFF，
        // 语义是“沿用同一复合包里上一条 CREATE 打开的句柄”。
        return if (raw == -1L) relatedHandleId else raw
    }

    /** CREATE 的 FileId 在响应里，其余命令的 FileId 偏移不同，这里按命令定位。 */
    private fun accordingToCommand(message: ByteArray): Int {
        val command = readU16(message, 12)
        return when (command) {
            Smb2.CMD_CLOSE -> 72
            Smb2.CMD_FLUSH -> 72
            Smb2.CMD_READ -> 80
            Smb2.CMD_WRITE -> 80
            Smb2.CMD_QUERY_DIRECTORY -> 72
            Smb2.CMD_QUERY_INFO -> 88
            Smb2.CMD_SET_INFO -> 80
            Smb2.CMD_IOCTL -> 72
            else -> 72
        }
    }

    private fun newSessionId(): Long {
        val bytes = ByteArray(8).also { SecureRandom().nextBytes(it) }
        var value = 0L
        for (i in 7 downTo 0) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
        return value
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun readU16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32(data: ByteArray, offset: Int): Long {
        val lo = readU16(data, offset).toLong()
        val hi = readU16(data, offset + 2).toLong()
        return lo or (hi shl 16)
    }

    private fun readU64(data: ByteArray, offset: Int): Long {
        val lo = readU32(data, offset)
        val hi = readU32(data, offset + 4)
        return lo or (hi shl 32)
    }

    private fun writeU32(data: ByteArray, offset: Int, value: Long) {
        data[offset] = value.toByte()
        data[offset + 1] = (value ushr 8).toByte()
        data[offset + 2] = (value ushr 16).toByte()
        data[offset + 3] = (value ushr 24).toByte()
    }

    private companion object {
        const val MAX_READ_SIZE = 1 shl 20
        const val MAX_WRITE_SIZE = 1 shl 20
        const val MAX_TRANSACT_SIZE = 1 shl 20

        // ---------------------------------------------------- SMB1 兼容常量
        const val SMB1_CMD_NEGOTIATE = 0x72
        const val SMB1_DIALECT_SMB2_202 = "SMB 2.002"
        const val SMB1_DIALECT_SMB2_WILDCARD = "SMB 2.???"

        // ---------------------------------------------------- IOCTL 控制码
        const val FSCTL_VALIDATE_NEGOTIATE_INFO = 0x00140204L
        const val FSCTL_QUERY_NETWORK_INTERFACE_INFO = 0x001401FCL
        const val FSCTL_SRV_ENUMERATE_SNAPSHOTS = 0x00144064L
        const val FSCTL_DFS_GET_REFERRALS = 0x00601900L
        const val FSCTL_PIPE_TRANSCEIVE = 0x0011C017L

        // ---------------------------------------------------- 命名管道
        const val IPC_SHARE = "IPC$"
        val SUPPORTED_PIPES = setOf("srvsvc", "lsarpc", "samr", "winreg", "netlogon")
    }
}
