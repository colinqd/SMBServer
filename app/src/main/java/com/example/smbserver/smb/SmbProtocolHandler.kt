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
 * 实现范围（SMB 2.0.2 / 2.1，不带加密/签名）：
 * NEGOTIATE / SESSION_SETUP(NTLMv2) / LOGOFF / TREE_CONNECT / TREE_DISCONNECT /
 * CREATE / CLOSE / FLUSH / READ / WRITE / QUERY_DIRECTORY / QUERY_INFO / SET_INFO / ECHO。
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
    private val serverChallenge = ByteArray(8)
    private val serverGuid = ByteArray(16).also { SecureRandom().nextBytes(it) }

    private val trees = ConcurrentHashMap<Int, Tree>()
    private val handles = ConcurrentHashMap<Long, OpenHandle>()
    private val nextTreeId = AtomicInteger(1)
    private val nextHandleId = AtomicLong(1)

    private var inbound = ByteArray(0)

    private class Session(
        val id: Long,
        val info: AndroidAuthenticator.SessionInfo,
        val sessionKey: ByteArray?
    )

    private class Tree(val id: Int, val shareName: String, val adapter: AndroidFileAdapter)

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
        var deleteOnClose: Boolean = false
    )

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
        if (packet.size < Smb2.HEADER_SIZE) return null
        for (i in 0 until 4) {
            if (packet[i] != Smb2.PROTOCOL_ID[i]) {
                Log.w(tag, "非 SMB2 报文，忽略")
                return null
            }
        }

        val frames = mutableListOf<ByteArray>()
        var offset = 0

        while (offset + Smb2.HEADER_SIZE <= packet.size) {
            val command = readU16(packet, offset + 12)
            val nextCommand = readU32(packet, offset + 20)
            val messageId = readU64(packet, offset + 24)
            val treeId = readU32(packet, offset + 36).toInt()
            val sessionId = readU64(packet, offset + 40)

            val payloadEnd = if (nextCommand == 0L) packet.size else minOf(offset + nextCommand.toInt(), packet.size)
            val body = packet.copyOfRange(offset, payloadEnd)

            val response = try {
                dispatch(command, body, treeId, sessionId)
            } catch (e: Exception) {
                Log.e(tag, "命令 0x${command.toString(16)} 处理异常", e)
                Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
            }

            frames += buildFrame(command, response, messageId, response.treeId ?: treeId, if (session != null) session!!.id else sessionId)

            if (nextCommand == 0L) break
            offset += nextCommand.toInt()
        }

        if (frames.isEmpty()) return null
        if (frames.size == 1) return frames[0]

        // 复合响应：串成链表，NextCommand 指向下一个响应的起点
        val out = ByteArrayOutputStream()
        frames.forEachIndexed { index, frame ->
            val isLast = index == frames.size - 1
            if (!isLast) {
                val aligned = (frame.size + 7) / 8 * 8
                val padded = frame.copyOf(aligned)
                writeU32(padded, 20, aligned.toLong())
                out.write(padded)
            } else {
                out.write(frame)
            }
        }
        return out.toByteArray()
    }

    private fun buildFrame(command: Int, response: Response, messageId: Long, treeId: Int, sessionId: Long): ByteArray {
        val buf = LeBuf(Smb2.HEADER_SIZE + response.body.size)
        buf.bytes(Smb2.PROTOCOL_ID)
        buf.u16(Smb2.HEADER_SIZE)
        buf.u16(1)                                  // CreditCharge
        buf.u32(response.status)
        buf.u16(command)
        buf.u16(64)                                 // CreditResponse
        buf.u32(Smb2.FLAG_SERVER_TO_REDIR)
        buf.u32(0)                                  // NextCommand
        buf.u64(messageId)
        buf.u32(0)                                  // ProcessId / async
        buf.u32(treeId)
        buf.u64(sessionId)
        buf.zeros(16)                               // Signature
        buf.bytes(response.body)
        return buf.toByteArray()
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
            Smb2.CMD_IOCTL -> Response(Smb2.STATUS_NOT_SUPPORTED, errorBody())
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

        // 客户端必须允许签名，否则后续会话无法建立
        if (securityMode and Smb2.SIGNING_ENABLED == 0) {
            Log.w(tag, "客户端未启用签名（不影响无签名模式）")
        }
        Log.i(tag, "协商完成：方言 0x${chosen.toString(16)}，服务器 ${config.serverName}")
        return Response(Smb2.STATUS_SUCCESS, body.toByteArray())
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
        Log.i(tag, "会话已建立：${resolved.username}（无签名）")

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
        val domain = auth.domain.ifEmpty { serverConfig().workgroup }

        val key = if (auth.ntResponse.size == 24) {
            NtlmCrypto.verifyNtlmV1(ntHash, auth.ntResponse, serverChallenge)
        } else {
            NtlmCrypto.verifyNtlmV2(ntHash, user.username, domain, auth.ntResponse, serverChallenge)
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
        val adapter = shareProviders()[shareName]
            ?: shareProviders().entries.firstOrNull { it.key.equals(shareName, ignoreCase = true) }?.value
            ?: return Response(Smb2.STATUS_BAD_NETWORK_NAME, errorBody())

        if (!authenticator.authorize(session?.info, shareName, false)) {
            return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
        }

        val treeId = nextTreeId.getAndIncrement()
        trees[treeId] = Tree(treeId, shareName, adapter)
        Log.i(tag, "树连接：\\${serverConfig().serverName}\$shareName (treeId=$treeId)")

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
            handle.adapterFileId?.let { tree.adapter.closeFile(it) }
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
        val wantDirectory = createOptions and Smb2.FILE_DIRECTORY_FILE.toLong() != 0L
        val deleteOnClose = createOptions and Smb2.FILE_DELETE_ON_CLOSE.toLong() != 0L
        val writeIntent = wantsWrite(desiredAccess) || deleteOnClose

        if (writeIntent && !authenticator.authorize(session?.info, tree.shareName, true)) {
            return Response(Smb2.STATUS_ACCESS_DENIED, errorBody())
        }

        val adapter = tree.adapter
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

        if (handle.deleteOnClose && !handle.isDirectory) {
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
        if (handle.isDirectory) return Response(Smb2.STATUS_INVALID_PARAMETER, errorBody())
        val adapter = shareProviders()[handle.shareName] ?: return Response(Smb2.STATUS_INVALID_HANDLE, errorBody())
        val fileId = handle.adapterFileId ?: return Response(Smb2.STATUS_FILE_CLOSED, errorBody())

        val requested = length.coerceIn(1, MAX_READ_SIZE)
        val data = adapter.readFile(fileId, offset, requested)
            ?: return Response(Smb2.STATUS_END_OF_FILE, errorBody())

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

        val buffer = LeBuf(4096)
        var emitted = 0
        var index = handle.dirCursor
        while (index < matching.size) {
            val entry = matching[index]
            val encoded = encodeDirectoryEntry(infoClass, entry)
            if (emitted > 0 && buffer.size + encoded.size > outputLength) break
            val entryOffset = buffer.size
            buffer.bytes(encoded)
            emitted++
            index++
            if (index < matching.size) {
                val nextEntry = buffer.size
                buffer.setU32(entryOffset, (nextEntry - entryOffset).toLong())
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
                    buf.u8(0)
                    buf.zeros(24)       // ShortName
                }
                if (withFileId) {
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

    private fun readFileId(message: ByteArray): Long {
        val offset = accordingToCommand(message)
        return if (offset + 8 <= message.size) readU64(message, offset) else 0L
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
    }
}
