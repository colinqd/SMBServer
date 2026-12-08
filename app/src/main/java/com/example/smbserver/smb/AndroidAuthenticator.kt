package com.example.smbserver.smb

import com.example.smbserver.model.UserConfig
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.auth.Authenticator
import com.hierynomus.smbj.session.Session
import java.io.IOException
import java.util.*

class AndroidAuthenticator(
    private val users: Map<String, UserConfig>,
    private val allowAnonymous: Boolean = false
) {

    private val activeSessions = mutableMapOf<String, SessionInfo>()

    data class SessionInfo(
        val sessionId: String,
        val username: String,
        val connectedAt: Long = System.currentTimeMillis(),
        var lastActivity: Long = System.currentTimeMillis()
    )

    fun authenticate(username: String?, password: String?): SessionInfo? {
        if (username.isNullOrEmpty()) {
            return if (allowAnonymous) {
                val sessionId = UUID.randomUUID().toString()
                SessionInfo(sessionId, "anonymous").also {
                    activeSessions[sessionId] = it
                }
            } else null
        }

        val user = users[username] ?: return null
        if (user.password != password) return null

        val sessionId = UUID.randomUUID().toString()
        return SessionInfo(sessionId, username).also {
            activeSessions[sessionId] = it
        }
    }

    fun validateSession(sessionId: String): Boolean {
        return activeSessions.containsKey(sessionId)
    }

    fun getSession(sessionId: String): SessionInfo? {
        return activeSessions[sessionId]?.also {
            it.lastActivity = System.currentTimeMillis()
        }
    }

    fun disconnectSession(sessionId: String) {
        activeSessions.remove(sessionId)
    }

    fun getActiveSessions(): List<SessionInfo> {
        return activeSessions.values.toList()
    }

    fun getActiveSessionCount(): Int = activeSessions.size

    fun hasPermission(username: String, shareName: String, requiresWrite: Boolean): Boolean {
        if (username == "anonymous") {
            return !requiresWrite && allowAnonymous
        }
        
        val user = users[username] ?: return false
        return when (user.permissionLevel) {
            com.example.smbserver.model.PermissionLevel.READ_ONLY -> !requiresWrite
            com.example.smbserver.model.PermissionLevel.READ_WRITE -> true
            com.example.smbserver.model.PermissionLevel.FULL_CONTROL -> true
        }
    }
}
