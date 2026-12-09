package com.example.smbserver.smb

import android.util.Log
import com.example.smbserver.model.ServerConfig
import com.example.smbserver.model.ShareConfig
import com.example.smbserver.model.UserConfig
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SMB 服务引擎：负责套接字生命周期、连接准入与连接内循环。
 *
 * 设计要点：
 * - 一个 accept 线程 + 一个带并发上限的客户端线程池，不用 Dispatchers.IO 承载阻塞 IO。
 * - 配置以快照 + provider 方式注入，运行中修改共享/用户无需重建引擎。
 * - stop() 幂等，会关闭所有套接字与文件句柄，可反复启停。
 */
class SmbServerManager(
    @Suppress("unused") private val context: android.content.Context
) {

    private val tag = "SmbServerManager"

    @Volatile private var serverConfig = ServerConfig()
    @Volatile private var shareConfigs: List<ShareConfig> = emptyList()
    @Volatile private var userConfigs: Map<String, UserConfig> = emptyMap()

    private val shareProviders = ConcurrentHashMap<String, AndroidFileAdapter>()
    private val clientHandlers = ConcurrentHashMap<String, ClientHandler>()
    private val running = AtomicBoolean(false)

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var clientExecutor: ExecutorService? = null

    private val authenticator = AndroidAuthenticator(
        usersProvider = { userConfigs },
        sharesProvider = { shareConfigs.associateBy { it.shareName } },
        allowAnonymousProvider = { serverConfig.allowAnonymous }
    )

    var onServerStateChanged: ((Boolean) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onClientConnected: ((String) -> Unit)? = null
    var onClientDisconnected: ((String) -> Unit)? = null

    data class ClientHandler(
        val clientId: String,
        val socket: Socket,
        val connectedAt: Long = System.currentTimeMillis(),
        /** 最近一次收到客户端数据的时间，用于空闲连接回收。 */
        @Volatile var lastActivityAt: Long = System.currentTimeMillis()
    )

    data class ServerInfo(
        val isRunning: Boolean,
        val port: Int,
        val serverName: String,
        val workgroup: String,
        val connectedClients: Int,
        val shareCount: Int,
        val errorMessage: String? = null
    )

    // ------------------------------------------------------------------ 配置

    fun configure(server: ServerConfig, shares: List<ShareConfig>, users: List<UserConfig>) {
        serverConfig = server
        userConfigs = users.associateBy { it.username }
        shareConfigs = shares
        if (running.get()) syncShareProviders()
    }

    fun updateShares(shares: List<ShareConfig>) {
        shareConfigs = shares
        if (running.get()) syncShareProviders()
    }

    fun updateUsers(users: List<UserConfig>) {
        userConfigs = users.associateBy { it.username }
    }

    private fun syncShareProviders() {
        val enabled = shareConfigs.filter { it.isEnabled }
        val wanted = enabled.associateBy { it.shareName }

        shareProviders.keys.filterNot { wanted.containsKey(it) }.forEach { name ->
            shareProviders.remove(name)?.closeAllFiles()
            Log.i(tag, "共享已下线: $name")
        }

        enabled.forEach { share ->
            val existing = shareProviders[share.shareName]
            if (existing == null) {
                shareProviders[share.shareName] = AndroidFileAdapter(share.path, share.isReadOnly)
                Log.i(tag, "共享已上线: ${share.shareName} -> ${share.path}")
            }
        }
    }

    // ------------------------------------------------------------------ 启停

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) {
            Log.w(tag, "服务已在运行")
            return true
        }

        val enabledShares = shareConfigs.filter { it.isEnabled }
        if (enabledShares.isEmpty()) {
            running.set(false)
            onError?.invoke("没有启用中的共享目录")
            return false
        }

        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(serverConfig.port), BACKLOG)
            }
        } catch (e: IOException) {
            running.set(false)
            Log.e(tag, "绑定端口 ${serverConfig.port} 失败", e)
            onError?.invoke("无法监听端口 ${serverConfig.port}: ${e.message}")
            return false
        }

        serverSocket = socket
        syncShareProviders()
        clientExecutor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "smb-client").apply { isDaemon = true }
        }

        acceptThread = Thread({ acceptLoop(socket) }, "smb-accept").apply {
            isDaemon = true
            start()
        }

        Log.i(tag, "SMB 服务已启动，端口 ${serverConfig.port}，共享 ${shareProviders.size} 个")
        onServerStateChanged?.invoke(true)
        return true
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        acceptThread?.interrupt()
        acceptThread = null

        runCatching { serverSocket?.close() }
            .onFailure { Log.e(tag, "关闭监听套接字失败", it) }
        serverSocket = null

        clientHandlers.values.forEach { handler -> runCatching { handler.socket.close() } }
        clientHandlers.clear()

        clientExecutor?.let { executor ->
            executor.shutdownNow()
            runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
        }
        clientExecutor = null

        shareProviders.values.forEach { provider -> provider.closeAllFiles() }
        shareProviders.clear()
        authenticator.disconnectAll()

        Log.i(tag, "SMB 服务已停止")
        onServerStateChanged?.invoke(false)
    }

    fun isRunning(): Boolean = running.get()

    // ------------------------------------------------------------------ 连接

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val clientSocket = try {
                socket.accept()
            } catch (e: IOException) {
                if (running.get()) Log.e(tag, "accept 失败", e)
                break
            }
            registerClient(clientSocket)
        }
    }

    private fun registerClient(socket: Socket) {
        val clientId = "${socket.inetAddress.hostAddress}:${socket.port}"
        val limit = serverConfig.maxConnections.coerceAtLeast(1)

        if (clientHandlers.size >= limit) {
            Log.w(tag, "连接数已达上限 $limit，拒绝 $clientId")
            runCatching { socket.close() }
            return
        }

        clientHandlers[clientId] = ClientHandler(clientId, socket)
        onClientConnected?.invoke(clientId)
        Log.i(tag, "客户端接入: $clientId")

        val executor = clientExecutor
        if (executor == null) {
            runCatching { socket.close() }
            return
        }
        executor.execute { serveClient(clientId, socket) }
    }

    private fun serveClient(clientId: String, socket: Socket) {
        val handler = SmbProtocolHandler(
            authenticator = authenticator,
            shareProviders = { shareProviders },
            serverConfig = { serverConfig }
        )

        val client = clientHandlers[clientId]
        var closeReason = "连接结束"

        try {
            socket.soTimeout = SOCKET_READ_TIMEOUT_MS
            // 让内核负责探测失联对端，并降低小包延迟
            runCatching { socket.keepAlive = true }
            runCatching { socket.tcpNoDelay = true }
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val buffer = ByteArray(READ_BUFFER_SIZE)

            while (running.get() && !socket.isClosed) {
                val bytesRead = try {
                    input.read(buffer)
                } catch (e: java.net.SocketTimeoutException) {
                    // 空闲超时：回收长期无任何报文的连接，避免占满 maxConnections。
                    // 阈值可配置，0 表示不主动断开。
                    val now = System.currentTimeMillis()
                    val timeoutMinutes = serverConfig.idleTimeoutMinutes
                    val idleMs = now - (client?.lastActivityAt ?: now)
                    if (timeoutMinutes > 0 &&
                        idleMs >= TimeUnit.MINUTES.toMillis(timeoutMinutes.toLong())
                    ) {
                        closeReason = "空闲超时 ${idleMs / 1000}s"
                        break
                    }
                    continue
                }
                if (bytesRead < 0) {
                    closeReason = "客户端关闭"
                    break
                }
                if (bytesRead == 0) continue

                client?.lastActivityAt = System.currentTimeMillis()
                val response = handler.process(buffer.copyOf(bytesRead)) ?: continue
                output.write(response)
                output.flush()
            }
        } catch (e: Exception) {
            closeReason = "异常 ${e.javaClass.simpleName}"
            if (running.get()) Log.e(tag, "处理客户端 $clientId 失败", e)
        } finally {
            handler.close()
            disconnectClient(clientId, closeReason)
        }
    }

    private fun disconnectClient(clientId: String, reason: String) {
        val handler = clientHandlers.remove(clientId) ?: return
        runCatching { handler.socket.close() }
        onClientDisconnected?.invoke(clientId)
        Log.i(tag, "客户端断开: $clientId（$reason）")
    }

    /** 网络地址变化或主动维护时，断开所有存量连接，让客户端重新建连。 */
    fun disconnectAllClients(reason: String) {
        if (clientHandlers.isEmpty()) return
        Log.i(tag, "断开所有客户端: $reason（${clientHandlers.size} 个）")
        clientHandlers.values.forEach { runCatching { it.socket.close() } }
    }

    // ------------------------------------------------------------------ 查询

    fun getConnectedClients(): List<ClientHandler> = clientHandlers.values.toList()

    fun getConnectedClientCount(): Int = clientHandlers.size

    fun getShares(): List<ShareConfig> = shareConfigs

    fun getUsers(): List<UserConfig> = userConfigs.values.toList()

    fun getActiveSessionCount(): Int = authenticator.getActiveSessionCount()

    fun getServerInfo(): ServerInfo = ServerInfo(
        isRunning = running.get(),
        port = serverConfig.port,
        serverName = serverConfig.serverName,
        workgroup = serverConfig.workgroup,
        connectedClients = clientHandlers.size,
        shareCount = shareProviders.size
    )

    private companion object {
        const val BACKLOG = 50
        const val READ_BUFFER_SIZE = 64 * 1024
        const val SOCKET_READ_TIMEOUT_MS = 60_000
    }
}
