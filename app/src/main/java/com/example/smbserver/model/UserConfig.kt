package com.example.smbserver.model

data class UserConfig(
    val username: String,
    /** 口令的 PBKDF2 派生值，格式见 [com.example.smbserver.util.PasswordHasher]；不存明文。 */
    val passwordHash: String,
    val permissionLevel: PermissionLevel = PermissionLevel.READ_WRITE,
    /** SMB2 会话认证用的 NT Hash（MD4(UTF-16LE(password)) 的十六进制，32 字符）。 */
    val ntHash: String = ""
) {
    val isAnonymous: Boolean get() = username.isBlank()

    /** 是否具备 SMB2 登录条件（旧数据没有 NT Hash，需要用户重设一次口令）。 */
    val canLogin: Boolean get() = ntHash.length == 32
}

enum class PermissionLevel {
    READ_ONLY,
    READ_WRITE,
    FULL_CONTROL
}
