package com.xayah.core.network.client

import android.content.Context
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.libpickyou.parcelables.DirChildrenParcelable

interface CloudClient {
    fun connect()
    fun disconnect()
    fun mkdir(dst: String)
    fun mkdirRecursively(dst: String)
    fun renameTo(src: String, dst: String)
    fun upload(src: String, dst: String, onUploading: (read: Long, total: Long) -> Unit)
    fun download(src: String, dst: String, onDownloading: (written: Long, total: Long) -> Unit)
    fun deleteFile(src: String)
    fun removeDirectory(src: String)
    fun clearEmptyDirectoriesRecursively(src: String)
    fun deleteRecursively(src: String)
    fun listFiles(src: String): DirChildrenParcelable
    fun walkFileTree(src: String): List<PathParcelable>
    fun exists(src: String): Boolean
    fun size(src: String): Long
    suspend fun testConnection()
    suspend fun setRemote(context: Context, onSet: suspend (remote: String, extra: String) -> Unit)
}

/** Cloud backup was removed from this app; the interface stays so the restore engine compiles. */
fun CloudEntity.getCloud(): CloudClient = throw UnsupportedOperationException("云备份功能已移除")
