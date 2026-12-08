package com.example.smbserver.smb

import android.util.Log
import com.example.smbserver.model.ServerConfig
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime as SmbFileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.*
import com.hierynomus.mssmb2.messages.*
import com.hierynomus.protocol.Packet
import com.hierynomus.protocol.commons.buffer.Buffer
import com.hierynomus.smbj.common.SMBBuffer
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SmbProtocolHandler(
    private val requestData: ByteArray,
    private val authenticator: AndroidAuthenticator,
    private val shareProviders: Map<String, AndroidFileAdapter>,
    private val serverConfig: ServerConfig
) {
    private val TAG = "SmbProtocolHandler"

    private var currentSession: AndroidAuthenticator.SessionInfo? = null
    private var currentTreeId: String? = null
    private var openFiles = mutableMapOf<String, String>()

    fun process(): ByteArray? {
        return try {
            if (requestData.size < 4) return null

            val buffer = ByteBuffer.wrap(requestData).order(ByteOrder.LITTLE_ENDIAN)
            val protocol = buffer.int

            when (protocol) {
                0x424D53FF -> processSmb2(buffer)
                else -> {
                    Log.w(TAG, "Unknown protocol: 0x${protocol.toString(16)}")
                    null
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error processing request", e)
            null
        }
    }

    private fun processSmb2(buffer: ByteBuffer): ByteArray {
        val responseBuffer = ByteArrayOutputStream()
        
        responseBuffer.write(0x00)
        responseBuffer.write(0x00)
        responseBuffer.write(0x00)
        responseBuffer.write(0x00)

        responseBuffer.write("SMB".toByteArray())
        responseBuffer.write(0xFF)

        return responseBuffer.toByteArray()
    }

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
        output.write(0xFF)
        
        val header = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        header.putShort(64.toShort())
        header.putShort(0x0210.toShort())
        header.putInt(status)
        header.putShort(command.toShort())
        header.putShort(0x0001)
        header.putInt(0)
        header.putInt(0)
        header.putLong(messageId)
        
        if (sessionId != null && sessionId.size == 16) {
            header.put(sessionId)
        } else {
            header.put(ByteArray(16))
        }
        
        header.put(ByteArray(16))
        
        output.write(header.array())
    }

    companion object {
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
