package com.xayah.databackup.move

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.xayah.core.data.repository.PackageRepository
import com.xayah.core.model.CompressionType
import com.xayah.core.model.DataState
import com.xayah.core.model.OpType
import com.xayah.core.model.database.*
import com.xayah.core.util.AppsRelativeDir
import com.xayah.core.util.ConfigsPackageRestoreName
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.localBackupSaveDir
import java.io.DataInputStream
import java.io.File
import java.util.UUID

internal data class Export(val snapshot: Snapshot, val label: String, val files: Map<String, Uri>)

internal class MoveStore(private val context: Context, private val repo: PackageRepository, tree: Uri) {
    val root = context.localBackupSaveDir()
    private val resolver = context.contentResolver
    private val folder = requireNotNull(DocumentFile.fromTreeUri(context, tree))
    private val gson = GsonUtil()

    init {
        val expected = File(root).canonicalFile
        val primary = Environment.getExternalStorageDirectory().canonicalFile
        require(tree.authority == "com.android.externalstorage.documents" &&
            expected.path.startsWith(primary.path + "/") &&
            DocumentsContract.getTreeDocumentId(tree) == "primary:${expected.relativeTo(primary).path}") {
            "请选择本机内部存储的备份目录：$root"
        }
    }

    suspend fun exports(): List<Export> {
        val apps = folder.findFile(AppsRelativeDir) ?: return emptyList()
        val packages = apps.listFiles().associateBy { it.name }
        return repo.queryPackages(OpType.RESTORE, "", root).filter {
            it.userId == 0 && it.preserveId == 0L && it.packageName != context.packageName &&
                it.packageInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0
        }.mapNotNull { entry ->
            val dir = packages[entry.packageName]?.findFile("user_0") ?: return@mapNotNull null
            val files = dir.listFiles().associateBy { it.name }
            if (ConfigsPackageRestoreName !in files) return@mapNotNull null
            val suffix = entry.indexInfo.compressionType.suffix
            val states = entry.dataStates
            val selected = mapOf("apk" to states.apkState, "user" to states.userState,
                "user_de" to states.userDeState, "data" to states.dataState,
                "obb" to states.obbState, "media" to states.mediaState)
            val parts = selected.filterValues { it == DataState.Selected }.keys.mapNotNull { type ->
                val name = "$type.$suffix"
                val size = files[name]?.length() ?: 0L
                if (size > 0L) Part(name, size) else null
            }
            if (parts.none { it.name.startsWith("apk.") }) return@mapNotNull null
            val app = Snapshot(entry.packageName, entry.packageInfo.versionCode, parts)
            Export(app, entry.packageInfo.label, parts.associate { it.name to files.getValue(it.name).uri })
        }.sortedBy { it.label }
    }

    fun open(file: Uri) = checkNotNull(resolver.openInputStream(file)) { "备份不可读" }

    fun checkSpace(apps: List<Snapshot>) {
        check(folder.canWrite()) { "目录不可写" }
        check(File(root).usableSpace.let { it == 0L || it > apps.sumOf { app -> app.bytes } }) { "空间不足" }
        for (app in apps) {
            require(app.pkg != context.packageName)
            val installed = try { context.packageManager.getPackageInfo(app.pkg, 0) }
                catch (_: PackageManager.NameNotFoundException) { null }
            if (installed != null) {
                val version = if (android.os.Build.VERSION.SDK_INT >= 28) installed.longVersionCode
                    else installed.versionCode.toLong()
                require(version <= app.version) { "${app.pkg} 本机版本更高，请取消选择该应用" }
                require((installed.applicationInfo?.flags ?: 0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0)
            }
        }
    }

    // Generate local metadata instead of importing remote paths, UIDs, permissions or device IDs.
    private fun metadata(app: Snapshot, timestamp: Long): PackageEntity {
        val compression = CompressionType.values().single { it.suffix == app.parts.first().name.substringAfter('.') }
        fun size(type: String) = app.parts.firstOrNull { it.name == "$type.${compression.suffix}" }?.size ?: 0L
        fun state(type: String) = if (size(type) > 0L) DataState.Selected else DataState.Disabled
        val stats = PackageDataStats(size("apk"), size("user"), size("user_de"), size("data"), size("obb"), size("media"))
        return PackageEntity(0L, PackageIndexInfo(OpType.RESTORE, app.pkg, 0, compression, timestamp, "", root),
            PackageInfo(app.pkg, "${app.version}", app.version, 0, 0L, 0L),
            PackageExtraInfo(-1, false, emptyList(), "", timestamp, false, false, true, true),
            PackageDataStates(state("apk"), state("user"), state("user_de"), state("data"),
                state("obb"), state("media"), DataState.Disabled, DataState.Disabled),
            PackageStorageStats(), stats.copy(), stats)
    }

    private fun DocumentFile.child(name: String) = findFile(name) ?: checkNotNull(createDirectory(name))
        .also { check(it.name == name) { "无法创建 $name" } }

    suspend fun receive(app: Snapshot, input: DataInputStream, tick: (Long) -> Unit) {
        val parent = folder.child(AppsRelativeDir).child(app.pkg)
        val now = System.currentTimeMillis()
        val finalName = "user_0@$now"
        check(parent.findFile(finalName) == null)
        val temp = checkNotNull(parent.createDirectory("pending-${UUID.randomUUID()}"))
        var committed = false
        try {
            for (part in app.parts) {
                val file = checkNotNull(temp.createFile("application/x-phonemove-archive", part.name))
                check(file.name == part.name)
                checkNotNull(resolver.openOutputStream(file.uri)).use { dst ->
                    MoveWire.receivePart(input, dst, part, tick)
                }
                check(file.length() == part.size) { "写入不完整，请检查剩余空间" }
            }
            val entry = metadata(app, now)
            val config = checkNotNull(temp.createFile("application/json", ConfigsPackageRestoreName))
            check(config.name == ConfigsPackageRestoreName)
            checkNotNull(resolver.openOutputStream(config.uri)).bufferedWriter().use { it.write(gson.toJson(entry)) }
            check(temp.renameTo(finalName)) { "保存备份失败" }
            committed = true
            check(temp.name == finalName)
            repo.upsert(entry)
        } finally {
            if (!committed) temp.delete()
        }
    }
}
