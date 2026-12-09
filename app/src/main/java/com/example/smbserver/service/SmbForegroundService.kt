package com.example.smbserver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private var wifiLock: WifiManager.WifiLock? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var notificationJob: Job? = null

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
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(tag, "onStartCommand: ${intent?.action}")
        when (intent?.action) {
            ACTION_START -> startServer()
            ACTION_STOP -> {
                stopServer()
                stopSelf()
            }
            else -> {
                // START_STICKY 被系统重启时 intent 为 null，需要自动恢复监听
                if (intent == null) {
                    Log.i(tag, "服务被系统重启，自动恢复 SMB 服务")
                    startServer()
                }
            }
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
            if (success) {
                acquireWifiLock()
                acquireCpuWakeLock()
                startNotificationTicker()
            } else {
                _isRunning.value = false
                refreshNotification()
                stopSelf()
            }
        }
    }

    fun stopServer() {
        startRequested = false
        releaseWifiLock()
        releaseCpuWakeLock()
        notificationJob?.cancel()
        notificationJob = null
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

    // ------------------------------------------------------------------ 保活

    /** 服务运行期间持有 Wi-Fi 高性能锁，避免锁屏后 Wi-Fi 省电导致传输中断。 */
    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        val lock = wifiLock ?: wifiManager.createWifiLock(
            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "SmbServer:wifi"
        ).apply {
            setReferenceCounted(false)
            wifiLock = this
        }
        runCatching { lock.acquire() }
            .onFailure { Log.w(tag, "获取 Wi-Fi 锁失败", it) }
    }

    private fun releaseWifiLock() {
        wifiLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
                .onFailure { Log.w(tag, "释放 Wi-Fi 锁失败", it) }
        }
        wifiLock = null
    }

    /** 高性能模式下额外持有 CPU 唤醒锁，保证息屏时大文件传输不被挂起。 */
    private fun acquireCpuWakeLock() {
        if (!configManager.isHighPerfModeEnabled()) return
        if (cpuWakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val lock = cpuWakeLock ?: powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SmbServer:cpu"
        ).apply {
            setReferenceCounted(false)
            cpuWakeLock = this
        }
        runCatching { lock.acquire() }
            .onFailure { Log.w(tag, "获取 CPU 唤醒锁失败", it) }
    }

    private fun releaseCpuWakeLock() {
        cpuWakeLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
                .onFailure { Log.w(tag, "释放 CPU 唤醒锁失败", it) }
        }
        cpuWakeLock = null
    }

    // ------------------------------------------------------------------ 网络变化

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = handleNetworkChanged()
            override fun onLost(network: Network) = handleNetworkChanged()
            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: LinkProperties
            ) = handleNetworkChanged()
        }
        runCatching { cm.registerNetworkCallback(request, callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(tag, "注册网络回调失败", it) }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        runCatching { cm?.unregisterNetworkCallback(callback) }
        networkCallback = null
    }

    /** 本机地址变化时更新状态并断开旧连接，客户端会自动用新地址重连。 */
    private fun handleNetworkChanged() {
        val newIp = NetworkManager.getLocalIpv4(this)
        if (newIp == _serverIp.value) return
        Log.i(tag, "本机地址变化: ${_serverIp.value} -> $newIp")
        _serverIp.value = newIp
        if (smbServerManager.isRunning()) {
            smbServerManager.disconnectAllClients("本机地址变化")
            refreshNotification()
        }
    }

    /** 每分钟刷新通知，让“最近活动”时间保持更新。 */
    private fun startNotificationTicker() {
        notificationJob?.cancel()
        notificationJob = scope.launch {
            while (isActive) {
                delay(60_000)
                if (_isRunning.value) refreshNotification()
            }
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
            // Android 14+ 使用 specialUse，避免 Android 15 对 dataSync 的 6 小时后台时限
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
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
        val lastActivity = smbServerManager.getConnectedClients().maxOfOrNull { it.lastActivityAt }
            ?.let { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it)) }
        val content = when {
            running && ip != null ->
                "smb://$ip:${configManager.serverConfig.value.port} · $clients 个连接" +
                    (lastActivity?.let { " · 最近活动 $it" } ?: "")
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
        unregisterNetworkCallback()
        stopServer()
        scope.cancel()
        super.onDestroy()
    }
}
