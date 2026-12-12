package com.example.smbserver.camera

import java.util.UUID

/** 一路摄像头配置；密码以密文形式保存在 [passwordCipher]。 */
data class CameraConfig(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val rtspUrl: String = "",
    val username: String = "",
    val targetShareName: String = "",
    val passwordCipher: String = ""
) {
    val displayName: String
        get() = name.ifBlank { rtspUrl.ifBlank { "摄像头" } }
}

data class RecordingFile(
    val file: java.io.File,
    val shareName: String,
    val startedAtEpochMs: Long,
    val sizeBytes: Long
)
