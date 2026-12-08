package com.example.smbserver.util

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * 存储路径工具。
 *
 * SAF 的 content:// tree URI 不能直接给 java.io.File 使用，这里把常见的
 * 公共存储卷（primary / XXXX-XXXX）反解为真实路径；解不出时返回 null，
 * 由调用方提示用户手填路径。
 */
object StorageUtils {

    fun resolveTreeUri(context: Context, uri: Uri): String? {
        val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
            ?: return null
        val segments = documentId.split(':', limit = 2)
        if (segments.size != 2) return null

        val volumeId = segments[0]
        val relative = segments[1].trim('/', '\\')
        val volumeRoot = volumeRoot(volumeId) ?: return null
        val target = if (relative.isEmpty()) volumeRoot else File(volumeRoot, relative)

        return if (target.exists() && target.isDirectory) target.absolutePath else null
    }

    private fun volumeRoot(volumeId: String): File? = when {
        volumeId.equals("primary", ignoreCase = true) -> Environment.getExternalStorageDirectory()
        else -> File("/storage", volumeId).takeIf { it.exists() }
    }

    /** 是否是应用可直接使用的本地文件路径（非 content://）。 */
    fun isLocalPath(path: String): Boolean = path.startsWith("/") || path.startsWith("file://")
}
