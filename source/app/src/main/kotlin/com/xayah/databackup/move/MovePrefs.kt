package com.xayah.databackup.move

import android.content.Context
import com.xayah.core.datastore.readCleanRestoring
import com.xayah.core.datastore.readCompressionTest
import com.xayah.core.datastore.readFollowSymlinks
import com.xayah.core.datastore.readSelectionType
import com.xayah.core.datastore.saveCleanRestoring
import com.xayah.core.datastore.saveCompressionTest
import com.xayah.core.datastore.saveFollowSymlinks
import com.xayah.core.datastore.saveSelectionType
import com.xayah.core.model.SelectionType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * The backup and restore helpers read a few global switches. Migration pins them
 * to known values and puts the previous ones back, even after a process death.
 */
internal class MovePrefs @Inject constructor(@ApplicationContext private val context: Context) {
    private val store = context.getSharedPreferences("phonemove", Context.MODE_PRIVATE)

    private suspend fun readOriginals(): Boolean {
        if (!store.getBoolean("originals", false)) {
            store.edit()
                .putBoolean("originals", true)
                .putString("selection", context.readSelectionType().first().name)
                .putBoolean("test", context.readCompressionTest().first())
                .putBoolean("clean", context.readCleanRestoring().first())
                .putBoolean("symlinks", context.readFollowSymlinks().first())
                .apply()
        }
        return true
    }

    suspend fun pin() {
        if (store.getBoolean("active", false)) return
        readOriginals()
        store.edit().putBoolean("active", true).apply()
        context.saveSelectionType(SelectionType.DEFAULT)
        context.saveCompressionTest(false)
        context.saveCleanRestoring(true)
        context.saveFollowSymlinks(false)
    }

    suspend fun restore() {
        if (!store.getBoolean("active", false)) return
        var restored = true
        restored = runCatching {
            context.saveSelectionType(SelectionType.valueOf(store.getString("selection", "DEFAULT") ?: "DEFAULT"))
        }.isSuccess && restored
        restored = runCatching { context.saveCompressionTest(store.getBoolean("test", true)) }.isSuccess && restored
        restored = runCatching { context.saveCleanRestoring(store.getBoolean("clean", false)) }.isSuccess && restored
        restored = runCatching { context.saveFollowSymlinks(store.getBoolean("symlinks", false)) }.isSuccess && restored
        if (restored) {
            store.edit().clear().apply()
        } else {
            // Keep the saved originals so the next attempt can still put them back.
            store.edit().putBoolean("active", false).apply()
        }
    }
}
