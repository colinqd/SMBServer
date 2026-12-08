package com.example.smbserver.manager

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.Inet4Address
import java.net.InetAddress

/**
 * 网络状态与本机地址。
 *
 * 地址获取改用 [ConnectivityManager.getLinkProperties]，不再依赖已废弃的
 * `WifiManager.connectionInfo.ipAddress`，因此 Wi-Fi / 以太网 / USB 网络都能拿到地址。
 */
class NetworkManager(private val context: Context) {

    private val tag = "NetworkManager"
    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _networkState = MutableStateFlow<NetworkState>(NetworkState.Disconnected)
    val networkState: StateFlow<NetworkState> = _networkState

    private val _ipAddress = MutableStateFlow<String?>(null)
    val ipAddress: StateFlow<String?> = _ipAddress

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    data class NetworkInfo(
        val ipAddress: String?,
        val isWifi: Boolean,
        val isEthernet: Boolean
    )

    sealed class NetworkState {
        data object Disconnected : NetworkState()
        data class Connected(val info: NetworkInfo) : NetworkState()
    }

    fun startMonitoring() {
        if (networkCallback != null) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
            override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = refresh()
        }
        networkCallback = callback
        runCatching { connectivityManager.registerNetworkCallback(request, callback) }
            .onFailure {
                Log.w(tag, "注册网络回调失败", it)
                networkCallback = null
            }
        refresh()
    }

    fun stopMonitoring() {
        networkCallback?.let { callback ->
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        }
        networkCallback = null
    }

    private fun refresh() {
        val network = connectivityManager.activeNetwork
        val caps = connectivityManager.getNetworkCapabilities(network)
        val ip = getLocalIpv4(context)

        _ipAddress.value = ip
        _networkState.value = if (network == null || caps == null) {
            NetworkState.Disconnected
        } else {
            NetworkState.Connected(
                NetworkInfo(
                    ipAddress = ip,
                    isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    isEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                )
            )
        }
    }

    fun getNetworkInfo(): NetworkInfo {
        val caps = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        return NetworkInfo(
            ipAddress = _ipAddress.value,
            isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false,
            isEthernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ?: false
        )
    }

    companion object {
        /** 取当前活动网络的第一个 IPv4 地址；拿不到返回 null。 */
        fun getLocalIpv4(context: Context): String? {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
            val network = cm.activeNetwork ?: return null
            val props: LinkProperties = cm.getLinkProperties(network) ?: return null

            return props.linkAddresses
                .asSequence()
                .map { it.address }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
                ?: fallbackIpv4()
        }

        /** 兼容部分厂商 ROM：枚举本机网卡地址。 */
        private fun fallbackIpv4(): String? = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces()
                ?.toList()
                ?.asSequence()
                ?.filter { it.isUp && !it.isLoopback }
                ?.flatMap { it.inetAddresses.asSequence() }
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
        }.getOrNull()

        @Suppress("unused")
        private fun isUsable(address: InetAddress): Boolean =
            !address.isLoopbackAddress && !address.isLinkLocalAddress
    }
}
