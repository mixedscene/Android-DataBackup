package com.xayah.databackup.move

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import com.xayah.core.data.repository.AppsRepo
import com.xayah.core.data.repository.PackageRepository
import com.xayah.core.database.dao.TaskDao
import com.xayah.core.model.CompressionType
import com.xayah.core.model.DataState
import com.xayah.core.model.DataType
import com.xayah.core.model.OpType
import com.xayah.core.model.TaskType
import com.xayah.core.model.database.PackageDataStates
import com.xayah.core.model.database.PackageEntity
import com.xayah.core.model.database.TaskDetailPackageEntity
import com.xayah.core.model.database.TaskEntity
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.service.util.PackagesBackupUtil
import com.xayah.core.service.util.PackagesRestoreUtil
import com.xayah.core.util.DateUtil
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.command.BaseUtil
import com.xayah.core.util.command.Pm
import com.xayah.core.util.command.SELinux
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/** Packs one app on the old phone and installs it back on the new phone. */
internal class MoveEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val root: RemoteRootService,
    private val appsRepo: AppsRepo,
    private val pkgRepo: PackageRepository,
    private val taskDao: TaskDao,
    private val backup: PackagesBackupUtil,
    private val restore: PackagesRestoreUtil,
    private val gson: GsonUtil,
) {
    companion object {
        private val DATA_TYPES = listOf(
            DataType.PACKAGE_USER, DataType.PACKAGE_USER_DE, DataType.PACKAGE_DATA,
            DataType.PACKAGE_OBB, DataType.PACKAGE_MEDIA,
        )
        private const val MARGIN = 64L * 1024 * 1024
    }

    suspend fun installedApps(): List<PackageEntity> {
        appsRepo.fullInitialize { _, _, _ -> }
        val list = pkgRepo.queryPackages(OpType.BACKUP, blocked = false)
            .filter { it.userId == 0 && !it.isSystemApp && it.packageName != context.packageName }
            .sortedBy { it.packageInfo.label.lowercase() }
        fillSizes(list)
        MoveLog.i("旧机应用列表：${list.size} 个，有大小 ${list.count { it.storageStatsBytes > 0 }} 个")
        return list
    }

    /**
     * New entries come out of the initial scan without storage stats (the original app filled them in a
     * background worker that this build no longer ships), so query them here.
     */
    private suspend fun fillSizes(list: List<PackageEntity>) {
        val user = runCatching { root.getUserHandle(0) }.getOrNull()
        if (user == null) {
            MoveLog.e("无法获取用户句柄，应用大小将显示为 0")
            return
        }
        var failed = 0
        for (entity in list) {
            if (entity.storageStatsBytes > 0) continue
            val ok = runCatching {
                val info = root.getPackageInfoAsUser(entity.packageName, 0, 0) ?: return@runCatching false
                val stats = root.queryStatsForPackage(info, user) ?: return@runCatching false
                entity.storageStats.appBytes = stats.appBytes
                entity.storageStats.cacheBytes = stats.cacheBytes
                entity.storageStats.dataBytes = stats.dataBytes
                entity.storageStats.externalCacheBytes = stats.externalCacheBytes
                true
            }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
            if (!ok) failed++
        }
        if (failed > 0) MoveLog.e("有 $failed 个应用无法读取大小")
    }

    suspend fun icons(list: List<PackageEntity>): Map<String, Bitmap> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val result = LinkedHashMap<String, Bitmap>(list.size)
        var fromApk = 0
        for (entity in list) {
            val direct = runCatching { pm.getApplicationIcon(entity.packageName) }.getOrNull()
            // Fallback when package visibility hides the app: read the icon straight from its APK.
            val icon = direct ?: runCatching {
                val apk = root.getPackageSourceDir(entity.packageName, 0).firstOrNull() ?: return@runCatching null
                val info = pm.getPackageArchiveInfo(apk, 0)?.applicationInfo ?: return@runCatching null
                info.sourceDir = apk
                info.publicSourceDir = apk
                info.loadIcon(pm)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()?.also { fromApk++ }
            if (icon != null) runCatching { result[entity.packageName] = icon.toBitmap(120, 120) }
        }
        MoveLog.i("应用图标：成功 ${result.size} / ${list.size}，其中从 APK 读取 $fromApk 个")
        result
    }

    fun needOnOldPhone(entity: PackageEntity): Long = (entity.storageStatsBytes * 1.3).toLong() + MARGIN

    fun needOnNewPhone(app: MoveApp): Long = app.apk.size * 2 + (app.dataBytes * 1.2).toLong() + MARGIN

    private fun states(keepData: Boolean, present: Set<String> = DATA_TYPES.map { it.type }.toSet()): PackageDataStates {
        fun state(type: String) = if (keepData && type in present) DataState.Selected else DataState.NotSelected
        val extra = if (keepData) DataState.Selected else DataState.NotSelected
        return PackageDataStates(
            apkState = DataState.Selected,
            userState = state(DataType.PACKAGE_USER.type),
            userDeState = state(DataType.PACKAGE_USER_DE.type),
            dataState = state(DataType.PACKAGE_DATA.type),
            obbState = state(DataType.PACKAGE_OBB.type),
            mediaState = state(DataType.PACKAGE_MEDIA.type),
            permissionState = extra,
            ssaidState = extra,
        )
    }

    private suspend fun newDetail(opType: OpType, dir: File, entity: PackageEntity): TaskDetailPackageEntity {
        val now = DateUtil.getTimestamp()
        val task = TaskEntity(0, opType, TaskType.PACKAGE, now, now, backupDir = dir.parentFile?.path ?: dir.path, isProcessing = true)
        val taskId = taskDao.upsert(task)
        return TaskDetailPackageEntity(taskId = taskId, packageEntity = entity).also { it.id = taskDao.upsert(it) }
    }

    private fun compressionOf(partName: String): CompressionType =
        CompressionType.values().first { it.suffix == partName.substringAfter('.') }

    private fun parts(dir: File): List<MovePart> = dir.listFiles().orEmpty()
        .mapNotNull { runCatching { MovePart(it.name, it.length()) }.getOrNull() }
        .sortedBy { it.name }

    private suspend fun handOver(dir: File) {
        val uid = context.applicationInfo.uid.toUInt()
        SELinux.chown(uid = uid, gid = uid, path = dir.path)
        BaseUtil.execute("chmod", "-R", "u+rwX,go+rX", dir.path)
        dir.parentFile?.path?.let { parent ->
            val label = SELinux.getContext(path = parent).outString.trim()
            if (label.isNotEmpty()) SELinux.chcon(context = label, path = dir.path)
        }
    }

    private var zstdChecked = false
    private var zstdAvailable = false

    private suspend fun hasZstd(): Boolean {
        if (!zstdChecked) {
            zstdAvailable = runCatching { BaseUtil.execute("zstd", "--version", log = false).code == 0 }.getOrDefault(false)
            zstdChecked = true
        }
        return zstdAvailable
    }

    /** True when the root shell can create files in [dir]; some root setups cannot write into app data. */
    suspend fun rootWritable(dir: File): Boolean = runCatching {
        dir.mkdirs()
        val probe = File(dir, ".probe")
        val result = BaseUtil.execute("touch", probe.path, log = false)
        val ok = result.code == 0 && root.exists(probe.path)
        runCatching { BaseUtil.execute("rm", "-f", probe.path, log = false) }
        ok
    }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)

    suspend fun pack(source: PackageEntity, index: Int, keepData: Boolean, dir: File): MoveApp {
        val entity = source.copy(id = 0)
        root.forceStopPackageAsUser(entity.packageName, 0)
        dir.deleteRecursively()
        check(dir.mkdirs()) { "无法创建暂存目录" }
        val detail = newDetail(OpType.BACKUP, dir, entity)
        entity.dataStates = states(keepData)
        entity.indexInfo.compressionType = CompressionType.TAR
        val apk = backup.backupApk(entity, null, detail, dir.path)
        check(apk.code == 0) { "安装包打包失败：${apk.outString.replace('\n', ' ').trim().takeLast(200)}" }
        var data = keepData
        if (keepData) {
            // Without the bundled zstd the data archives would fail, so fall back to plain tar.
            entity.indexInfo.compressionType = if (hasZstd()) CompressionType.LZ4 else CompressionType.TAR
            for (type in DATA_TYPES) {
                if (backup.backupData(entity, detail, null, type, dir.path).code == -1) {
                    data = false
                    break
                }
            }
            if (data) {
                backup.backupPermissions(entity)
                backup.backupSsaid(entity)
            }
        }
        if (!data) dir.listFiles()?.filter { !it.name.startsWith("apk.") }?.forEach { it.delete() }
        val parts = parts(dir)
        check(parts.any { it.type == "apk" }) { "安装包打包失败" }
        handOver(dir)
        return MoveApp(index, entity.packageName, entity.packageInfo.versionCode, data, parts, packMeta(gson.toJson(entity)))
    }

    suspend fun install(app: MoveApp, dir: File): String {
        val entity = gson.fromJson<PackageEntity?>(unpackMeta(app.meta), PackageEntity::class.java)
            ?: throw IllegalStateException("元数据为空")
        check(entity.packageName == app.pkg) { "元数据与包名不一致" }
        entity.id = 0
        entity.indexInfo.opType = OpType.RESTORE
        entity.indexInfo.cloud = ""
        entity.indexInfo.userId = 0
        entity.indexInfo.preserveId = 0
        entity.indexInfo.backupDir = dir.parentFile?.path ?: dir.path
        entity.extraInfo.activated = false
        entity.dataStates = states(app.keepData, app.parts.map { it.type }.toSet())
        val detail = newDetail(OpType.RESTORE, dir, entity)

        entity.indexInfo.compressionType = compressionOf(app.apk.name)
        var installed = restore.restoreApk(0, entity, detail, dir.path)
        var removed = false
        val conflict = installed.code != 0 && root.queryInstalled(app.pkg, 0) &&
            (installed.outString.contains("UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                installed.outString.contains("INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES", ignoreCase = true))
        if (conflict) {
            // A package already present with another signature cannot be replaced in place.
            runCatching { Pm.uninstall(0, app.pkg) }.onFailure { if (it is CancellationException) throw it }
            removed = runCatching { !root.queryInstalled(app.pkg, 0) }.onFailure {
                if (it is CancellationException) throw it
            }.getOrDefault(false)
            if (removed) installed = restore.restoreApk(0, entity, detail, dir.path)
        }
        check(installed.code == 0) {
            val why = installed.outString.replace('\n', ' ').trim().takeLast(240)
            when {
                conflict && !removed -> "安装失败，且无法卸载新机上原有的同名应用${if (why.isEmpty()) "" else "：$why"}"
                why.isEmpty() -> "安装失败"
                else -> "安装失败：$why"
            }
        }
        // Overwrite install keeps the old data directory; drop it before writing migrated data.
        val cleared = runCatching { Pm.clear(0, app.pkg).code == 0 }.onFailure {
            if (it is CancellationException) throw it
        }.getOrDefault(false)
        if (!app.keepData) return if (cleared) "已安装并清空原有数据" else "已安装（原有数据未清空）"
        check(cleared) { "无法清空新机上的旧数据" }

        app.dataParts.forEach { part ->
            entity.indexInfo.compressionType = compressionOf(part.name)
            val type = DATA_TYPES.first { it.type == part.type }
            check(restore.restoreData(0, entity, detail, type, dir.path).code == 0) { "数据回填失败：${part.type}" }
        }
        runCatching { restore.restorePermissions(0, entity) }.onFailure { if (it is CancellationException) throw it }
        runCatching { restore.restoreSsaid(0, entity) }.onFailure { if (it is CancellationException) throw it }
        return "已安装并回填数据"
    }
}
