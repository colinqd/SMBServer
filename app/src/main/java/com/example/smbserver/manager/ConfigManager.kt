package com.example.smbserver.manager

import android.content.Context
import android.content.SharedPreferences
import com.example.smbserver.model.PermissionLevel
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import com.example.smbserver.receiver.BootReceiver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

class ConfigManager(private val context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    
    private val _serverConfig = MutableStateFlow(loadServerConfig())
    val serverConfig: StateFlow<ServerConfig> = _serverConfig
    
    private val _shares = MutableStateFlow(loadShares())
    val shares: StateFlow<List<ShareConfig>> = _shares
    
    private val _users = MutableStateFlow(loadUsers())
    val users: StateFlow<List<UserConfig>> = _users

    companion object {
        const val PREFS_NAME = "smb_server_config"
        
        const val KEY_PORT = "port"
        const val KEY_SERVER_NAME = "server_name"
        const val KEY_WORKGROUP = "workgroup"
        const val KEY_MAX_CONNECTIONS = "max_connections"
        const val KEY_ALLOW_ANONYMOUS = "allow_anonymous"
        const val KEY_AUTO_START = "auto_start"
        const val KEY_SHARES = "shares"
        const val KEY_USERS = "users"
        
        const val DEFAULT_PORT = 4450
        const val DEFAULT_SERVER_NAME = "ANDROID-SMB"
        const val DEFAULT_WORKGROUP = "WORKGROUP"
        const val DEFAULT_MAX_CONNECTIONS = 10
    }

    fun saveServerConfig(config: ServerConfig) {
        prefs.edit()
            .putInt(KEY_PORT, config.port)
            .putString(KEY_SERVER_NAME, config.serverName)
            .putString(KEY_WORKGROUP, config.workgroup)
            .putInt(KEY_MAX_CONNECTIONS, config.maxConnections)
            .putBoolean(KEY_ALLOW_ANONYMOUS, config.allowAnonymous)
            .apply()
        
        _serverConfig.value = config
    }

    private fun loadServerConfig(): ServerConfig {
        return ServerConfig(
            port = prefs.getInt(KEY_PORT, DEFAULT_PORT),
            serverName = prefs.getString(KEY_SERVER_NAME, DEFAULT_SERVER_NAME) ?: DEFAULT_SERVER_NAME,
            workgroup = prefs.getString(KEY_WORKGROUP, DEFAULT_WORKGROUP) ?: DEFAULT_WORKGROUP,
            maxConnections = prefs.getInt(KEY_MAX_CONNECTIONS, DEFAULT_MAX_CONNECTIONS),
            allowAnonymous = prefs.getBoolean(KEY_ALLOW_ANONYMOUS, false)
        )
    }

    fun saveAutoStart(enabled: Boolean) {
        prefs.edit()
            .putBoolean(BootReceiver.KEY_AUTO_START, enabled)
            .apply()
    }

    fun isAutoStartEnabled(): Boolean {
        return prefs.getBoolean(BootReceiver.KEY_AUTO_START, false)
    }

    fun addShare(share: ShareConfig) {
        val currentShares = _shares.value.toMutableList()
        currentShares.add(share)
        saveShares(currentShares)
    }

    fun updateShare(shareName: String, share: ShareConfig) {
        val currentShares = _shares.value.toMutableList()
        val index = currentShares.indexOfFirst { it.shareName == shareName }
        if (index >= 0) {
            currentShares[index] = share
            saveShares(currentShares)
        }
    }

    fun removeShare(shareName: String) {
        val currentShares = _shares.value.toMutableList()
        currentShares.removeAll { it.shareName == shareName }
        saveShares(currentShares)
    }

    private fun saveShares(shares: List<ShareConfig>) {
        val jsonArray = JSONArray()
        shares.forEach { share ->
            jsonArray.put(JSONObject().apply {
                put("shareName", share.shareName)
                put("path", share.path)
                put("isReadOnly", share.isReadOnly)
                put("isEnabled", share.isEnabled)
                put("description", share.description)
            })
        }
        
        prefs.edit()
            .putString(KEY_SHARES, jsonArray.toString())
            .apply()
        
        _shares.value = shares
    }

    private fun loadShares(): List<ShareConfig> {
        val sharesJson = prefs.getString(KEY_SHARES, null) ?: return emptyList()
        
        return try {
            val jsonArray = JSONArray(sharesJson)
            (0 until jsonArray.length()).map { i ->
                val json = jsonArray.getJSONObject(i)
                ShareConfig(
                    shareName = json.getString("shareName"),
                    path = json.getString("path"),
                    isReadOnly = json.optBoolean("isReadOnly", false),
                    isEnabled = json.optBoolean("isEnabled", true),
                    description = json.optString("description", "")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun addUser(user: UserConfig) {
        val currentUsers = _users.value.toMutableList()
        currentUsers.removeAll { it.username == user.username }
        currentUsers.add(user)
        saveUsers(currentUsers)
    }

    fun removeUser(username: String) {
        val currentUsers = _users.value.toMutableList()
        currentUsers.removeAll { it.username == username }
        saveUsers(currentUsers)
    }

    private fun saveUsers(users: List<UserConfig>) {
        val jsonArray = JSONArray()
        users.forEach { user ->
            jsonArray.put(JSONObject().apply {
                put("username", user.username)
                put("password", user.password)
                put("permissionLevel", user.permissionLevel.name)
            })
        }
        
        prefs.edit()
            .putString(KEY_USERS, jsonArray.toString())
            .apply()
        
        _users.value = users
    }

    private fun loadUsers(): List<UserConfig> {
        val usersJson = prefs.getString(KEY_USERS, null) ?: return emptyList()
        
        return try {
            val jsonArray = JSONArray(usersJson)
            (0 until jsonArray.length()).map { i ->
                val json = jsonArray.getJSONObject(i)
                UserConfig(
                    username = json.getString("username"),
                    password = json.getString("password"),
                    permissionLevel = try {
                        PermissionLevel.valueOf(json.getString("permissionLevel"))
                    } catch (e: Exception) {
                        PermissionLevel.READ_WRITE
                    }
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun exportConfig(): String {
        val config = JSONObject().apply {
            put("server", JSONObject().apply {
                put("port", _serverConfig.value.port)
                put("serverName", _serverConfig.value.serverName)
                put("workgroup", _serverConfig.value.workgroup)
                put("maxConnections", _serverConfig.value.maxConnections)
                put("allowAnonymous", _serverConfig.value.allowAnonymous)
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
                        put("password", user.password)
                        put("permissionLevel", user.permissionLevel.name)
                    })
                }
            })
        }
        
        return config.toString(2)
    }

    fun importConfig(jsonString: String): Boolean {
        return try {
            val config = JSONObject(jsonString)
            
            val serverJson = config.getJSONObject("server")
            saveServerConfig(
                ServerConfig(
                    port = serverJson.getInt("port"),
                    serverName = serverJson.getString("serverName"),
                    workgroup = serverJson.getString("workgroup"),
                    maxConnections = serverJson.getInt("maxConnections"),
                    allowAnonymous = serverJson.getBoolean("allowAnonymous")
                )
            )
            
            val sharesArray = config.getJSONArray("shares")
            val sharesList = mutableListOf<ShareConfig>()
            for (i in 0 until sharesArray.length()) {
                val shareJson = sharesArray.getJSONObject(i)
                sharesList.add(
                    ShareConfig(
                        shareName = shareJson.getString("shareName"),
                        path = shareJson.getString("path"),
                        isReadOnly = shareJson.optBoolean("isReadOnly", false),
                        isEnabled = shareJson.optBoolean("isEnabled", true),
                        description = shareJson.optString("description", "")
                    )
                )
            }
            saveShares(sharesList)
            
            val usersArray = config.getJSONArray("users")
            val usersList = mutableListOf<UserConfig>()
            for (i in 0 until usersArray.length()) {
                val userJson = usersArray.getJSONObject(i)
                usersList.add(
                    UserConfig(
                        username = userJson.getString("username"),
                        password = userJson.getString("password"),
                        permissionLevel = PermissionLevel.valueOf(userJson.getString("permissionLevel"))
                    )
                )
            }
            saveUsers(usersList)
            
            true
        } catch (e: Exception) {
            false
        }
    }

    fun clearAllConfig() {
        prefs.edit().clear().apply()
        _serverConfig.value = ServerConfig()
        _shares.value = emptyList()
        _users.value = emptyList()
    }
}
