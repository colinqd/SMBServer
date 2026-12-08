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
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.smbserver.databinding.ActivityMainBinding
import com.example.smbserver.databinding.DialogAddShareBinding
import com.example.smbserver.databinding.DialogAddUserBinding
import com.example.smbserver.databinding.ItemShareBinding
import com.example.smbserver.manager.ConfigManager
import com.example.smbserver.manager.NetworkManager
import com.example.smbserver.model.PermissionLevel
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import com.example.smbserver.service.SmbForegroundService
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

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as SmbForegroundService.LocalBinder
            smbService = binder.getService()
            isBound = true
            updateUiFromService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            smbService = null
            isBound = false
        }
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (!allGranted) {
            showSnackbar("需要存储权限才能共享文件")
        }
    }

    private val manageStorageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                showSnackbar("需要所有文件访问权限")
            }
        }
    }

    private val directoryPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let { addShareFromUri(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)

        configManager = ConfigManager(this)
        networkManager = NetworkManager(this)

        setupViews()
        setupObservers()
        checkPermissions()
    }

    private fun setupViews() {
        setSupportActionBar(viewBinding.toolbar)

        sharesAdapter = SharesAdapter(
            onEditClick = { share -> showEditShareDialog(share) },
            onDeleteClick = { share -> deleteShare(share) }
        )
        viewBinding.rvShares.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = sharesAdapter
        }

        usersAdapter = UsersAdapter(
            onEditClick = { user -> showEditUserDialog(user) },
            onDeleteClick = { user -> deleteUser(user) }
        )
        viewBinding.rvUsers.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = usersAdapter
        }

        viewBinding.btnStartService.setOnClickListener {
            toggleServer()
        }

        viewBinding.btnRefresh.setOnClickListener {
            updateUiFromService()
        }

        viewBinding.fabAddShare.setOnClickListener {
            showAddShareDialog()
        }

        viewBinding.fabAddUser.setOnClickListener {
            showAddUserDialog()
        }
    }

    private fun setupObservers() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    SmbForegroundService.isRunning.collect { isRunning ->
                        updateServerStatus(isRunning)
                    }
                }

                launch {
                    SmbForegroundService.serverIp.collect { ip ->
                        updateIpAddress(ip)
                    }
                }

                launch {
                    SmbForegroundService.connectedClients.collect { count ->
                        updateClientCount(count)
                    }
                }

                launch {
                    configManager.shares.collect { shares ->
                        sharesAdapter.submitList(shares)
                    }
                }

                launch {
                    configManager.users.collect { users ->
                        usersAdapter.submitList(users)
                    }
                }
            }
        }
    }

    private fun checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                manageStorageLauncher.launch(intent)
            }
        } else {
            val permissions = arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
            storagePermissionLauncher.launch(permissions)
        }
    }

    private fun toggleServer() {
        if (SmbForegroundService.isRunning.value) {
            stopServer()
        } else {
            startServer()
        }
    }

    private fun startServer() {
        val config = configManager.serverConfig.value
        val shares = configManager.shares.value
        val users = configManager.users.value

        if (shares.isEmpty()) {
            showSnackbar("请先添加共享目录")
            return
        }

        val intent = Intent(this, SmbForegroundService::class.java).apply {
            action = SmbForegroundService.ACTION_START
            putExtra(SmbForegroundService.EXTRA_PORT, config.port)
            putExtra(SmbForegroundService.EXTRA_SERVER_NAME, config.serverName)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        showSnackbar("服务器启动中...")
    }

    private fun stopServer() {
        val intent = Intent(this, SmbForegroundService::class.java).apply {
            action = SmbForegroundService.ACTION_STOP
        }
        startService(intent)
        
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        
        showSnackbar("服务器已停止")
    }

    private fun updateUiFromService() {
        smbService?.let { service ->
            val info = service.getServerInfo()
            updateServerStatus(info.isRunning)
        }
    }

    private fun updateServerStatus(isRunning: Boolean) {
        viewBinding.btnStartService.text = if (isRunning) "停止服务器" else "启动服务器"
        
        val statusText = if (isRunning) {
            val ip = SmbForegroundService.serverIp.value
            val port = configManager.serverConfig.value.port
            if (ip != null) {
                "运行中\nsmb://$ip:$port"
            } else {
                "运行中"
            }
        } else {
            "服务器已停止"
        }
        viewBinding.tvServerStatus.text = statusText
    }

    private fun updateIpAddress(ip: String?) {
        if (SmbForegroundService.isRunning.value) {
            val port = configManager.serverConfig.value.port
            viewBinding.tvServerStatus.text = if (ip != null) {
                "运行中\nsmb://$ip:$port"
            } else {
                "运行中"
            }
        }
    }

    private fun updateClientCount(count: Int) {
        if (SmbForegroundService.isRunning.value) {
            viewBinding.tvServerStatus.append("\n已连接: $count 个客户端")
        }
    }

    private fun showAddShareDialog() {
        val dialogBinding = DialogAddShareBinding.inflate(layoutInflater)
        
        AlertDialog.Builder(this)
            .setTitle("添加共享目录")
            .setView(dialogBinding.root)
            .setPositiveButton("添加") { _, _ ->
                val shareName = dialogBinding.etShareName.text.toString()
                val path = dialogBinding.etPath.text.toString()
                val isReadOnly = dialogBinding.cbReadOnly.isChecked
                
                if (shareName.isNotBlank() && path.isNotBlank()) {
                    val share = ShareConfig(shareName, path, isReadOnly)
                    configManager.addShare(share)
                    
                    if (isBound) {
                        smbService?.addShare(share)
                    }
                    
                    showSnackbar("已添加共享: $shareName")
                }
            }
            .setNegativeButton("取消", null)
            .setNeutralButton("选择目录") { _, _ ->
                directoryPickerLauncher.launch(null)
            }
            .create()
            .show()
    }

    private fun showEditShareDialog(share: ShareConfig) {
        val dialogBinding = DialogAddShareBinding.inflate(layoutInflater)
        dialogBinding.etShareName.setText(share.shareName)
        dialogBinding.etPath.setText(share.path)
        dialogBinding.cbReadOnly.isChecked = share.isReadOnly
        
        AlertDialog.Builder(this)
            .setTitle("编辑共享目录")
            .setView(dialogBinding.root)
            .setPositiveButton("保存") { _, _ ->
                val updatedShare = share.copy(
                    shareName = dialogBinding.etShareName.text.toString(),
                    path = dialogBinding.etPath.text.toString(),
                    isReadOnly = dialogBinding.cbReadOnly.isChecked
                )
                configManager.updateShare(share.shareName, updatedShare)
                showSnackbar("已更新共享: ${updatedShare.shareName}")
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun deleteShare(share: ShareConfig) {
        AlertDialog.Builder(this)
            .setTitle("删除共享")
            .setMessage("确定要删除共享 \"${share.shareName}\" 吗？")
            .setPositiveButton("删除") { _, _ ->
                configManager.removeShare(share.shareName)
                if (isBound) {
                    smbService?.removeShare(share.shareName)
                }
                showSnackbar("已删除共享: ${share.shareName}")
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun addShareFromUri(uri: Uri) {
        val docFile = android.documentfile.provider.DocumentFile.fromTreeUri(this, uri)
        val name = docFile?.name ?: "Share"
        
        val share = ShareConfig(
            shareName = name,
            path = uri.toString(),
            isReadOnly = false
        )
        
        configManager.addShare(share)
        showSnackbar("已添加共享: $name")
    }

    private fun showAddUserDialog() {
        val dialogBinding = DialogAddUserBinding.inflate(layoutInflater)
        
        val permissions = PermissionLevel.values()
        val permissionNames = permissions.map { 
            when (it) {
                PermissionLevel.READ_ONLY -> "只读"
                PermissionLevel.READ_WRITE -> "读写"
                PermissionLevel.FULL_CONTROL -> "完全控制"
            }
        }
        
        dialogBinding.spinnerPermission.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, permissionNames
        )
        
        AlertDialog.Builder(this)
            .setTitle("添加用户")
            .setView(dialogBinding.root)
            .setPositiveButton("添加") { _, _ ->
                val username = dialogBinding.etUsername.text.toString()
                val password = dialogBinding.etPassword.text.toString()
                val permissionIndex = dialogBinding.spinnerPermission.selectedItemPosition
                
                if (username.isNotBlank() && password.isNotBlank()) {
                    val user = UserConfig(username, password, permissions[permissionIndex])
                    configManager.addUser(user)
                    
                    if (isBound) {
                        smbService?.addUser(user)
                    }
                    
                    showSnackbar("已添加用户: $username")
                }
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun showEditUserDialog(user: UserConfig) {
        val dialogBinding = DialogAddUserBinding.inflate(layoutInflater)
        dialogBinding.etUsername.setText(user.username)
        dialogBinding.etPassword.setText(user.password)
        
        val permissions = PermissionLevel.values()
        val permissionNames = permissions.map { 
            when (it) {
                PermissionLevel.READ_ONLY -> "只读"
                PermissionLevel.READ_WRITE -> "读写"
                PermissionLevel.FULL_CONTROL -> "完全控制"
            }
        }
        
        dialogBinding.spinnerPermission.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, permissionNames
        )
        dialogBinding.spinnerPermission.setSelection(permissions.indexOf(user.permissionLevel))
        
        AlertDialog.Builder(this)
            .setTitle("编辑用户")
            .setView(dialogBinding.root)
            .setPositiveButton("保存") { _, _ ->
                val updatedUser = user.copy(
                    password = dialogBinding.etPassword.text.toString(),
                    permissionLevel = permissions[dialogBinding.spinnerPermission.selectedItemPosition]
                )
                configManager.addUser(updatedUser)
                showSnackbar("已更新用户: ${user.username}")
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun deleteUser(user: UserConfig) {
        AlertDialog.Builder(this)
            .setTitle("删除用户")
            .setMessage("确定要删除用户 \"${user.username}\" 吗？")
            .setPositiveButton("删除") { _, _ ->
                configManager.removeUser(user.username)
                if (isBound) {
                    smbService?.removeUser(user.username)
                }
                showSnackbar("已删除用户: ${user.username}")
            }
            .setNegativeButton("取消", null)
            .create()
            .show()
    }

    private fun showSnackbar(message: String) {
        Snackbar.make(viewBinding.root, message, Snackbar.LENGTH_SHORT).show()
    }

    override fun onStart() {
        super.onStart()
        networkManager.startMonitoring()
        
        if (SmbForegroundService.isRunning.value) {
            val intent = Intent(this, SmbForegroundService::class.java)
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        networkManager.stopMonitoring()
        
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }
}

class SharesAdapter(
    private val onEditClick: (ShareConfig) -> Unit,
    private val onDeleteClick: (ShareConfig) -> Unit
) : RecyclerView.Adapter<SharesAdapter.ViewHolder>() {

    private var items = listOf<ShareConfig>()

    class ViewHolder(val binding: ItemShareBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemShareBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        with(holder.binding) {
            tvShareName.text = item.shareName
            tvPath.text = item.path
            tvPermission.text = if (item.isReadOnly) "只读" else "读写"
            
            btnEdit.setOnClickListener { onEditClick(item) }
            btnDelete.setOnClickListener { onDeleteClick(item) }
        }
    }

    override fun getItemCount() = items.size

    fun submitList(list: List<ShareConfig>) {
        items = list
        notifyDataSetChanged()
    }
}

class UsersAdapter(
    private val onEditClick: (UserConfig) -> Unit,
    private val onDeleteClick: (UserConfig) -> Unit
) : RecyclerView.Adapter<UsersAdapter.ViewHolder>() {

    private var items = listOf<UserConfig>()

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvUsername: TextView = view.findViewById(android.R.id.text1)
        val tvPermission: TextView = view.findViewById(android.R.id.text2)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(android.R.layout.simple_list_item_2, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.tvUsername.text = item.username
        holder.tvPermission.text = when (item.permissionLevel) {
            PermissionLevel.READ_ONLY -> "只读"
            PermissionLevel.READ_WRITE -> "读写"
            PermissionLevel.FULL_CONTROL -> "完全控制"
        }
        
        holder.itemView.setOnClickListener { onEditClick(item) }
        holder.itemView.setOnLongClickListener { 
            onDeleteClick(item)
            true
        }
    }

    override fun getItemCount() = items.size

    fun submitList(list: List<UserConfig>) {
        items = list
        notifyDataSetChanged()
    }
}
