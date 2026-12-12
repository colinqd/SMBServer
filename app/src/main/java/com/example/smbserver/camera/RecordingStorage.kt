package com.example.smbserver.camera

import com.example.smbserver.model.ShareConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object RecordingStorage {

    const val RECORDINGS_DIR = "Recordings"
    private const val PART_DIR = ".part"
    private const val MIN_FREE_BYTES = 512L * 1024 * 1024

    data class Target(
        val partFile: File,
        val videoPartFile: File,
        val audioPartFile: File,
        val finalFile: File
    )

    fun recordingsDir(share: ShareConfig, create: Boolean): File? {
        if (!share.isEnabled) return null
        val root = File(share.path.removePrefix("file://"))
        if (!root.isDirectory) return null
        val recordings = File(root, RECORDINGS_DIR)
        if (create && !ensureWritableDirectory(recordings)) return null
        return recordings
    }

    fun prepareTarget(share: ShareConfig): Result<Target> = runCatching {
        require(share.isEnabled) { "共享已停用" }
        require(!share.isReadOnly) { "目标共享为只读" }
        val root = File(share.path.removePrefix("file://"))
        require(root.isDirectory) { "共享目录不存在：${root.absolutePath}" }
        require(root.canWrite()) { "共享目录不可写，请检查所有文件访问权限" }
        require(root.usableSpace >= MIN_FREE_BYTES) {
            "剩余空间不足 512 MB，已停止创建新录像"
        }

        val recordings = File(root, RECORDINGS_DIR)
        require(ensureWritableDirectory(recordings)) { "无法创建录像目录" }
        val partDir = File(recordings, PART_DIR)
        require(ensureWritableDirectory(partDir)) { "无法创建临时录像目录" }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var baseName = stamp
        var suffix = 1
        while (File(recordings, "$baseName.mp4").exists()) {
            baseName = "${stamp}_${suffix++}"
        }
        val finalFile = File(recordings, "$baseName.mp4")
        val partFile = File(partDir, "$baseName.part.mp4")
        val videoPartFile = File(partDir, "$baseName.h264")
        val audioPartFile = File(partDir, "$baseName.aac")
        listOf(partFile, videoPartFile, audioPartFile).forEach { it.delete() }
        Target(partFile, videoPartFile, audioPartFile, finalFile)
    }

    fun listCompleted(shares: List<ShareConfig>): List<RecordingFile> {
        val result = ArrayList<RecordingFile>()
        for (share in shares) {
            val dir = recordingsDir(share, false) ?: continue
            val files = dir.listFiles { file ->
                file.isFile && file.extension.equals("mp4", ignoreCase = true) &&
                    !file.name.startsWith('.')
            } ?: continue
            files.forEach { file ->
                result += RecordingFile(
                    file = file,
                    shareName = share.shareName,
                    startedAtEpochMs = file.lastModified(),
                    sizeBytes = file.length()
                )
            }
        }
        return result.sortedByDescending { it.startedAtEpochMs }
    }

    /** 只接受 Recordings 根目录下的直接子文件，避免 URI 路径穿越。 */
    fun findCompleted(shares: List<ShareConfig>, fileName: String): File? {
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') ||
            fileName == "." || fileName == ".." || !fileName.endsWith(".mp4", true)
        ) {
            return null
        }
        for (share in shares) {
            val dir = recordingsDir(share, false) ?: continue
            val candidate = File(dir, fileName)
            val canonicalDir = dir.canonicalFile
            val canonicalFile = candidate.canonicalFile
            if (canonicalFile.parentFile == canonicalDir && canonicalFile.isFile) {
                return canonicalFile
            }
        }
        return null
    }

    /** 只删除所选共享 Recordings 根目录下的直接子文件，避免误删其他路径。 */
    fun deleteRecording(share: ShareConfig, file: File): Boolean {
        val dir = recordingsDir(share, false) ?: return false
        val candidate = runCatching { file.canonicalFile }.getOrNull() ?: return false
        val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return false
        if (candidate.parentFile != canonicalDir || !candidate.isFile) return false
        return candidate.delete()
    }

    /**
     * 纯函数：按保留策略算出应删除的录像，从最旧的开始。
     * 先删超龄文件，再在总容量超限时继续删最旧的，但至少保留最新一段。
     */
    fun planRetention(
        recordings: List<RecordingFile>,
        nowMs: Long,
        settings: RecordingSettings
    ): List<RecordingFile> {
        if (recordings.isEmpty()) return emptyList()
        val remaining = recordings.sortedBy { it.startedAtEpochMs }.toMutableList()
        val expired = ArrayList<RecordingFile>()
        if (settings.retentionDays > 0) {
            val deadline = nowMs - settings.retentionMillis
            remaining.filterTo(expired) { it.startedAtEpochMs in 1 until deadline }
            remaining.removeAll(expired)
        }
        if (settings.retentionMegabytes > 0 && remaining.size > 1) {
            var total = remaining.sumOf { it.sizeBytes }
            var index = 0
            while (total > settings.retentionBytes && index < remaining.size - 1) {
                val file = remaining[index]
                expired += file
                total -= file.sizeBytes
                index++
            }
        }
        return expired
    }

    /** 按保留策略清理所有共享下的旧录像，返回实际删除数量。在 IO 线程调用。 */
    fun applyRetention(
        shares: List<ShareConfig>,
        settings: RecordingSettings,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (settings.retentionDays <= 0 && settings.retentionMegabytes <= 0) return 0
        val targets = planRetention(listCompleted(shares), nowMs, settings)
        if (targets.isEmpty()) return 0
        var deleted = 0
        for (recording in targets) {
            val share = shares.firstOrNull { it.shareName == recording.shareName } ?: continue
            if (deleteRecording(share, recording.file)) deleted++
        }
        return deleted
    }

    private fun ensureWritableDirectory(dir: File): Boolean {
        if (!dir.exists() && !dir.mkdirs()) return false
        return dir.isDirectory && dir.canWrite()
    }
}
