package com.example.smbserver.smb

import com.example.smbserver.model.PermissionLevel
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 账号、会话与权限中心。
 *
 * 只负责「凭据查询 + 权限判定 + 会话计数」，真正的 NTLM 报文处理在
 * [SmbProtocolHandler] 里；口令校验由 [NtlmCrypto] 完成。
 * 用户/共享配置通过 Provider 读取当前快照，因此运行中改配置无需重启服务。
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
        @Volatile var lastActivity: Long = System.currentTimeMillis()
    ) {
        val isAnonymous: Boolean get() = username == ANONYMOUS_USER
    }

    /** 按用户名查找账号（大小写不敏感，SMB 客户端常会改写大小写）。 */
    fun findUser(username: String): UserConfig? {
        val users = usersProvider()
        users[username]?.let { return it }
        return users.entries.firstOrNull { it.key.equals(username, ignoreCase = true) }?.value
    }

    fun allowsAnonymous(): Boolean = allowAnonymousProvider()

    /** 认证成功后登记会话，返回带 sessionId 的会话对象。 */
    fun registerSession(username: String): SessionInfo {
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

    fun disconnectByUsername(username: String) {
        activeSessions.values.removeAll { it.username == username }
    }

    fun getActiveSessions(): List<SessionInfo> = activeSessions.values.toList()

    fun getActiveSessionCount(): Int = activeSessions.size

    fun disconnectAll() = activeSessions.clear()

    /**
     * 校验会话对某个共享是否有指定权限。
     *
     * [requiresWrite] 为 true 时要求写权限；只读共享一律拒绕。
     */
    fun authorize(session: SessionInfo?, shareName: String?, requiresWrite: Boolean): Boolean {
        val current = session ?: return false
        if (current.isAnonymous) {
            if (requiresWrite || !allowAnonymousProvider()) return false
        } else {
            val user = findUser(current.username) ?: return false
            val canWrite = when (user.permissionLevel) {
                PermissionLevel.READ_ONLY -> false
                PermissionLevel.READ_WRITE, PermissionLevel.FULL_CONTROL -> true
            }
            if (requiresWrite && !canWrite) return false
        }

        if (shareName != null) {
            val share = sharesProvider()[shareName] ?: sharesProvider().entries
                .firstOrNull { it.key.equals(shareName, ignoreCase = true) }?.value
                ?: return false
            if (!share.isEnabled) return false
            if (requiresWrite && share.isReadOnly) return false
        }
        return true
    }

    companion object {
        const val ANONYMOUS_USER = "anonymous"
    }
}
