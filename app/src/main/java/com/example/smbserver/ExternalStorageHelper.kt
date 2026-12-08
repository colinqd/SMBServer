package com.example.smbserver
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.File

class ExternalStorageHelper(private val context: Context) {

    fun getExternalStoragePaths(): List<String> {
        val paths = mutableListOf<String>()

        // 获取标准外部存储
        val externalStorage = Environment.getExternalStorageDirectory().absolutePath
        paths.add(externalStorage)

        // 获取可能的外置存储（SD卡、USB等）
        val externalDirs = context.getExternalFilesDirs(null)
        for (dir in externalDirs) {
            if (dir != null) {
                val path = dir.absolutePath
                if (path.contains("ext") || path.contains("usb") || !path.contains("emulated")) {
                    paths.add(path.substringBefore("/Android/data"))
                }
            }
        }

        return paths.distinct()
    }

    fun hasWritePermission(treeUri: Uri): Boolean {
        return try {
            val contentResolver = context.contentResolver
            contentResolver.persistedUriPermissions.any { it.uri == treeUri }
        } catch (e: Exception) {
            false
        }
    }

    fun getAccessibleExternalStorages(): List<StorageItem> {
        val storageItems = mutableListOf<StorageItem>()
        val contentResolver = context.contentResolver

        // 获取所有有访问权限的URI
        for (permission in contentResolver.persistedUriPermissions) {
            val documentFile = DocumentFile.fromTreeUri(context, permission.uri)
            if (documentFile != null && documentFile.canWrite()) {
                storageItems.add(StorageItem(documentFile.name ?: "Unknown", permission.uri))
            }
        }

        return storageItems
    }

    data class StorageItem(val name: String, val uri: Uri)
}