package com.example.smbserver.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.smbserver.manager.ConfigManager
import com.example.smbserver.service.SmbForegroundService

/**
 * 开机自启。
 *
 * 配置统一从 [ConfigManager] 读取（历史版本直接用另一个 prefs 文件名，导致开关永远不生效）。
 */
class BootReceiver : BroadcastReceiver() {

    private val tag = "BootReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val configManager = ConfigManager.getInstance(context)
        if (!configManager.isAutoStartEnabled()) {
            Log.i(tag, "未开启开机自启")
            return
        }
        if (configManager.shares.value.none { it.isEnabled }) {
            Log.w(tag, "没有启用中的共享，跳过自启")
            return
        }

        val serviceIntent = Intent(context, SmbForegroundService::class.java).apply {
            action = SmbForegroundService.ACTION_START
        }
        runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
            Log.i(tag, "开机自启 SMB 服务")
        }.onFailure { Log.e(tag, "自启失败", it) }
    }
}
