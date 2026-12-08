package com.example.smbserver.util

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * 存储路径工具。
 *
 * SAF 返回的是 content:// 子树 URI，而 SMB 服务端走 java.io.File，
 * 所以必须把 SAH 的 documentId（形如 `primary:Download`、`9C33-6BBD:Movies`）
 * 反解为本地绝对路径。
 */
object StorageUtils {

    private const val DOC_AUTHORITY_SUFFIX = ".documents"

    /**
     * 把 OpenDocumentTree 返回的树 URI 转为本地绝对路径；无法映射时返回 null。
     */
    fun resolveTreeUri(context: Context, uri: Uri): String? {
        val documentId = treeDocumentId(uri) ?: return null
        val parsed = splitDocumentId(documentId) ?: return null
        val (volumeId, relative) = parsed
        val volumeRoot = volumeRoot(volumeId) ?: return null

        val target = if (relative.isEmpty()) {
            volumeRoot
        } else {
            File(volumeRoot, relative.replace('/', File.separatorChar))
        }

        // 有些目录（如 Android/data）存在但应用无法 stat，此时 exists() 为 false。
        // 只要父目录可达，就认为路径本身合法，把「可读性」留给启动前检查去报错。
        val usable = target.exists() || target.parentFile?.exists() == true
        return if (usable) target.absolutePath else null
    }

    /** 供错误提示使用：把用户选了什么说清楚。 */
    fun describe(uri: Uri): String {
        val documentId = treeDocumentId(uri)
        val authority = uri.authority ?: ""
        val readableAuthority = when {
            authority.contains("externalstorage") -> "「内部存储/存储设备」"
            authority.contains("downloads") -> "「下载」虚拟目录"
            authority.isEmpty() -> "未知来源"
            else -> authority.removeSuffix(DOC_AUTHORITY_SUFFIX)
        }
        return if (documentId != null) "$readableAuthority（$documentId）" else readableAuthority
    }

    /** 是否是应用可直接使用的本地文件路径（非 content://）。 */
    fun isLocalPath(path: String): Boolean = path.startsWith("/") || path.startsWith("file://")

    // ------------------------------------------------------------------ 内部

    private fun treeDocumentId(uri: Uri): String? {
        runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()?.let { if (it.isNotEmpty()) return it }
        // 部分 ROM 的 URI 形式不标准，退回自行解析：.../tree/<docId>/document/<docId>
        val segments = uri.pathSegments ?: return null
        val treeIndex = segments.indexOf("tree")
        return if (treeIndex >= 0 && treeIndex + 1 < segments.size) segments[treeIndex + 1] else null
    }

    /** `primary:Download` -> ("primary", "Download")；无冒号时当作卷根。 */
    private fun splitDocumentId(documentId: String): Pair<String, String>? {
        val index = documentId.indexOf(':')
        if (index < 0) return null

        val volumeId = documentId.substring(0, index)
        val relative = documentId.substring(index + 1).trim('/', '\\')
        return volumeId to relative
    }

    /**
     * 卷 ID 到真实挂载点的映射。
     *
     * - `primary` / `home` -> 主共享存储（/storage/emulated/0）
     * - `XXXX-XXXX`（SD 卡、U 盘）-> /storage/卷ID
     */
    private fun volumeRoot(volumeId: String): File? {
        val normalized = volumeId.trim()
        return when {
            normalized.equals("primary", ignoreCase = true) ||
                normalized.equals("home", ignoreCase = true) -> primaryStorage()

            normalized.equals("root", ignoreCase = true) -> File("/")

            else -> File("/storage", normalized).takeIf { it.exists() }
                ?: File("/mnt/media_rw", normalized).takeIf { it.exists() }
        }
    }

    /** 主共享存储的真实路径；兼容部分 ROM 上 getExternalStorageDirectory 被重定向的情况。 */
    private fun primaryStorage(): File {
        val candidates = listOf(
            Environment.getExternalStorageDirectory(),
            File("/storage/emulated/0"),
            File("/sdcard")
        )
        return candidates.firstOrNull { it.exists() } ?: candidates.first()
    }
}
