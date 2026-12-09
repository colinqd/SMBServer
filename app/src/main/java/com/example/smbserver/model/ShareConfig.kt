package com.example.smbserver.model

data class ShareConfig(
    val shareName: String,
    val path: String,
    val isReadOnly: Boolean = false,
    val isEnabled: Boolean = true,
    val description: String = ""
)

data class ServerConfig(
    val port: Int = 4450,
    val serverName: String = "ANDROID-SMB",
    val workgroup: String = "WORKGROUP",
    val maxConnections: Int = 10,
    /** 空闲连接断开阈值（分钟），0 表示不主动断开。 */
    val idleTimeoutMinutes: Int = 30,
    val allowAnonymous: Boolean = false
)
