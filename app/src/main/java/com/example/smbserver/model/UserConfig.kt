package com.example.smbserver.model

data class UserConfig(
    val username: String,
    val password: String,
    val permissionLevel: PermissionLevel = PermissionLevel.READ_WRITE
)

enum class PermissionLevel {
    READ_ONLY,
    READ_WRITE,
    FULL_CONTROL
}
