package com.example.smbserver.manager

import android.content.Context
import android.content.SharedPreferences
import com.example.smbserver.model.PermissionLevel
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import com.example.smbserver.util.PasswordHasher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 进程内唯一的配置数据源（SharedPreferences 缓存层）。
 *
 * 约定：
 * - Activity / Service / Receiver 均通过 [getInstance] 取同一实例，不再各自 new。
 * - 口令只存 PBKDF2 派生值；旧版本遗留的明文在首次加载时自动迁移。
 * - 对外导出的配置默认不含口令。
 */
class ConfigManager private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _serverConfig = MutableStateFlow(loadServerConfig())
    val serverConfig: StateFlow<ServerConfig> = _serverConfig

    private val _shares = MutableStateFlow(loadShares())
    val shares: StateFlow<List<ShareConfig>> = _shares

    private val _users = MutableStateFlow(loadUsers())
    val users: StateFlow<List<UserConfig>> = _users

    private val _autoStart = MutableStateFlow(boolPref(KEY_AUTO_START, false))
    val autoStart: StateFlow<Boolean> = _autoStart

    private val _highPerfMode = MutableStateFlow(boolPref(KEY_HIGH_PERF_MODE, false))
    val highPerfMode: StateFlow<Boolean> = _highPerfMode

    init {
        migrateLegacyPasswords()
    }

    companion object {
        const val PREFS_NAME = "smb_server_config"

        const val KEY_PORT = "port"
        const val KEY_SERVER_NAME = "server_name"
        const val KEY_WORKGROUP = "workgroup"
        const val KEY_MAX_CONNECTIONS = "max_connections"
        const val KEY_IDLE_TIMEOUT_MINUTES = "idle_timeout_minutes"
        const val KEY_ALLOW_ANONYMOUS = "allow_anonymous"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_HIGH_PERF_MODE = "high_perf_mode"
        const val KEY_SHARES = "shares"
        const val KEY_USERS = "users"

        const val DEFAULT_PORT = 4450
        const val DEFAULT_SERVER_NAME = "ANDROID-SMB"
        const val DEFAULT_WORKGROUP = "WORKGROUP"
        const val DEFAULT_MAX_CONNECTIONS = 10
        const val DEFAULT_IDLE_TIMEOUT_MINUTES = 30

        @Volatile
        private var instance: ConfigManager? = null

        fun getInstance(context: Context): ConfigManager =
            instance ?: synchronized(this) {
                instance ?: ConfigManager(context).also { instance = it }
            }
    }

    // ---------------------------------------------------------------- 服务器配置

    @Synchronized
    fun saveServerConfig(config: ServerConfig) {
        prefs.edit()
            .putInt(KEY_PORT, config.port)
            .putString(KEY_SERVER_NAME, config.serverName)
            .putString(KEY_WORKGROUP, config.workgroup)
            .putInt(KEY_MAX_CONNECTIONS, config.maxConnections)
            .putInt(KEY_IDLE_TIMEOUT_MINUTES, config.idleTimeoutMinutes)
            .putBoolean(KEY_ALLOW_ANONYMOUS, config.allowAnonymous)
            .apply()
        _serverConfig.value = config
    }

    private fun loadServerConfig(): ServerConfig = ServerConfig(
        port = intPref(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535),
        serverName = stringPref(KEY_SERVER_NAME, DEFAULT_SERVER_NAME).ifBlank { DEFAULT_SERVER_NAME },
        workgroup = stringPref(KEY_WORKGROUP, DEFAULT_WORKGROUP).ifBlank { DEFAULT_WORKGROUP },
        maxConnections = intPref(KEY_MAX_CONNECTIONS, DEFAULT_MAX_CONNECTIONS).coerceIn(1, 128),
        idleTimeoutMinutes = intPref(KEY_IDLE_TIMEOUT_MINUTES, DEFAULT_IDLE_TIMEOUT_MINUTES)
            .coerceIn(0, 1440),
        allowAnonymous = boolPref(KEY_ALLOW_ANONYMOUS, false)
    )

    // 旧版本/手工修改过的 prefs 可能出现类型不一致（例如 port 存成 String），
    // 直接 getInt 会抛 ClassCastException 并导致启动即崩，这里统一容错。
    private fun intPref(key: String, def: Int): Int = try {
        prefs.getInt(key, def)
    } catch (e: ClassCastException) {
        prefs.getString(key, null)?.trim()?.toIntOrNull() ?: def
    }

    private fun stringPref(key: String, def: String): String = runCatching {
        prefs.getString(key, def) ?: def
    }.getOrElse { runCatching { prefs.getInt(key, 0).toString() }.getOrDefault(def) }

    private fun boolPref(key: String, def: Boolean): Boolean = try {
        prefs.getBoolean(key, def)
    } catch (e: ClassCastException) {
        prefs.getString(key, null)?.toBooleanStrictOrNull() ?: def
    }

    @Synchronized
    fun setAutoStart(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START, enabled).apply()
        _autoStart.value = enabled
    }

    fun isAutoStartEnabled(): Boolean = _autoStart.value

    @Synchronized
    fun setHighPerfMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HIGH_PERF_MODE, enabled).apply()
        _highPerfMode.value = enabled
    }

    fun isHighPerfModeEnabled(): Boolean = _highPerfMode.value

    // ---------------------------------------------------------------- 共享目录

    @Synchronized
    fun addShare(share: ShareConfig): Boolean {
        if (_shares.value.any { it.shareName.equals(share.shareName, ignoreCase = true) }) return false
        saveShares(_shares.value + share)
        return true
    }

    @Synchronized
    fun updateShare(originalName: String, share: ShareConfig) {
        val list = _shares.value.toMutableList()
        val index = list.indexOfFirst { it.shareName.equals(originalName, ignoreCase = true) }
        if (index >= 0) {
            list[index] = share
            saveShares(list)
        }
    }

    @Synchronized
    fun removeShare(shareName: String) {
        saveShares(_shares.value.filterNot { it.shareName.equals(shareName, ignoreCase = true) })
    }

    @Synchronized
    fun setShareEnabled(shareName: String, enabled: Boolean) {
        saveShares(_shares.value.map {
            if (it.shareName.equals(shareName, ignoreCase = true)) it.copy(isEnabled = enabled) else it
        })
    }

    private fun saveShares(shares: List<ShareConfig>) {
        val array = JSONArray()
        shares.forEach { share ->
            array.put(JSONObject().apply {
                put("shareName", share.shareName)
                put("path", share.path)
                put("isReadOnly", share.isReadOnly)
                put("isEnabled", share.isEnabled)
                put("description", share.description)
            })
        }
        prefs.edit().putString(KEY_SHARES, array.toString()).apply()
        _shares.value = shares
    }

    private fun loadShares(): List<ShareConfig> {
        val json = prefs.getString(KEY_SHARES, null) ?: return emptyList()
        return try {
        val array = JSONArray(json)
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            ShareConfig(
                shareName = item.getString("shareName"),
                path = item.getString("path"),
                isReadOnly = item.optBoolean("isReadOnly", false),
                isEnabled = item.optBoolean("isEnabled", true),
                description = item.optString("description", "")
            )
        }
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ---------------------------------------------------------------- 用户

    /** 新增或按用户名覆盖（passwordHash 必须是已哈希值，明文请先经 [PasswordHasher.hash]）。 */
    @Synchronized
    fun upsertUser(user: UserConfig) {
        val list = _users.value.filterNot { it.username == user.username } + user
        saveUsers(list)
    }

    @Synchronized
    fun removeUser(username: String) {
        saveUsers(_users.value.filterNot { it.username == username })
    }

    private fun saveUsers(users: List<UserConfig>) {
        val array = JSONArray()
        users.forEach { user ->
            array.put(JSONObject().apply {
                put("username", user.username)
                put("passwordHash", user.passwordHash)
                put("ntHash", user.ntHash)
                put("permissionLevel", user.permissionLevel.name)
            })
        }
        prefs.edit().putString(KEY_USERS, array.toString()).apply()
        _users.value = users
    }

    private fun loadUsers(): List<UserConfig> {
        val json = prefs.getString(KEY_USERS, null) ?: return emptyList()
        return try {
        val array = JSONArray(json)
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            UserConfig(
                username = item.getString("username"),
                // 兼容旧字段名 password；新字段为 passwordHash
                passwordHash = item.optString("passwordHash").ifEmpty { item.optString("password") },
                permissionLevel = runCatching {
                    PermissionLevel.valueOf(item.getString("permissionLevel"))
                }.getOrDefault(PermissionLevel.READ_WRITE),
                ntHash = item.optString("ntHash")
            )
        }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 把历史版本遗留的明文口令就地升级为哈希。 */
    @Synchronized
    private fun migrateLegacyPasswords() {
        val legacy = _users.value.filter { it.passwordHash.isNotEmpty() && !PasswordHasher.isHashed(it.passwordHash) }
        if (legacy.isEmpty()) return
        saveUsers(_users.value.map { user ->
            if (legacy.any { it.username == user.username }) {
                user.copy(passwordHash = PasswordHasher.hash(user.passwordHash))
            } else user
        })
    }

    // ---------------------------------------------------------------- 导入导出

    /** 导出配置 JSON；[includeSecrets] 为 false 时口令字段被剔除。 */
    fun exportConfig(includeSecrets: Boolean = false): String {
        val server = _serverConfig.value
        val config = JSONObject().apply {
            put("server", JSONObject().apply {
                put("port", server.port)
                put("serverName", server.serverName)
                put("workgroup", server.workgroup)
                put("maxConnections", server.maxConnections)
                put("idleTimeoutMinutes", server.idleTimeoutMinutes)
                put("allowAnonymous", server.allowAnonymous)
            })
            put("shares", JSONArray().apply {
                _shares.value.forEach { share ->
                    put(JSONObject().apply {
                        put("shareName", share.shareName)
                        put("path", share.path)
                        put("isReadOnly", share.isReadOnly)
                        put("isEnabled", share.isEnabled)
                        put("description", share.description)
                    })
                }
            })
            put("users", JSONArray().apply {
                _users.value.forEach { user ->
                    put(JSONObject().apply {
                        put("username", user.username)
                        put("permissionLevel", user.permissionLevel.name)
                        if (includeSecrets) put("passwordHash", user.passwordHash)
                    })
                }
            })
        }
        return config.toString(2)
    }

    @Synchronized
    fun importConfig(jsonString: String): Boolean = try {
        val config = JSONObject(jsonString)
        val serverJson = config.getJSONObject("server")
        saveServerConfig(
            ServerConfig(
                port = serverJson.getInt("port"),
                serverName = serverJson.getString("serverName"),
                workgroup = serverJson.optString("workgroup", DEFAULT_WORKGROUP),
                maxConnections = serverJson.optInt("maxConnections", DEFAULT_MAX_CONNECTIONS),
                idleTimeoutMinutes = serverJson.optInt(
                    "idleTimeoutMinutes",
                    DEFAULT_IDLE_TIMEOUT_MINUTES
                ).coerceIn(0, 1440),
                allowAnonymous = serverJson.optBoolean("allowAnonymous", false)
            )
        )

        val sharesArray = config.optJSONArray("shares") ?: JSONArray()
        saveShares((0 until sharesArray.length()).map { i ->
            val item = sharesArray.getJSONObject(i)
            ShareConfig(
                shareName = item.getString("shareName"),
                path = item.getString("path"),
                isReadOnly = item.optBoolean("isReadOnly", false),
                isEnabled = item.optBoolean("isEnabled", true),
                description = item.optString("description", "")
            )
        })

        val usersArray = config.optJSONArray("users") ?: JSONArray()
        saveUsers((0 until usersArray.length()).mapNotNull { i ->
            val item = usersArray.getJSONObject(i)
            val stored = item.optString("passwordHash").ifEmpty { item.optString("password") }
            if (stored.isEmpty()) return@mapNotNull null
            UserConfig(
                username = item.getString("username"),
                passwordHash = if (PasswordHasher.isHashed(stored)) stored else PasswordHasher.hash(stored),
                permissionLevel = runCatching {
                    PermissionLevel.valueOf(item.getString("permissionLevel"))
                }.getOrDefault(PermissionLevel.READ_WRITE),
                // 导入的是明文时顺手算出 NT Hash；已经哈希的旧数据只能留空，由用户重设口令
                ntHash = item.optString("ntHash").ifEmpty {
                    if (PasswordHasher.isHashed(stored)) "" else com.example.smbserver.smb.NtlmCrypto.ntHashHex(stored)
                }
            )
        })
        true
    } catch (e: Exception) {
        false
    }

    @Synchronized
    fun clearAllConfig() {
        prefs.edit().clear().apply()
        _serverConfig.value = ServerConfig()
        _shares.value = emptyList()
        _users.value = emptyList()
        _autoStart.value = false
    }
}
