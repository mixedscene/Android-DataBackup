package com.xayah.databackup.move

import android.content.Context
import java.io.File

/** Temporary archives live in the app's own external directory, never in the user's backup library. */
internal class MoveStaging(context: Context) {
    // Internal storage avoids the slower FUSE layer of shared storage.
    val root: File = File(context.filesDir, "phonemove").also { it.mkdirs() }

    fun dir(index: Int, packageName: String): File = File(root, "$index-$packageName")

    fun free(): Long = root.usableSpace

    fun clear() {
        root.listFiles()?.forEach { it.deleteRecursively() }
    }
}
