package com.example.smbserver.smb

import com.example.smbserver.model.PermissionLevel
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import com.example.smbserver.util.PasswordHasher
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 会话与权限中心。
 *
 * 用户/共享配置通过 Provider 读取当前快照，因此运行中新增或删除用户无需重启服务。
 */
class AndroidAuthenticator(
    private val usersProvider: () -> Map<String, UserConfig>,
    private val sharesProvider: () -> Map<String, ShareConfig>,
    private val allowAnonymousProvider: () -> Boolean
) {

    private val activeSessions = ConcurrentHashMap<String, SessionInfo>()

    data class SessionInfo(
        val sessionId: String,
        val username: String,
        val connectedAt: Long = System.currentTimeMillis(),
        var lastActivity: Long = System.currentTimeMillis()
    ) {
        val isAnonymous: Boolean get() = username == ANONYMOUS_USER
    }

    /** 校验口令并创建会话；失败返回 null。 */
    fun authenticate(username: String?, password: String?): SessionInfo? {
        if (username.isNullOrEmpty()) {
            if (!allowAnonymousProvider()) return null
            return newSession(ANONYMOUS_USER)
        }

        val user = usersProvider()[username] ?: return null
        if (!PasswordHasher.verify(password ?: "", user.passwordHash)) return null
        return newSession(username)
    }

    private fun newSession(username: String): SessionInfo {
        val session = SessionInfo(UUID.randomUUID().toString(), username)
        activeSessions[session.sessionId] = session
        return session
    }

    fun validateSession(sessionId: String): Boolean = activeSessions.containsKey(sessionId)

    fun getSession(sessionId: String): SessionInfo? = activeSessions[sessionId]?.also {
        it.lastActivity = System.currentTimeMillis()
    }

    fun disconnectSession(sessionId: String) {
        activeSessions.remove(sessionId)
    }

    fun getActiveSessions(): List<SessionInfo> = activeSessions.values.toList()

    fun getActiveSessionCount(): Int = activeSessions.size

    fun disconnectAll() = activeSessions.clear()

    /**
     * 校验会话对某个共享（null 表示非共享级操作）是否有指定权限。
     *
     * [requiresWrite] 为 true 时要求写权限；只读共享一律拒绝写入。
     */
    fun authorize(session: SessionInfo?, shareName: String?, requiresWrite: Boolean): Boolean {
        val current = session ?: return false
        if (current.isAnonymous) {
            return !requiresWrite && allowAnonymousProvider()
        }

        val user = usersProvider()[current.username] ?: return false
        val permissionAllowsWrite = when (user.permissionLevel) {
            PermissionLevel.READ_ONLY -> false
            PermissionLevel.READ_WRITE, PermissionLevel.FULL_CONTROL -> true
        }
        if (requiresWrite && !permissionAllowsWrite) return false

        if (shareName != null) {
            val share = sharesProvider()[shareName] ?: return false
            if (!share.isEnabled) return false
            if (requiresWrite && share.isReadOnly) return false
        }
        return true
    }

    companion object {
        const val ANONYMOUS_USER = "anonymous"
    }
}
