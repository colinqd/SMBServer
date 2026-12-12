package com.example.smbserver

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.smbserver.databinding.ActivityMainBinding
import com.example.smbserver.databinding.DialogAddShareBinding
import com.example.smbserver.databinding.DialogAddUserBinding
import com.example.smbserver.databinding.DialogSettingsBinding
import com.example.smbserver.manager.ConfigManager
import com.example.smbserver.manager.NetworkManager
import com.example.smbserver.model.PermissionLevel
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import com.example.smbserver.service.SmbForegroundService
import com.example.smbserver.smb.NtlmCrypto
import com.example.smbserver.ui.SharesAdapter
import com.example.smbserver.ui.UsersAdapter
import com.example.smbserver.util.PasswordHasher
import com.example.smbserver.util.StorageUtils
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var viewBinding: ActivityMainBinding
    private lateinit var configManager: ConfigManager
    private lateinit var networkManager: NetworkManager

    private var smbService: SmbForegroundService? = null
    private var isBound = false

    private lateinit var sharesAdapter: SharesAdapter
    private lateinit var usersAdapter: UsersAdapter

    /** 当前打开的共享对话框；选目录回来后把路径回填到这个输入框。 */
    private var directoryPickerBinding: DialogAddShareBinding? = null

    private val permissionLevels: List<PermissionLevel> get() = PermissionLevel.entries

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? SmbForegroundService.LocalBinder ?: return
            smbService = binder.getService()
            isBound = true
            renderStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            smbService = null
            isBound = false
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.values.any { !it }) {
            showSnackbar("需要存储权限才能共享文件")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) showSnackbar("未授予通知权限，前台服务状态将不可见")
    }

    private val manageStorageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            showSnackbar("未授予所有文件访问权限，部分目录将无法共享")
        }
    }

    /** 目录选择结果回填到当前打开的共享对话框，而不是直接新建共享。 */
    private val directoryPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        onDirectoryPicked(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        configManager = ConfigManager.getInstance(this)
        networkManager = NetworkManager(this)

        setupViews()
        setupObservers()
        requestRuntimePermissions()
    }

    // ------------------------------------------------------------------ 初始化

    private fun setupViews() {
        setSupportActionBar(viewBinding.toolbar)

        sharesAdapter = SharesAdapter(
            onEditClick = { share -> showShareDialog(share) },
            onDeleteClick = { share -> confirmDeleteShare(share) }
        )
        viewBinding.rvShares.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = sharesAdapter
        }

        usersAdapter = UsersAdapter(
            onEditClick = { user -> showUserDialog(user) },
            onDeleteClick = { user -> confirmDeleteUser(user) }
        )
        viewBinding.rvUsers.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = usersAdapter
        }

        viewBinding.btnStartService.setOnClickListener { toggleServer() }
        viewBinding.btnRefresh.setOnClickListener {
            smbService?.updateIpAddress()
            renderStatus()
        }
        viewBinding.btnOpenCamera.setOnClickListener {
            startActivity(Intent(this, com.example.smbserver.ui.CameraActivity::class.java))
        }
        viewBinding.fabAddShare.setOnClickListener { showShareDialog(null) }
        viewBinding.fabAddUser.setOnClickListener { showUserDialog(null) }
    }

    private fun setupObservers() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    SmbForegroundService.isRunning.collect { renderStatus() }
                }
                launch {
                    SmbForegroundService.connectedClients.collect { renderStatus() }
                }
                launch {
                    SmbForegroundService.serverIp.collect { renderStatus() }
                }
                launch {
                    SmbForegroundService.lastError.collect { error ->
                        if (error != null) showSnackbar(error)
                        renderStatus()
                    }
                }
                launch {
                    configManager.shares.collect { shares ->
                        sharesAdapter.submitList(shares)
                        viewBinding.tvSharesEmpty.visibility =
                            if (shares.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
                    }
                }
                launch {
                    configManager.users.collect { users ->
                        usersAdapter.submitList(users)
                        viewBinding.tvUsersEmpty.visibility =
                            if (users.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
                    }
                }
                launch {
                    networkManager.networkState.collect {
                        smbService?.updateIpAddress()
                        renderStatus()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        networkManager.startMonitoring()
        if (SmbForegroundService.isRunning.value) bindService()
    }

    override fun onStop() {
        super.onStop()
        networkManager.stopMonitoring()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }

    // ------------------------------------------------------------------ 菜单 / 设置

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.action_settings -> {
            showSettingsDialog()
            true
        }
        else -> super.onOptionsItemSelected(item)
    }

    private fun showSettingsDialog() {
        val current = configManager.serverConfig.value
        val binding = DialogSettingsBinding.inflate(layoutInflater)
        binding.etPort.setText(current.port.toString())
        binding.etServerName.setText(current.serverName)
        binding.etWorkgroup.setText(current.workgroup)
        binding.etMaxConnections.setText(current.maxConnections.toString())
        binding.etIdleTimeout.setText(current.idleTimeoutMinutes.toString())
        binding.swAllowAnonymous.isChecked = current.allowAnonymous
        binding.swAutoStart.isChecked = configManager.isAutoStartEnabled()
        binding.swHighPerf.isChecked = configManager.isHighPerfModeEnabled()

        binding.btnBatteryOpt.setOnClickListener {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
                showSnackbar("已忽略电池优化，无需重复设置")
            } else {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:$packageName"))
                    )
                }.onFailure { showSnackbar("无法打开电池优化设置") }
            }
        }

        AlertDialog.Builder(this)
            .setTitle("设置")
            .setView(binding.root)
            .setPositiveButton("保存") { _, _ ->
                val port = binding.etPort.text?.toString()?.toIntOrNull()
                val maxConnections = binding.etMaxConnections.text?.toString()?.toIntOrNull()
                val idleTimeout = binding.etIdleTimeout.text?.toString()?.toIntOrNull()
                if (port == null || port !in 1024..65535) {
                    showSnackbar("端口需在 1024-65535 之间")
                    return@setPositiveButton
                }
                if (maxConnections == null || maxConnections < 1) {
                    showSnackbar("最大连接数必须大于 0")
                    return@setPositiveButton
                }
                if (idleTimeout == null || idleTimeout !in 0..1440) {
                    showSnackbar("空闲断连阈值需在 0-1440 分钟之间（0=不断开）")
                    return@setPositiveButton
                }
                configManager.saveServerConfig(
                    current.copy(
                        port = port,
                        serverName = binding.etServerName.text?.toString()?.ifBlank { current.serverName }
                            ?: current.serverName,
                        workgroup = binding.etWorkgroup.text?.toString()?.ifBlank { current.workgroup }
                            ?: current.workgroup,
                        maxConnections = maxConnections,
                        idleTimeoutMinutes = idleTimeout,
                        allowAnonymous = binding.swAllowAnonymous.isChecked
                    )
                )
                configManager.setAutoStart(binding.swAutoStart.isChecked)
                configManager.setHighPerfMode(binding.swHighPerf.isChecked)
                renderStatus()
                showSnackbar("设置已保存，重启服务后生效")
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    // ------------------------------------------------------------------ 权限

    private fun requestRuntimePermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // 存储权限改为「需要时才请求」：一进 App 就跳系统设置页会打断用户。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            storagePermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }
    }

    /** 共享根目录是否真的可读；不可读时引导用户开启「所有文件访问」。 */
    private fun ensureStorageAccess(): Boolean {
        val unreadable = configManager.shares.value
            .filter { it.isEnabled }
            .firstOrNull { share ->
                val root = java.io.File(share.path.removePrefix("file://"))
                !root.exists() || !root.canRead()
            }
        if (unreadable == null) return true

        val needAllFiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !Environment.isExternalStorageManager()
        AlertDialog.Builder(this)
            .setTitle("无法读取共享目录")
            .setMessage(
                "共享「${unreadable.shareName}」（${unreadable.path}）当前不可读。" +
                    if (needAllFiles) "请在设置中为本应用开启「所有文件访问权限」。" else "请检查路径是否存在。"
            )
            .setPositiveButton(if (needAllFiles) "去设置" else "知道了") { _, _ ->
                if (!needAllFiles) return@setPositiveButton
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                runCatching { manageStorageLauncher.launch(intent) }
                    .onFailure { showSnackbar("无法打开设置页，请手动授予权限") }
            }
            .setNegativeButton("取消", null)
            .show()
        return false
    }

    // ------------------------------------------------------------------ 服务控制

    private fun toggleServer() {
        if (SmbForegroundService.isRunning.value) stopServer() else startServer()
    }

    private fun startServer() {
        if (configManager.shares.value.none { it.isEnabled }) {
            showSnackbar("请先添加并启用至少一个共享目录")
            return
        }
        if (!ensureStorageAccess()) return

        val intent = Intent(this, SmbForegroundService::class.java).apply {
            action = SmbForegroundService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
        bindService()
        showSnackbar("服务器启动中...")
    }

    private fun stopServer() {
        val service = smbService
        if (isBound && service != null) {
            service.shutdown()
            unbindService(serviceConnection)
            isBound = false
        } else {
            val intent = Intent(this, SmbForegroundService::class.java).apply {
                action = SmbForegroundService.ACTION_STOP
            }
            runCatching { startService(intent) }
        }
        showSnackbar("服务器已停止")
    }

    private fun bindService() {
        if (isBound) return
        bindService(Intent(this, SmbForegroundService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun renderStatus() {
        val running = SmbForegroundService.isRunning.value
        viewBinding.btnStartService.text = if (running) "停止服务器" else "启动服务器"

        viewBinding.tvServerStatus.text = if (!running) {
            SmbForegroundService.lastError.value?.let { "已停止\n原因：$it" } ?: "服务器已停止"
        } else {
            val port = configManager.serverConfig.value.port
            val ip = SmbForegroundService.serverIp.value
            val address = if (ip != null) "smb://$ip:$port" else "smb://<未获取到地址>:$port"
            "运行中\n$address\n客户端：${SmbForegroundService.connectedClients.value} 个\n共享：${configManager.shares.value.count { it.isEnabled }} 个"
        }
    }

    // ------------------------------------------------------------------ 共享

    private fun showShareDialog(original: ShareConfig?) {
        val binding = DialogAddShareBinding.inflate(layoutInflater)
        original?.let {
            binding.etShareName.setText(it.shareName)
            binding.etPath.setText(it.path)
            binding.cbReadOnly.isChecked = it.isReadOnly
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (original == null) "添加共享目录" else "编辑共享目录")
            .setView(binding.root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .setNeutralButton("选择目录", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                saveShare(binding, original, dialog)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                directoryPickerBinding = binding
                directoryPickerLauncher.launch(null)
            }
        }
        dialog.setOnDismissListener { directoryPickerBinding = null }
        dialog.show()
    }

    /**
     * 把系统目录选择器的结果回填到对话框。
     *
     * SAF 返回的是 content:// 子树 URI，而服务端走 java.io.File，
     * 因此必须把 documentId 反解成本地绝对路径；解不出时给出可操作的提示，
     * 而不是默默失败让用户对空输入框干瞪眼。
     */
    private fun onDirectoryPicked(uri: Uri) {
        val binding = directoryPickerBinding
        val resolved = StorageUtils.resolveTreeUri(this, uri)

        if (binding == null) {
            // 对话框已不在（如配置变更导致重进），退回直接新建的旧行为。
            if (resolved != null) addShareFromPath(resolved) else showSnackbar(
                "无法将所选目录转换为本地路径：${StorageUtils.describe(uri)}"
            )
            return
        }

        if (resolved == null) {
            binding.etPath.error = null
            AlertDialog.Builder(this)
                .setTitle("无法使用该目录")
                .setMessage(
                    "所选目录无法映射到本地路径，服务端暂时只能共享真实文件路径。\n\n" +
                        "所选位置：${StorageUtils.describe(uri)}\n\n" +
                        "请改选「内部存储」或其子目录（如 Download、DCIM），或手动填写以 / 开头的路径。"
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        binding.etPath.setText(resolved)
        binding.etPath.error = null
        if (binding.etShareName.text.isNullOrBlank()) {
            binding.etShareName.setText(suggestShareName(resolved))
        }

        // 持久化读权限，便于后续需要从 SAF 读取时使用（失败不影响已回填的路径）。
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }

        if (!java.io.File(resolved).canRead()) {
            showSnackbar("该目录目前不可读，可能需要「所有文件访问权限」")
        }
    }

    private fun suggestShareName(path: String): String =
        path.trimEnd('/').substringAfterLast('/').ifBlank { "Share" }

    private fun saveShare(binding: DialogAddShareBinding, original: ShareConfig?, dialog: AlertDialog) {
        val shareName = binding.etShareName.text?.toString()?.trim().orEmpty()
        val path = binding.etPath.text?.toString()?.trim().orEmpty()

        when {
            shareName.isBlank() -> return showSnackbar("请填写共享名")
            path.isBlank() -> return showSnackbar("请填写目录路径")
            !StorageUtils.isLocalPath(path) -> return showSnackbar("请填写本地绝对路径（以 / 开头）")
        }

        val share = ShareConfig(
            shareName = shareName,
            path = path.removePrefix("file://"),
            isReadOnly = binding.cbReadOnly.isChecked,
            isEnabled = original?.isEnabled ?: true
        )

        if (original == null) {
            if (!configManager.addShare(share)) return showSnackbar("共享名已存在")
        } else {
            configManager.updateShare(original.shareName, share)
        }

        applySharesToService()
        dialog.dismiss()
        showSnackbar("已保存共享：$shareName")
    }

    private fun confirmDeleteShare(share: ShareConfig) {
        AlertDialog.Builder(this)
            .setTitle("删除共享")
            .setMessage("确定要删除共享「${share.shareName}」吗？")
            .setPositiveButton("删除") { _, _ ->
                configManager.removeShare(share.shareName)
                applySharesToService()
                showSnackbar("已删除共享：${share.shareName}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 对话框已不在时的兼容路径：直接按路径新建共享。 */
    private fun addShareFromPath(path: String) {
        val name = suggestShareName(path)
        val share = ShareConfig(shareName = name, path = path)
        if (!configManager.addShare(share)) {
            showSnackbar("已存在同名共享：$name")
            return
        }
        applySharesToService()
        showSnackbar("已添加共享：$name")
    }

    private fun applySharesToService() {
        if (isBound) smbService?.applyShares(configManager.shares.value)
    }

    // ------------------------------------------------------------------ 用户

    private fun showUserDialog(original: UserConfig?) {
        val binding = DialogAddUserBinding.inflate(layoutInflater)
        binding.spinnerPermission.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            permissionLevels.map { UsersAdapter.permissionLabel(it) }
        )
        original?.let {
            binding.etUsername.setText(it.username)
            binding.etUsername.isEnabled = false
            binding.etPassword.hint = "留空则不修改"
            binding.spinnerPermission.setSelection(permissionLevels.indexOf(it.permissionLevel))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (original == null) "添加用户" else "编辑用户")
            .setView(binding.root)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                saveUser(binding, original, dialog)
            }
        }
        dialog.show()
    }

    private fun saveUser(binding: DialogAddUserBinding, original: UserConfig?, dialog: AlertDialog) {
        val username = binding.etUsername.text?.toString()?.trim().orEmpty()
        val password = binding.etPassword.text?.toString().orEmpty()
        val level = permissionLevels.getOrElse(binding.spinnerPermission.selectedItemPosition) {
            PermissionLevel.READ_WRITE
        }

        if (username.isBlank()) return showSnackbar("请填写用户名")

        val passwordHash = when {
            password.isNotEmpty() -> PasswordHasher.hash(password)
            original != null -> original.passwordHash
            else -> return showSnackbar("请填写口令")
        }

        // SMB2 会话认证用的是 NT Hash，改口令时必须一并重算，否则旧账号无法登录
        val ntHash = when {
            password.isNotEmpty() -> NtlmCrypto.ntHashHex(password)
            original != null -> original.ntHash
            else -> ""
        }

        configManager.upsertUser(UserConfig(username, passwordHash, level, ntHash))
        if (isBound) smbService?.applyUsers(configManager.users.value)
        dialog.dismiss()
        showSnackbar("已保存用户：$username")
    }

    private fun confirmDeleteUser(user: UserConfig) {
        AlertDialog.Builder(this)
            .setTitle("删除用户")
            .setMessage("确定要删除用户「${user.username}」吗？")
            .setPositiveButton("删除") { _, _ ->
                configManager.removeUser(user.username)
                if (isBound) smbService?.applyUsers(configManager.users.value)
                showSnackbar("已删除用户：${user.username}")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(viewBinding.root, message, Snackbar.LENGTH_SHORT).show()
    }
}
