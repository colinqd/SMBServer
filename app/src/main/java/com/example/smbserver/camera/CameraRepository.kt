package com.example.smbserver.camera

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 摄像头配置仓库：支持多路摄像头，密码只保存密文。
 * 旧版本只存一条配置（[KEY_LEGACY]），首次读取时自动迁移成列表。
 */
class CameraRepository(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val credentialStore = CredentialStore()

    fun loadAll(): List<CameraConfig> {
        val json = prefs.getString(KEY_CAMERAS, null)
        if (json == null) return migrateLegacy()
        return runCatching {
            val array = JSONArray(json)
            val result = ArrayList<CameraConfig>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val config = obj.toConfig()
                if (config.rtspUrl.isNotBlank() || config.name.isNotBlank()) result.add(config)
            }
            result
        }.getOrDefault(emptyList())
    }

    fun find(id: String): CameraConfig? = loadAll().firstOrNull { it.id == id }

    /** [newPassword] 为 null 或空时保留已保存密码；按 [CameraConfig.id] 新增或更新。 */
    fun save(config: CameraConfig, newPassword: String? = null): CameraConfig {
        val all = loadAll().toMutableList()
        val index = all.indexOfFirst { it.id == config.id }
        val old = all.getOrNull(index)
        val passwordCipher = if (!newPassword.isNullOrEmpty()) {
            credentialStore.encrypt(newPassword)
        } else {
            config.passwordCipher.ifEmpty { old?.passwordCipher.orEmpty() }
        }
        val saved = config.copy(passwordCipher = passwordCipher)
        if (index >= 0) all[index] = saved else all.add(saved)
        persist(all)
        return saved
    }

    fun delete(id: String) {
        persist(loadAll().filterNot { it.id == id })
    }

    fun password(config: CameraConfig): String =
        credentialStore.decrypt(config.passwordCipher).orEmpty()

    private fun persist(cameras: List<CameraConfig>) {
        val array = JSONArray()
        cameras.forEach { camera ->
            array.put(JSONObject().apply {
                put("id", camera.id)
                put("name", camera.name)
                put("rtspUrl", camera.rtspUrl)
                put("username", camera.username)
                put("targetShareName", camera.targetShareName)
                put("passwordCipher", camera.passwordCipher)
            })
        }
        prefs.edit().putString(KEY_CAMERAS, array.toString()).apply()
    }

    private fun migrateLegacy(): List<CameraConfig> {
        val legacy = prefs.getString(KEY_LEGACY, null) ?: return emptyList()
        val config = runCatching {
            val obj = JSONObject(legacy)
            CameraConfig(
                name = obj.optString("name"),
                rtspUrl = obj.optString("rtspUrl"),
                username = obj.optString("username"),
                targetShareName = obj.optString("targetShareName"),
                passwordCipher = obj.optString("passwordCipher")
            )
        }.getOrNull() ?: return emptyList()
        val migrated = listOf(config)
        persist(migrated)
        prefs.edit().remove(KEY_LEGACY).apply()
        return migrated
    }

    private fun JSONObject.toConfig() = CameraConfig(
        id = optString("id").ifBlank { java.util.UUID.randomUUID().toString() },
        name = optString("name"),
        rtspUrl = optString("rtspUrl"),
        username = optString("username"),
        targetShareName = optString("targetShareName"),
        passwordCipher = optString("passwordCipher")
    )

    companion object {
        private const val PREFS_NAME = "camera_recording_config"
        private const val KEY_CAMERAS = "cameras_v2"
        private const val KEY_LEGACY = "single_camera_v1"
    }
}
