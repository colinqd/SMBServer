package com.example.smbserver.smb

import android.util.Log
import com.example.smbserver.model.ServerConfig
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * 单个客户端连接的 SMB 协议处理器。
 *
 * 一个连接只创建一个实例，会话/树/句柄状态随着连接生命周期存在；
 * 这是后续实现 NEGOTIATE / SESSION_SETUP / TREE_CONNECT 的前提。
 *
 * 当前实现仅做协议识别与记录，真正的报文解析与应答在阶段 3 完成。
 */
class SmbProtocolHandler(
    private val authenticator: AndroidAuthenticator,
    private val shareProviders: () -> Map<String, AndroidFileAdapter>,
    private val serverConfig: () -> ServerConfig
) {

    private val tag = "SmbProtocolHandler"

    private var session: AndroidAuthenticator.SessionInfo? = null
    private val treeConnections = ConcurrentHashMap<Long, String>()
    private val openHandles = ConcurrentHashMap<Long, OpenHandle>()

    private data class OpenHandle(
        val shareName: String,
        val fileId: String,
        val relPath: String,
        val writeAccess: Boolean
    )

    fun process(requestData: ByteArray): ByteArray? {
        if (requestData.size < 4) return null
        return try {
            val buffer = ByteBuffer.wrap(requestData).order(ByteOrder.LITTLE_ENDIAN)
            val head = buffer.int
            when {
                isSmb1(head) -> {
                    Log.w(tag, "收到 SMB1 请求，暂不支持")
                    null
                }
                isNbssSmb2(requestData) -> handleSmb2(requestData)
                else -> {
                    Log.w(tag, "未知协议头: 0x${head.toString(16)}")
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "解析请求失败", e)
            null
        }
    }

    private fun handleSmb2(requestData: ByteArray): ByteArray? {
        // TODO(阶段 3)：解析 NetBIOS 会话头 + SMB2 头部，按 Command 分发。
        Log.w(tag, "SMB2 请求尚未实现，收到 ${requestData.size} 字节（会话: ${session?.username}）")
        return null
    }

    fun close() {
        openHandles.values.forEach { handle ->
            shareProviders()[handle.shareName]?.closeFile(handle.fileId)
        }
        openHandles.clear()
        treeConnections.clear()
        session?.let { authenticator.disconnectSession(it.sessionId) }
        session = null
    }

    private fun isSmb1(head: Int): Boolean = head == SMB1_HEADER
    private fun isNbssSmb2(data: ByteArray): Boolean =
        data.size >= 8 && data[4] == 0xFE.toByte() && data[5] == 'S'.code.toByte() &&
            data[6] == 'M'.code.toByte() && data[7] == 'B'.code.toByte()

    private fun writeSmb2Header(
        output: ByteArrayOutputStream,
        command: Int,
        status: Int,
        sessionId: ByteArray?,
        messageId: Long
    ) {
        output.write(0x00)
        output.write(0x00)
        output.write(0x00)
        output.write(0x00)
        output.write("SMB".toByteArray())
        output.write(0xFE)

        val header = ByteBuffer.allocate(60).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(0x0040)
        header.putShort(0x0001)
        header.putInt(status)
        header.putShort(command.toShort())
        header.putShort(1)
        header.putInt(0)
        header.putInt(0)
        header.putLong(messageId)
        header.putInt(0)
        header.putInt(0)
        if (sessionId != null && sessionId.size == 8) header.put(sessionId) else header.put(ByteArray(8))
        header.put(ByteArray(16))
        output.write(header.array())
    }

    companion object {
        // 小端读取前 4 字节："FF 53 4D 42" -> 0x424D53FF
        private const val SMB1_HEADER = 0x424D53FF

        const val SMB2_NEGOTIATE = 0x0000
        const val SMB2_SESSION_SETUP = 0x0001
        const val SMB2_LOGOFF = 0x0002
        const val SMB2_TREE_CONNECT = 0x0003
        const val SMB2_TREE_DISCONNECT = 0x0004
        const val SMB2_CREATE = 0x0005
        const val SMB2_CLOSE = 0x0006
        const val SMB2_FLUSH = 0x0007
        const val SMB2_READ = 0x0008
        const val SMB2_WRITE = 0x0009
        const val SMB2_LOCK = 0x000A
        const val SMB2_IOCTL = 0x000B
        const val SMB2_CANCEL = 0x000C
        const val SMB2_ECHO = 0x000D
        const val SMB2_QUERY_DIRECTORY = 0x000E
        const val SMB2_CHANGE_NOTIFY = 0x000F
        const val SMB2_QUERY_INFO = 0x0010
        const val SMB2_SET_INFO = 0x0011
        const val SMB2_OPLOCK_BREAK = 0x0012
    }
}
