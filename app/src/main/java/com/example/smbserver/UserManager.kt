package com.example.smbserver

import com.hierynomus.mssmb2.SMB2ShareCapabilities
import com.hierynomus.smbj.share.DiskShare

class UserManager {
    private val users = mutableMapOf<String, User>()

    data class User(
        val username: String,
        val password: String,
        val permissions: Map<String, PermissionLevel>
    )

    enum class PermissionLevel {
        READ_ONLY, READ_WRITE, FULL_CONTROL
    }

    fun addUser(username: String, password: String, shares: Map<String, PermissionLevel>) {
        users[username] = User(username, password, shares)
    }

    fun authenticate(username: String, password: String): User? {
        return users[username]?.takeIf { it.password == password }
    }

    fun getUserPermissions(username: String): Map<String, PermissionLevel> {
        return users[username]?.permissions ?: emptyMap()
    }
}