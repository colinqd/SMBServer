package com.example.smbserver.smb

import android.content.Context
import android.util.Log
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import kotlinx.coroutines.*
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class SmbServerManager(private val context: Context) {

    private val TAG = "SmbServerManager"
    
    private var serverConfig = ServerConfig()
    private var shareConfigs = mutableListOf<ShareConfig>()
    private var userConfigs = mutableMapOf<String, UserConfig>()
    
    private var authenticator: AndroidAuthenticator? = null
    private val shareProviders = ConcurrentHashMap<String, AndroidFileAdapter>()
    
    private var serverSocket: ServerSocket? = null
    private val isRunning = AtomicBoolean(false)
    private var serverJob: Job? = null
    
    private val clientHandlers = mutableListOf<ClientHandler>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    var onServerStateChanged: ((Boolean) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onClientConnected: ((String) -> Unit)? = null
    var onClientDisconnected: ((String) -> Unit)? = null

    data class ClientHandler(
        val clientId: String,
        val socket: Socket,
        val connectedAt: Long = System.currentTimeMillis()
    )

    fun configure(config: ServerConfig) {
        serverConfig = config
    }

    fun addShare(shareConfig: ShareConfig): Boolean {
        if (shareConfigs.any { it.shareName.equals(shareConfig.shareName, ignoreCase = true) }) {
            return false
        }
        shareConfigs.add(shareConfig)
        return true
    }

    fun removeShare(shareName: String): Boolean {
        val removed = shareConfigs.removeAll { it.shareName.equals(shareName, ignoreCase = true) }
        if (removed) {
            shareProviders[shareName]?.closeAllFiles()
            shareProviders.remove(shareName)
        }
        return removed
    }

    fun addUser(userConfig: UserConfig) {
        userConfigs[userConfig.username] = userConfig
        updateAuthenticator()
    }

    fun removeUser(username: String) {
        userConfigs.remove(username)
        updateAuthenticator()
    }

    private fun updateAuthenticator() {
        authenticator = AndroidAuthenticator(userConfigs, serverConfig.allowAnonymous)
    }

    fun start(): Boolean {
        if (isRunning.get()) {
            Log.w(TAG, "Server is already running")
            return true
        }

        if (!checkPortAvailable(serverConfig.port)) {
            onError?.invoke("端口 ${serverConfig.port} 已被占用")
            return false
        }

        if (shareConfigs.isEmpty()) {
            onError?.invoke("没有配置共享目录")
            return false
        }

        updateAuthenticator()
        initializeShares()

        return try {
            serverSocket = ServerSocket(serverConfig.port)
            isRunning.set(true)
            
            serverJob = scope.launch {
                acceptConnections()
            }
            
            Log.i(TAG, "SMB Server started on port ${serverConfig.port}")
            onServerStateChanged?.invoke(true)
            true
        } catch (e: IOException) {
            Log.e(TAG, "Failed to start server", e)
            onError?.invoke("启动服务失败: ${e.message}")
            false
        }
    }

    private fun checkPortAvailable(port: Int): Boolean {
        return try {
            ServerSocket(port).use { true }
        } catch (e: IOException) {
            false
        }
    }

    private fun initializeShares() {
        shareConfigs.filter { it.isEnabled }.forEach { config ->
            val adapter = AndroidFileAdapter(context, config.path, config.isReadOnly)
            shareProviders[config.shareName] = adapter
            Log.i(TAG, "Initialized share: ${config.shareName} -> ${config.path}")
        }
    }

    private suspend fun acceptConnections() {
        while (isRunning.get() && serverSocket != null) {
            try {
                val clientSocket = serverSocket!!.accept()
                handleClient(clientSocket)
            } catch (e: IOException) {
                if (isRunning.get()) {
                    Log.e(TAG, "Error accepting connection", e)
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val clientId = "${socket.inetAddress.hostAddress}:${socket.port}"
        
        if (clientHandlers.size >= serverConfig.maxConnections) {
            Log.w(TAG, "Max connections reached, rejecting client: $clientId")
            try {
                socket.close()
            } catch (e: IOException) {
                Log.e(TAG, "Error closing rejected connection", e)
            }
            return
        }

        val handler = ClientHandler(clientId, socket)
        clientHandlers.add(handler)
        onClientConnected?.invoke(clientId)
        
        Log.i(TAG, "Client connected: $clientId")

        scope.launch {
            try {
                processClientConnection(socket, clientId)
            } catch (e: Exception) {
                Log.e(TAG, "Error processing client $clientId", e)
            } finally {
                disconnectClient(clientId)
            }
        }
    }

    private suspend fun processClientConnection(socket: Socket, clientId: String) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        
        val buffer = ByteArray(65536)
        while (isRunning.get() && socket.isConnected && !socket.isClosed) {
            val bytesRead = input.read(buffer)
            if (bytesRead == -1) break
            
            val data = buffer.copyOf(bytesRead)
            val response = processSmbRequest(data, clientId)
            
            if (response != null) {
                output.write(response)
                output.flush()
            }
        }
    }

    private fun processSmbRequest(data: ByteArray, clientId: String): ByteArray? {
        return try {
            SmbProtocolHandler(
                data,
                authenticator!!,
                shareProviders,
                serverConfig
            ).process()
        } catch (e: Exception) {
            Log.e(TAG, "Error processing SMB request from $clientId", e)
            null
        }
    }

    private fun disconnectClient(clientId: String) {
        val handler = clientHandlers.find { it.clientId == clientId }
        handler?.let {
            try {
                it.socket.close()
            } catch (e: IOException) {
                Log.e(TAG, "Error closing client socket", e)
            }
            clientHandlers.remove(it)
            onClientDisconnected?.invoke(clientId)
            Log.i(TAG, "Client disconnected: $clientId")
        }
    }

    fun stop() {
        if (!isRunning.get()) return
        
        isRunning.set(false)
        
        clientHandlers.toList().forEach { handler ->
            try {
                handler.socket.close()
            } catch (e: IOException) {
                Log.e(TAG, "Error closing client socket", e)
            }
        }
        clientHandlers.clear()

        shareProviders.values.forEach { it.closeAllFiles() }

        try {
            serverSocket?.close()
        } catch (e: IOException) {
            Log.e(TAG, "Error closing server socket", e)
        }
        serverSocket = null

        serverJob?.cancel()
        serverJob = null

        Log.i(TAG, "SMB Server stopped")
        onServerStateChanged?.invoke(false)
    }

    fun isRunning(): Boolean = isRunning.get()

    fun getConnectedClients(): List<ClientHandler> = clientHandlers.toList()

    fun getConnectedClientCount(): Int = clientHandlers.size

    fun getShares(): List<ShareConfig> = shareConfigs.toList()

    fun getUsers(): List<UserConfig> = userConfigs.values.toList()

    fun getServerInfo(): ServerInfo {
        return ServerInfo(
            isRunning = isRunning.get(),
            port = serverConfig.port,
            serverName = serverConfig.serverName,
            workgroup = serverConfig.workgroup,
            connectedClients = clientHandlers.size,
            shareCount = shareConfigs.size
        )
    }

    data class ServerInfo(
        val isRunning: Boolean,
        val port: Int,
        val serverName: String,
        val workgroup: String,
        val connectedClients: Int,
        val shareCount: Int
    )
}
