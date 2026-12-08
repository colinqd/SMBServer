package com.example.smbserver.manager

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.text.format.Formatter
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class NetworkManager(private val context: Context) {

    private val TAG = "NetworkManager"
    
    private val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
    
    private val _networkState = MutableStateFlow<NetworkState>(NetworkState.Disconnected)
    val networkState: StateFlow<NetworkState> = _networkState
    
    private val _ipAddress = MutableStateFlow<String?>(null)
    val ipAddress: StateFlow<String?> = _ipAddress
    
    private val _ssid = MutableStateFlow<String?>(null)
    val ssid: StateFlow<String?> = _ssid

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    data class NetworkInfo(
        val ipAddress: String?,
        val ssid: String?,
        val isWifi: Boolean,
        val isEthernet: Boolean
    )

    sealed class NetworkState {
        object Disconnected : NetworkState()
        data class Connected(val info: NetworkInfo) : NetworkState()
        object Connecting : NetworkState()
    }

    fun startMonitoring() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        
        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Log.i(TAG, "Network available: $network")
                updateNetworkInfo()
            }
            
            override fun onLost(network: Network) {
                Log.i(TAG, "Network lost: $network")
                _networkState.value = NetworkState.Disconnected
                _ipAddress.value = null
                _ssid.value = null
            }
            
            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                updateNetworkInfo()
            }
        }
        
        connectivityManager.registerNetworkCallback(request, networkCallback!!)
        updateNetworkInfo()
    }

    fun stopMonitoring() {
        networkCallback?.let {
            connectivityManager.unregisterNetworkCallback(it)
        }
        networkCallback = null
    }

    private fun updateNetworkInfo() {
        val activeNetwork = connectivityManager.activeNetwork
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
        
        if (activeNetwork == null || capabilities == null) {
            _networkState.value = NetworkState.Disconnected
            _ipAddress.value = null
            _ssid.value = null
            return
        }
        
        val isWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isEthernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        
        val ip = getLocalIpAddress()
        val currentSsid = if (isWifi) getCurrentSsid() else null
        
        _ipAddress.value = ip
        _ssid.value = currentSsid
        
        _networkState.value = NetworkState.Connected(
            NetworkInfo(
                ipAddress = ip,
                ssid = currentSsid,
                isWifi = isWifi,
                isEthernet = isEthernet
            )
        )
    }

    fun getLocalIpAddress(): String? {
        val wifiInfo = wifiManager.connectionInfo
        val ipAddress = wifiInfo.ipAddress
        
        return if (ipAddress != 0) {
            Formatter.formatIpAddress(ipAddress)
        } else {
            null
        }
    }

    private fun getCurrentSsid(): String? {
        return try {
            val wifiInfo = wifiManager.connectionInfo
            wifiInfo.ssid?.removeSurrounding("\"")
        } catch (e: Exception) {
            Log.e(TAG, "Error getting SSID", e)
            null
        }
    }

    fun isWifiConnected(): Boolean {
        val capabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        return capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false
    }

    fun isEthernetConnected(): Boolean {
        val capabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        return capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ?: false
    }

    fun hasInternetConnection(): Boolean {
        val capabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ?: false
    }

    fun getNetworkInfo(): NetworkInfo {
        val capabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        
        return NetworkInfo(
            ipAddress = _ipAddress.value,
            ssid = _ssid.value,
            isWifi = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ?: false,
            isEthernet = capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ?: false
        )
    }
}
