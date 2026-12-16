package com.xayah.databackup.move

import android.content.Context
import java.io.File

/**
 * Temporary archives live in the app's own directories, never in the user's backup library.
 * Internal storage avoids the slower FUSE layer of shared storage, but some root setups cannot
 * write into app data, so an external directory is kept as a fallback.
 */
internal class MoveStaging(context: Context) {
    private val internalRoot = File(context.filesDir, "phonemove").also { it.mkdirs() }
    private val externalRoot = File(context.getExternalFilesDir(null) ?: File(context.filesDir, "phonemove-external"), "phonemove")
        .also { it.mkdirs() }

    fun root(external: Boolean = false): File = if (external) externalRoot else internalRoot

    fun dir(index: Int, packageName: String, external: Boolean = false): File =
        File(root(external), "$index-$packageName")

    fun free(external: Boolean = false): Long = root(external).usableSpace

    fun clear() {
        internalRoot.listFiles()?.forEach { it.deleteRecursively() }
        externalRoot.listFiles()?.forEach { it.deleteRecursively() }
    }
}
