package com.example.smbserver.model

data class UserConfig(
    val username: String,
    /** 口令的 PBKDF2 派生值，格式见 [com.example.smbserver.util.PasswordHasher]；不存明文。 */
    val passwordHash: String,
    val permissionLevel: PermissionLevel = PermissionLevel.READ_WRITE
) {
    val isAnonymous: Boolean get() = username.isBlank()
}

enum class PermissionLevel {
    READ_ONLY,
    READ_WRITE,
    FULL_CONTROL
}
