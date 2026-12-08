package com.example.smbserver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.smbserver.MainActivity
import com.example.smbserver.R
import com.example.smbserver.manager.ConfigManager
import com.example.smbserver.manager.NetworkManager
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import com.example.smbserver.smb.SmbServerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * SMB 服务的前台服务容器。
 *
 * 职责：只做「生命周期 + 通知 + 状态暴露」；
 * 配置一律从 [ConfigManager] 读取，不再用 Intent Extra 传列表。
 */
class SmbForegroundService : Service() {

    private val tag = "SmbForegroundService"

    companion object {
        const val CHANNEL_ID = "smb_server_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.example.smbserver.action.START"
        const val ACTION_STOP = "com.example.smbserver.action.STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning

        private val _connectedClients = MutableStateFlow(0)
        val connectedClients: StateFlow<Int> = _connectedClients

        private val _serverIp = MutableStateFlow<String?>(null)
        val serverIp: StateFlow<String?> = _serverIp

        private val _lastError = MutableStateFlow<String?>(null)
        val lastError: StateFlow<String?> = _lastError
    }

    private val binder = LocalBinder()
    private lateinit var configManager: ConfigManager
    private lateinit var smbServerManager: SmbServerManager
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var notificationManager: NotificationManager? = null
    private var startRequested = false

    inner class LocalBinder : Binder() {
        fun getService(): SmbForegroundService = this@SmbForegroundService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        Log.i(tag, "onCreate")
        configManager = ConfigManager.getInstance(this)
        smbServerManager = SmbServerManager(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        setupServerCallbacks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(tag, "onStartCommand: ${intent?.action}")
        when (intent?.action) {
            ACTION_START -> startServer()
            ACTION_STOP -> {
                stopServer()
                stopSelf()
            }
            else -> Unit
        }
        return START_STICKY
    }

    private fun setupServerCallbacks() {
        smbServerManager.onServerStateChanged = { running ->
            _isRunning.value = running
            _connectedClients.value = smbServerManager.getConnectedClientCount()
            refreshNotification()
        }
        smbServerManager.onClientConnected = { refreshNotification() }
        smbServerManager.onClientDisconnected = { refreshNotification() }
        smbServerManager.onError = { message ->
            Log.e(tag, "服务错误: $message")
            _lastError.value = message
            refreshNotification()
        }
    }

    fun startServer() {
        if (startRequested) {
            Log.w(tag, "已收到启动请求，忽略重复调用")
            return
        }
        startRequested = true

        // 前台通知必须尽快发出（系统限制 5s），先起通知再启动引擎
        startForegroundWithNotification()

        val config = configManager.serverConfig.value
        val shares = configManager.shares.value
        val users = configManager.users.value

        if (shares.none { it.isEnabled }) {
            _lastError.value = "没有启用中的共享目录"
            refreshNotification()
            stopSelf()
            return
        }

        _serverIp.value = NetworkManager.getLocalIpv4(this)
        smbServerManager.configure(config, shares, users)

        scope.launch {
            val success = withContext(Dispatchers.IO) { smbServerManager.start() }
            if (!success) {
                _isRunning.value = false
                refreshNotification()
                stopSelf()
            }
        }
    }

    fun stopServer() {
        startRequested = false
        smbServerManager.stop()
        _isRunning.value = false
        _connectedClients.value = 0
        _serverIp.value = null
        stopForegroundCompat()
    }

    /** 停止服务并退出前台。 */
    fun shutdown() {
        stopServer()
        stopSelf()
    }

    fun applyShares(shares: List<ShareConfig>) = smbServerManager.updateShares(shares)

    fun applyUsers(users: List<UserConfig>) = smbServerManager.updateUsers(users)

    fun getServerInfo(): SmbServerManager.ServerInfo = smbServerManager.getServerInfo()

    fun getConnectedClients() = smbServerManager.getConnectedClients()

    fun updateIpAddress() {
        if (smbServerManager.isRunning()) {
            _serverIp.value = NetworkManager.getLocalIpv4(this)
            refreshNotification()
        }
    }

    // ------------------------------------------------------------------ 通知

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "SMB 服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "SMB 服务器运行状态"
            setShowBadge(false)
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun refreshNotification() {
        notificationManager?.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, SmbForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val running = smbServerManager.isRunning()
        val clients = smbServerManager.getConnectedClientCount()
        val ip = _serverIp.value
        val error = _lastError.value

        val title = when {
            running -> "SMB 服务运行中"
            error != null -> "SMB 服务启动失败"
            else -> "SMB 服务已停止"
        }
        val content = when {
            running && ip != null -> "smb://$ip:${configManager.serverConfig.value.port} · $clients 个连接"
            running -> "运行中 · $clients 个连接"
            error != null -> error
            else -> "点击打开应用"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPendingIntent)
            .setOngoing(running)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        Log.i(tag, "onDestroy")
        smbServerManager.stop()
        scope.cancel()
        super.onDestroy()
    }
}
