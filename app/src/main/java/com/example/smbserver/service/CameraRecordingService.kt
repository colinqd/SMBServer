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
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.smbserver.MainActivity
import com.example.smbserver.R
import com.example.smbserver.camera.CameraRepository
import com.example.smbserver.camera.RecordingSettingsRepository
import com.example.smbserver.camera.RecordingStorage
import com.example.smbserver.camera.RtspRecorder
import com.example.smbserver.manager.ConfigManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class CameraRecordingService : Service() {

    enum class Status { IDLE, CONNECTING, RECORDING, STOPPING, ERROR }

    data class UiState(
        val status: Status = Status.IDLE,
        val cameraName: String = "",
        val mediaInfo: String = "",
        val startedAtMs: Long = 0L,
        val elapsedMs: Long = 0L,
        val bytes: Long = 0L,
        val message: String? = null,
        val completedFile: File? = null
    )

    companion object {
        const val ACTION_START = "com.example.smbserver.camera.START"
        const val ACTION_STOP = "com.example.smbserver.camera.STOP"
        const val EXTRA_CAMERA_ID = "camera_id"
        private const val CHANNEL_ID = "camera_recording_channel"
        private const val NOTIFICATION_ID = 1002

        private val _state = MutableStateFlow(UiState())
        val state: StateFlow<UiState> = _state
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var configManager: ConfigManager
    private lateinit var cameraRepository: CameraRepository
    private lateinit var settingsRepository: RecordingSettingsRepository
    private var requestedCameraId: String? = null
    private var recorder: RtspRecorder? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var tickerJob: Job? = null
    private var startJob: Job? = null
    private var startRequested = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        configManager = ConfigManager.getInstance(this)
        cameraRepository = CameraRepository(this)
        settingsRepository = RecordingSettingsRepository(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        requestedCameraId = intent?.getStringExtra(EXTRA_CAMERA_ID)
        when (intent?.action) {
            ACTION_STOP -> stopRecording()
            else -> startRecording()
        }
        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (startRequested) return
        startRequested = true
        startForegroundNotification()

        val settings = settingsRepository.load()
        val cameras = cameraRepository.loadAll()
        val config = cameras.firstOrNull { it.id == requestedCameraId } ?: cameras.firstOrNull()
        if (config == null || config.rtspUrl.isBlank()) {
            failBeforeStart("请先填写并保存摄像头 RTSP 地址")
            return
        }
        val share = configManager.shares.value.firstOrNull { it.shareName == config.targetShareName }
        if (share == null) {
            failBeforeStart("请选择有效的目标共享目录")
            return
        }

        _state.value = UiState(
            status = Status.CONNECTING,
            cameraName = config.displayName,
            message = null
        )
        refreshNotification()

        startJob = scope.launch {
            // 开录前先按保留策略清理旧录像，避免写着写着空间不足
            withContext(Dispatchers.IO) {
                runCatching { RecordingStorage.applyRetention(configManager.shares.value, settings) }
            }
            val targetResult = withContext(Dispatchers.IO) {
                RecordingStorage.prepareTarget(share)
            }
            val recordingTarget = targetResult.getOrElse { error ->
                failBeforeStart(error.message ?: "录像目录不可用")
                return@launch
            }
            val password = withContext(Dispatchers.IO) { cameraRepository.password(config) }
            val newRecorder = RtspRecorder(
                context = this@CameraRecordingService,
                config = config,
                password = password,
                target = recordingTarget,
                settings = settings,
                nextTarget = { RecordingStorage.prepareTarget(share) },
                testOnly = false,
                callback = object : RtspRecorder.Callback {
                    override fun onConnected(mediaDescription: String) {
                        _state.value = _state.value.copy(
                            status = Status.RECORDING,
                            mediaInfo = mediaDescription,
                            startedAtMs = System.currentTimeMillis(),
                            elapsedMs = 0L
                        )
                        startTicker()
                        refreshNotification()
                    }

                    override fun onSegmentReady(file: File) {
                        scanFile(file)
                        _state.value = _state.value.copy(completedFile = file)
                        // 分段完成后顺便清理超出保留策略的旧录像
                        val settings = settingsRepository.load()
                        scope.launch(Dispatchers.IO) {
                            runCatching {
                                RecordingStorage.applyRetention(configManager.shares.value, settings)
                            }
                        }
                    }

                    override fun onFinished(result: RtspRecorder.Result) {
                        finishSession(result)
                    }
                }
            )
            recorder = newRecorder
            acquireWifiLock()
            newRecorder.start()
            refreshNotification()
        }
    }

    private fun stopRecording() {
        val current = recorder
        if (current == null) {
            startJob?.cancel()
            startJob = null
            startRequested = false
            _state.value = UiState(message = "录像已取消")
            releaseWifiLock()
            stopForegroundCompat()
            stopSelf()
            return
        }
        if (_state.value.status == Status.STOPPING) return
        _state.value = _state.value.copy(status = Status.STOPPING)
        refreshNotification()
        current.stop()
    }

    private fun finishSession(result: RtspRecorder.Result) {
        if (!startRequested) return
        startRequested = false
        tickerJob?.cancel()
        tickerJob = null
        releaseWifiLock()
        recorder = null

        result.outputFile?.let { scanFile(it) }

        val elapsed = _state.value.startedAtMs.takeIf { it > 0 }?.let {
            (System.currentTimeMillis() - it).coerceAtLeast(0L)
        } ?: _state.value.elapsedMs

        val audioNote = when {
            result.outputFile == null || result.audioIncluded -> ""
            result.audioSamples == 0 -> "；未收到可录制的 AAC 音频，文件仅含视频"
            else -> "；音频封装失败，已保留纯视频文件"
        }
        val segmentNote = if (result.segmentCount > 1) "（共 ${result.segmentCount} 段）" else ""
        val message = when {
            result.outputFile != null && result.error != null ->
                "已保存 ${result.outputFile.name}$segmentNote$audioNote；${result.error}"
            result.outputFile != null -> "录像已保存：${result.outputFile.name}$segmentNote$audioNote"
            result.error != null -> result.error
            else -> "录像已停止"
        }
        _state.value = _state.value.copy(
            status = if (result.outputFile == null && result.error != null) Status.ERROR else Status.IDLE,
            elapsedMs = elapsed,
            bytes = result.outputFile?.length() ?: _state.value.bytes,
            message = message,
            completedFile = result.outputFile
        )
        refreshNotification()
        stopForegroundCompat()
        stopSelf()
    }

    private fun scanFile(file: File) {
        runCatching {
            android.media.MediaScannerConnection.scanFile(
                this,
                arrayOf(file.absolutePath),
                arrayOf("video/mp4"),
                null
            )
        }
    }

    private fun failBeforeStart(message: String) {        startRequested = false
        releaseWifiLock()
        _state.value = _state.value.copy(status = Status.ERROR, message = message)
        refreshNotification()
        stopForegroundCompat()
        stopSelf()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                delay(1_000)
                val started = _state.value.startedAtMs
                if (started > 0L && _state.value.status == Status.RECORDING) {
                    val currentRecorder = recorder
                    _state.value = _state.value.copy(
                        elapsedMs = System.currentTimeMillis() - started,
                        bytes = currentRecorder?.currentBytes() ?: 0L
                    )
                    refreshNotification()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        val lock = wifiLock ?: wifiManager.createWifiLock(
            WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "SmbServer:camera-recording"
        ).also { it.setReferenceCounted(false) }
        wifiLock = lock
        runCatching { lock.acquire() }
    }

    private fun releaseWifiLock() {
        wifiLock?.let { runCatching { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "摄像头录像",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = "RTSP 摄像头录制状态" }
        manager.createNotificationChannel(channel)
    }

    private fun startForegroundNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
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

    private fun refreshNotification() {
        if (startRequested) {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this, 10, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, CameraRecordingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 11, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val state = _state.value
        val title = when (state.status) {
            Status.CONNECTING -> "正在连接摄像头"
            Status.RECORDING -> "正在录制：${state.cameraName}"
            Status.STOPPING -> "正在结束录像"
            Status.ERROR -> "录像失败"
            Status.IDLE -> "摄像头录像"
        }
        val content = when (state.status) {
            Status.RECORDING, Status.STOPPING ->
                "${formatDuration(state.elapsedMs)} · ${formatSize(state.bytes)}"
            Status.ERROR -> state.message ?: "无法开始录像"
            else -> state.mediaInfo.ifBlank { "准备 RTSP 录制" }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止", stopPendingIntent)
            .setOngoing(startRequested)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun formatDuration(ms: Long): String {
        val totalSeconds = ms / 1000
        return String.format(
            Locale.getDefault(),
            "%02d:%02d:%02d",
            totalSeconds / 3600,
            totalSeconds % 3600 / 60,
            totalSeconds % 60
        )
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.getDefault(), "%.2f GB", bytes / 1e9)
        bytes >= 1024L * 1024 -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.getDefault(), "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    override fun onDestroy() {
        recorder?.stop()
        recorder = null
        releaseWifiLock()
        tickerJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
