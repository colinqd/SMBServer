package com.example.smbserver.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.smbserver.camera.CameraConfig
import com.example.smbserver.camera.CameraRepository
import com.example.smbserver.camera.RecordingFile
import com.example.smbserver.camera.RecordingSettings
import com.example.smbserver.camera.RecordingSettingsRepository
import com.example.smbserver.camera.RecordingStorage
import com.example.smbserver.camera.RtspRecorder
import com.example.smbserver.databinding.ActivityCameraBinding
import com.example.smbserver.manager.ConfigManager
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.service.CameraRecordingService
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CameraActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCameraBinding
    private lateinit var configManager: ConfigManager
    private lateinit var cameraRepository: CameraRepository
    private lateinit var settingsRepository: RecordingSettingsRepository
    private var shares: List<ShareConfig> = emptyList()
    private var cameras: List<CameraConfig> = emptyList()
    private var editingId: String? = null
    private var suppressCameraSelection = false
    private var testingRecorder: RtspRecorder? = null
    private var testing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbarCamera)
        binding.toolbarCamera.setNavigationOnClickListener { finish() }

        configManager = ConfigManager.getInstance(this)
        cameraRepository = CameraRepository(this)
        settingsRepository = RecordingSettingsRepository(this)

        setupShareSpinner()
        setupCameraSpinner()
        setupActions()
        loadCameras(selectId = null)
        observeRecordingState()
    }

    private fun setupShareSpinner() {
        shares = configManager.shares.value.filter { it.isEnabled && !it.isReadOnly }
        val labels = if (shares.isEmpty()) {
            listOf("没有可写共享，请先在主页添加")
        } else {
            shares.map { "${it.shareName}（${it.path}）" }
        }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerTargetShare.adapter = adapter
        binding.spinnerTargetShare.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val share = shares.getOrNull(position)
                binding.tvStorageHint.text = if (share == null) {
                    "请先在主页添加并启用一个可写共享"
                } else {
                    "保存到 ${share.path}/Recordings"
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun setupCameraSpinner() {
        val adapter = ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            ArrayList()
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        binding.spinnerCamera.adapter = adapter
        binding.spinnerCamera.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressCameraSelection) return
                cameras.getOrNull(position)?.let { showCamera(it) }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun setupActions() {
        binding.btnSaveCamera.setOnClickListener {
            saveCurrentConfig(showMessage = true)
        }
        binding.btnTestConnection.setOnClickListener { testConnection() }
        binding.btnToggleRecording.setOnClickListener { toggleRecording() }
        binding.btnRecordingSettings.setOnClickListener { showRecordingSettings() }
        binding.btnNewCamera.setOnClickListener {
            clearForm()
            showMessage("填写新的 RTSP 地址后点保存即可新增摄像头")
        }
        binding.btnDeleteCamera.setOnClickListener { confirmDeleteCamera() }
    }

    private fun loadCameras(selectId: String?) {
        cameras = cameraRepository.loadAll()
        val adapter = binding.spinnerCamera.adapter as? ArrayAdapter<String>
        suppressCameraSelection = true
        adapter?.clear()
        adapter?.addAll(cameras.map { it.displayName })
        adapter?.notifyDataSetChanged()
        suppressCameraSelection = false

        when {
            cameras.isEmpty() -> clearForm()
            else -> {
                val index = cameras.indexOfFirst { it.id == selectId }.takeIf { it >= 0 } ?: 0
                binding.spinnerCamera.setSelection(index)
                showCamera(cameras[index])
            }
        }
        refreshRecordings()
    }

    private fun showCamera(config: CameraConfig) {
        editingId = config.id
        binding.etCameraName.setText(config.name)
        binding.etRtspUrl.setText(config.rtspUrl)
        binding.etRtspUsername.setText(config.username)
        binding.etRtspPassword.text?.clear()
        val index = shares.indexOfFirst { it.shareName == config.targetShareName }
        if (index >= 0) binding.spinnerTargetShare.setSelection(index)
    }

    private fun clearForm() {
        editingId = null
        binding.etCameraName.text?.clear()
        binding.etRtspUrl.text?.clear()
        binding.etRtspUsername.text?.clear()
        binding.etRtspPassword.text?.clear()
    }

    private fun collectInput(): CameraConfig? {
        val url = binding.etRtspUrl.text?.toString()?.trim().orEmpty()
        if (!url.startsWith("rtsp://", ignoreCase = true)) {
            showMessage("请输入有效的 rtsp:// 地址")
            return null
        }
        val selectedShare = shares.getOrNull(binding.spinnerTargetShare.selectedItemPosition)
        return CameraConfig(
            id = editingId ?: CameraConfig().id,
            name = binding.etCameraName.text?.toString()?.trim().orEmpty(),
            rtspUrl = url,
            username = binding.etRtspUsername.text?.toString()?.trim().orEmpty(),
            targetShareName = selectedShare?.shareName.orEmpty()
        )
    }

    private fun saveCurrentConfig(showMessage: Boolean): CameraConfig? {
        val input = collectInput() ?: return null
        val typedPassword = binding.etRtspPassword.text?.toString().orEmpty()
        val storedCipher = cameraRepository.find(input.id)?.passwordCipher.orEmpty()
        if (typedPassword.isEmpty() && storedCipher.isEmpty() && input.username.isNotEmpty()) {
            showMessage("请输入 RTSP 密码；匿名访问可将用户名和密码都留空")
            return null
        }
        val saved = cameraRepository.save(input, typedPassword)
        editingId = saved.id
        binding.etRtspPassword.text?.clear()
        loadCameras(selectId = saved.id)
        if (showMessage) showMessage("摄像头配置已保存，密码已加密")
        return saved
    }

    private fun confirmDeleteCamera() {
        val id = editingId
        if (id == null) {
            showMessage("当前没有已保存的摄像头")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除摄像头")
            .setMessage("只删除配置，不会删除已录制的文件。")
            .setPositiveButton("删除") { _, _ ->
                cameraRepository.delete(id)
                loadCameras(selectId = null)
                showMessage("摄像头配置已删除")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun testConnection() {
        if (testing) return
        val config = saveCurrentConfig(showMessage = false) ?: return
        val password = cameraRepository.password(config)
        testing = true
        binding.btnTestConnection.isEnabled = false
        binding.btnTestConnection.text = "测试中..."
        binding.tvRecordingStatus.text = "正在测试 RTSP 连接..."

        val recorder = RtspRecorder(
            context = this,
            config = config,
            password = password,
            target = null,
            testOnly = true,
            callback = object : RtspRecorder.Callback {
                override fun onConnected(mediaDescription: String) {
                    runOnUiThread {
                        binding.tvRecordingStatus.text = "连接成功：$mediaDescription"
                    }
                }

                override fun onFinished(result: RtspRecorder.Result) {
                    runOnUiThread {
                        testing = false
                        testingRecorder = null
                        binding.btnTestConnection.isEnabled = true
                        binding.btnTestConnection.text = "测试连接"
                        binding.tvRecordingStatus.text = if (result.error != null) {
                            "测试失败：${result.error}"
                        } else {
                            "连接成功，可开始手动录像"
                        }
                    }
                }
            }
        )
        testingRecorder = recorder
        recorder.start()
    }

    private fun toggleRecording() {
        val state = CameraRecordingService.state.value
        if (state.status == CameraRecordingService.Status.RECORDING ||
            state.status == CameraRecordingService.Status.CONNECTING ||
            state.status == CameraRecordingService.Status.STOPPING
        ) {
            val intent = Intent(this, CameraRecordingService::class.java).apply {
                action = CameraRecordingService.ACTION_STOP
            }
            startService(intent)
            return
        }

        val config = saveCurrentConfig(showMessage = false) ?: return
        if (config.targetShareName.isBlank()) {
            showMessage("请选择可写共享作为录像目录")
            return
        }
        val intent = Intent(this, CameraRecordingService::class.java).apply {
            action = CameraRecordingService.ACTION_START
            putExtra(CameraRecordingService.EXTRA_CAMERA_ID, config.id)
        }
        ContextCompat.startForegroundService(this, intent)
        showMessage("正在启动 ${config.displayName} 的录像...")
    }

    private fun showRecordingSettings() {
        val current = settingsRepository.load()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val segmentMinutes = addNumberField(container, "单段时长（分钟，0 = 不按时间切）", current.segmentMinutes)
        val segmentMb = addNumberField(container, "单段大小（MB，0 = 不按大小切）", current.segmentMegabytes)
        val retentionDays = addNumberField(container, "保留天数（0 = 不限）", current.retentionDays)
        val retentionMb = addNumberField(container, "容量上限（MB，0 = 不限）", current.retentionMegabytes)

        AlertDialog.Builder(this)
            .setTitle("录像设置")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                settingsRepository.save(
                    RecordingSettings(
                        segmentMinutes = segmentMinutes(),
                        segmentMegabytes = segmentMb(),
                        retentionDays = retentionDays(),
                        retentionMegabytes = retentionMb()
                    )
                )
                showMessage("设置已保存，下次开始录像时生效")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun addNumberField(parent: LinearLayout, hint: String, value: Int): () -> Int {
        val input = EditText(this).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(value.toString())
            setSingleLine()
        }
        parent.addView(
            input,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        return { input.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0 }
    }

    private fun observeRecordingState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CameraRecordingService.state.collect { state ->
                    renderRecordingState(state)
                    if (state.completedFile != null) refreshRecordings()
                }
            }
        }
    }

    private fun renderRecordingState(state: CameraRecordingService.UiState) {
        val active = state.status == CameraRecordingService.Status.RECORDING ||
            state.status == CameraRecordingService.Status.CONNECTING ||
            state.status == CameraRecordingService.Status.STOPPING
        binding.btnToggleRecording.text = when (state.status) {
            CameraRecordingService.Status.RECORDING,
            CameraRecordingService.Status.CONNECTING,
            CameraRecordingService.Status.STOPPING -> "停止录像"
            else -> "开始录像"
        }
        binding.btnToggleRecording.isEnabled = state.status != CameraRecordingService.Status.STOPPING

        val duration = formatDuration(state.elapsedMs)
        val size = formatSize(state.bytes)
        binding.tvRecordingStatus.text = buildString {
            append(
                when (state.status) {
                    CameraRecordingService.Status.IDLE -> "未开始"
                    CameraRecordingService.Status.CONNECTING -> "正在连接摄像头..."
                    CameraRecordingService.Status.RECORDING ->
                        "录制中 $duration · $size" + if (state.cameraName.isNotBlank()) " · ${state.cameraName}" else ""
                    CameraRecordingService.Status.STOPPING -> "正在完成 MP4 收尾..."
                    CameraRecordingService.Status.ERROR -> "录像失败"
                }
            )
            if (state.mediaInfo.isNotBlank() && state.status == CameraRecordingService.Status.RECORDING) {
                append("\n媒体：").append(state.mediaInfo)
            }
            if (state.message != null) append("\n").append(state.message)
        }
        if (!active && state.status == CameraRecordingService.Status.IDLE && state.message == null) {
            binding.tvRecordingStatus.text = "未开始"
        }
    }

    private fun refreshRecordings() {
        lifecycleScope.launch {
            val recordings = withContext(Dispatchers.IO) {
                RecordingStorage.listCompleted(configManager.shares.value)
            }
            renderRecordings(recordings)
        }
    }

    private fun renderRecordings(recordings: List<RecordingFile>) {
        val container = binding.llRecordings
        container.removeAllViews()
        binding.tvRecordingsEmpty.visibility = if (recordings.isEmpty()) View.VISIBLE else View.GONE
        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        recordings.take(50).forEach { recording ->
            val text = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding(dp(12), dp(12), dp(12), dp(12))
                isClickable = true
                isFocusable = true
                text = "${recording.file.name}\n" +
                    "${dateFormat.format(Date(recording.startedAtEpochMs))} · " +
                    formatSize(recording.sizeBytes) + " · 共享 ${recording.shareName}"
                setTextColor(ContextCompat.getColor(this@CameraActivity, android.R.color.primary_text_light))
                setOnClickListener { openRecording(recording) }
                setOnLongClickListener {
                    confirmDeleteRecording(recording)
                    true
                }
            }
            container.addView(text)
        }
    }

    private fun confirmDeleteRecording(recording: RecordingFile) {
        AlertDialog.Builder(this)
            .setTitle("删除录像")
            .setMessage("${recording.file.name}\n${formatSize(recording.sizeBytes)}")
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    val share = configManager.shares.value
                        .firstOrNull { it.shareName == recording.shareName }
                    val deleted = withContext(Dispatchers.IO) {
                        if (share == null) false
                        else RecordingStorage.deleteRecording(share, recording.file)
                    }
                    showMessage(if (deleted) "已删除 ${recording.file.name}" else "删除失败")
                    refreshRecordings()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openRecording(recording: RecordingFile) {
        val uri = Uri.Builder()
            .scheme(ContentResolverScheme)
            .authority("$packageName.recording")
            .appendPath(recording.file.name)
            .build()
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newUri(contentResolver, recording.file.name, uri)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            showMessage("没有可播放 MP4 的应用")
        } catch (_: SecurityException) {
            showMessage("无法授权播放器读取该录像")
        }
    }

    private fun showMessage(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }

    private fun formatDuration(ms: Long): String {
        val seconds = ms / 1000
        return String.format(
            Locale.getDefault(), "%02d:%02d:%02d",
            seconds / 3600, seconds % 3600 / 60, seconds % 60
        )
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format(Locale.getDefault(), "%.2f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024))
        bytes >= 1024L -> String.format(Locale.getDefault(), "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        if (isFinishing) testingRecorder?.stop()
        super.onDestroy()
    }

    companion object {
        private const val ContentResolverScheme = "content"
    }
}
