package com.example.smbserver.smb

import android.content.Context
import android.os.Environment
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2FileId
import com.hierynomus.mssmb2.messages.SMB2CreateResponse
import com.hierynomus.smbj.share.FilePipeClassifier
import com.hierynomus.smbj.share.disk.DiskEntry
import com.hierynomus.smbj.share.disk.DiskShare
import com.hierynomus.smbj.share.disk.FileDirectoryEntryInformation
import com.hierynomus.smbj.share.disk.FileFullDirectoryInformation
import com.hierynomus.smbj.share.disk.FileIdBothDirectoryInformation
import com.hierynomus.smbj.share.disk.FileInformation
import com.hierynomus.smbj.share.disk.FileInformationClass
import java.io.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.*

class AndroidFileAdapter(
    private val context: Context,
    private val sharePath: String,
    private val isReadOnly: Boolean = false
) {

    private val openFiles = mutableMapOf<String, OpenFileInfo>()
    private val rootPath: File = File(sharePath)

    data class OpenFileInfo(
        val fileId: String,
        val file: RandomAccessFile,
        val path: String,
        val isReadOnly: Boolean,
        val openTime: Long = System.currentTimeMillis()
    )

    data class FileInfo(
        val name: String,
        val path: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        val canRead: Boolean,
        val canWrite: Boolean
    )

    init {
        if (!rootPath.exists()) {
            rootPath.mkdirs()
        }
    }

    fun resolvePath(relativePath: String): File {
        val normalizedPath = relativePath.trimStart('\\', '/')
        val resolved = File(rootPath, normalizedPath)
        
        if (!resolved.canonicalPath.startsWith(rootPath.canonicalPath)) {
            throw SecurityException("Path traversal detected")
        }
        return resolved
    }

    fun listDirectory(relativePath: String): List<FileInfo> {
        val dir = resolvePath(relativePath)
        if (!dir.exists() || !dir.isDirectory) {
            return emptyList()
        }

        return dir.listFiles()?.map { file ->
            FileInfo(
                name = file.name,
                path = getRelativePath(file),
                isDirectory = file.isDirectory,
                size = file.length(),
                lastModified = file.lastModified(),
                canRead = file.canRead(),
                canWrite = file.canWrite() && !isReadOnly
            )
        } ?: emptyList()
    }

    private fun getRelativePath(file: File): String {
        return file.canonicalPath.removePrefix(rootPath.canonicalPath).replace(File.separatorChar, '\\')
    }

    fun getFileInfo(relativePath: String): FileInfo? {
        val file = resolvePath(relativePath)
        if (!file.exists()) return null

        return FileInfo(
            name = file.name,
            path = getRelativePath(file),
            isDirectory = file.isDirectory,
            size = file.length(),
            lastModified = file.lastModified(),
            canRead = file.canRead(),
            canWrite = file.canWrite() && !isReadOnly
        )
    }

    fun createFile(relativePath: String, isDirectory: Boolean): Boolean {
        if (isReadOnly) return false

        val file = resolvePath(relativePath)
        return if (isDirectory) {
            file.mkdirs()
        } else {
            file.parentFile?.mkdirs() ?: false
            file.createNewFile()
        }
    }

    fun deleteFile(relativePath: String): Boolean {
        if (isReadOnly) return false

        val file = resolvePath(relativePath)
        return if (file.isDirectory) {
            file.deleteRecursively()
        } else {
            file.delete()
        }
    }

    fun renameFile(oldPath: String, newPath: String): Boolean {
        if (isReadOnly) return false

        val oldFile = resolvePath(oldPath)
        val newFile = resolvePath(newPath)
        
        if (!oldFile.exists()) return false
        return oldFile.renameTo(newFile)
    }

    fun openFile(relativePath: String, readOnly: Boolean): String? {
        val file = resolvePath(relativePath)
        if (!file.exists()) return null

        val mode = if (readOnly || isReadOnly) "r" else "rw"
        val fileId = UUID.randomUUID().toString()
        
        return try {
            val raf = RandomAccessFile(file, mode)
            openFiles[fileId] = OpenFileInfo(
                fileId = fileId,
                file = raf,
                path = relativePath,
                isReadOnly = readOnly || isReadOnly
            )
            fileId
        } catch (e: Exception) {
            null
        }
    }

    fun closeFile(fileId: String) {
        openFiles[fileId]?.file?.close()
        openFiles.remove(fileId)
    }

    fun readFile(fileId: String, offset: Long, length: Int): ByteArray? {
        val info = openFiles[fileId] ?: return null
        return try {
            val buffer = ByteArray(length)
            info.file.seek(offset)
            val bytesRead = info.file.read(buffer)
            if (bytesRead > 0) buffer.copyOf(bytesRead) else null
        } catch (e: Exception) {
            null
        }
    }

    fun writeFile(fileId: String, offset: Long, data: ByteArray): Int {
        val info = openFiles[fileId] ?: return -1
        if (info.isReadOnly) return -1

        return try {
            info.file.seek(offset)
            info.file.write(data)
            data.size
        } catch (e: Exception) {
            -1
        }
    }

    fun getFileSize(fileId: String): Long {
        return openFiles[fileId]?.file?.length() ?: 0
    }

    fun setFileSize(fileId: String, size: Long): Boolean {
        val info = openFiles[fileId] ?: return false
        if (info.isReadOnly) return false

        return try {
            info.file.setLength(size)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun flushFile(fileId: String): Boolean {
        val info = openFiles[fileId] ?: return false
        return try {
            info.file.channel.force(true)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun getOpenFileCount(): Int = openFiles.size

    fun closeAllFiles() {
        openFiles.values.forEach { it.file.close() }
        openFiles.clear()
    }

    fun getDiskFreeSpace(): Long {
        return if (rootPath.exists()) {
            rootPath.freeSpace
        } else 0
    }

    fun getDiskTotalSpace(): Long {
        return if (rootPath.exists()) {
            rootPath.totalSpace
        } else 0
    }
}
