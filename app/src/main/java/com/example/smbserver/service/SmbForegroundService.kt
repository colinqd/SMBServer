package com.example.smbserver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.text.format.Formatter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.smbserver.MainActivity
import com.example.smbserver.R
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import com.example.smbserver.smb.SmbServerManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class SmbForegroundService : Service() {

    private val TAG = "SmbForegroundService"
    
    companion object {
        const val CHANNEL_ID = "smb_server_channel"
        const val NOTIFICATION_ID = 1001
        
        const val ACTION_START = "com.example.smbserver.action.START"
        const val ACTION_STOP = "com.example.smbserver.action.STOP"
        const val ACTION_UPDATE_CONFIG = "com.example.smbserver.action.UPDATE_CONFIG"
        
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_SERVER_NAME = "extra_server_name"
        const val EXTRA_SHARES = "extra_shares"
        const val EXTRA_USERS = "extra_users"
        
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning
        
        private val _connectedClients = MutableStateFlow(0)
        val connectedClients: StateFlow<Int> = _connectedClients
        
        private val _serverIp = MutableStateFlow<String?>(null)
        val serverIp: StateFlow<String?> = _serverIp
    }

    private val binder = LocalBinder()
    private lateinit var smbServerManager: SmbServerManager
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    
    private var notificationManager: NotificationManager? = null

    inner class LocalBinder : Binder() {
        fun getService(): SmbForegroundService = this@SmbForegroundService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Service onCreate")
        
        smbServerManager = SmbServerManager(applicationContext)
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        
        createNotificationChannel()
        setupServerCallbacks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "Service onStartCommand: ${intent?.action}")
        
        when (intent?.action) {
            ACTION_START -> {
                val port = intent.getIntExtra(EXTRA_PORT, 4450)
                val serverName = intent.getStringExtra(EXTRA_SERVER_NAME) ?: "ANDROID-SMB"
                startServer(port, serverName)
            }
            ACTION_STOP -> {
                stopServer()
                stopSelf()
            }
            ACTION_UPDATE_CONFIG -> {
                updateConfiguration(intent)
            }
        }
        
        return START_STICKY
    }

    private fun setupServerCallbacks() {
        smbServerManager.onServerStateChanged = { isRunning ->
            _isRunning.value = isRunning
            updateNotification()
        }
        
        smbServerManager.onClientConnected = { clientId ->
            _connectedClients.value = smbServerManager.getConnectedClientCount()
            updateNotification()
        }
        
        smbServerManager.onClientDisconnected = { clientId ->
            _connectedClients.value = smbServerManager.getConnectedClientCount()
            updateNotification()
        }
        
        smbServerManager.onError = { error ->
            Log.e(TAG, "Server error: $error")
        }
    }

    private fun startServer(port: Int, serverName: String) {
        val ipAddress = getLocalIpAddress()
        _serverIp.value = ipAddress
        
        val config = ServerConfig(
            port = port,
            serverName = serverName
        )
        smbServerManager.configure(config)
        
        startForegroundWithNotification()
        
        scope.launch(Dispatchers.IO) {
            val success = smbServerManager.start()
            if (!success) {
                withContext(Dispatchers.Main) {
                    stopSelf()
                }
            }
        }
    }

    private fun stopServer() {
        smbServerManager.stop()
        _isRunning.value = false
        _connectedClients.value = 0
    }

    private fun updateConfiguration(intent: Intent) {
        val port = intent.getIntExtra(EXTRA_PORT, 4450)
        val serverName = intent.getStringExtra(EXTRA_SERVER_NAME) ?: "ANDROID-SMB"
        
        if (smbServerManager.isRunning()) {
            stopServer()
            startServer(port, serverName)
        }
    }

    private fun getLocalIpAddress(): String? {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ipAddress = wifiManager.connectionInfo.ipAddress
        return if (ipAddress != 0) {
            Formatter.formatIpAddress(ipAddress)
        } else null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SMB Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "SMB Server running status"
                setShowBadge(false)
            }
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification() {
        val notification = createNotification()
        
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

    private fun createNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        val stopIntent = Intent(this, SmbForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        
        val statusText = if (smbServerManager.isRunning()) {
            val clients = smbServerManager.getConnectedClientCount()
            "运行中 · $clients 个连接"
        } else {
            "已停止"
        }
        
        val ipAddress = _serverIp.value
        val contentText = if (ipAddress != null && smbServerManager.isRunning()) {
            "smb://$ipAddress:${smbServerManager.getServerInfo().port}"
        } else {
            statusText
        }
        
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SMB Server")
            .setContentText(contentText)
            .setSubText(statusText)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification() {
        if (smbServerManager.isRunning()) {
            notificationManager?.notify(NOTIFICATION_ID, createNotification())
        }
    }

    fun addShare(shareConfig: ShareConfig): Boolean {
        return smbServerManager.addShare(shareConfig)
    }

    fun removeShare(shareName: String): Boolean {
        return smbServerManager.removeShare(shareName)
    }

    fun addUser(userConfig: UserConfig) {
        smbServerManager.addUser(userConfig)
    }

    fun removeUser(username: String) {
        smbServerManager.removeUser(username)
    }

    fun getServerInfo() = smbServerManager.getServerInfo()

    fun getConnectedClients() = smbServerManager.getConnectedClients()

    fun getShares() = smbServerManager.getShares()

    fun getUsers() = smbServerManager.getUsers()

    override fun onDestroy() {
        Log.i(TAG, "Service onDestroy")
        stopServer()
        scope.cancel()
        super.onDestroy()
    }
}
