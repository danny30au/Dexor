package com.wrick.dexor.repository

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.wrick.dexor.db.AppDao
import com.wrick.dexor.db.AppEntity
import com.wrick.dexor.model.AppInfo
import com.wrick.dexor.model.CompileModeId
import com.wrick.dexor.model.DexReason
import com.wrick.dexor.model.DexStatus
import com.wrick.dexor.model.InstallSource
import com.wrick.dexor.model.PackageName
import com.wrick.dexor.shizuku.DexManager
import com.wrick.dexor.shizuku.ShizukuHelper
import com.wrick.dexor.ui.util.AppIconManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AppRepository(
    context: Context,
    private val appDao: AppDao
) {
    private val appContext = context.applicationContext
    private val dbScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dbMutex = Mutex()

    data class CompileOutcome(
        val status: DexStatus,
        val reason: DexReason,
        val timestamp: Long
    )

    @Suppress("DEPRECATION")
    private fun resolveInstallerPackage(pm: PackageManager, packageName: String): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                pm.getInstallSourceInfo(packageName).installingPackageName
            } else {
                pm.getInstallerPackageName(packageName)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * High-speed parallel loading:
     * - PM getInstalledPackages() and Shizuku bulk dexopt run concurrently via async/await.
     * - In-memory processing splits package mapping across IO threads.
     * - Preheats AppIconManager cache asynchronously off the main thread.
     * - Serialized background DB persistence and stale package pruning.
     */
    @Suppress("DEPRECATION")
    suspend fun getInstalledApps(): List<AppInfo> = withContext(Dispatchers.IO) {
        val pm = appContext.packageManager

        val packagesDeferred = async { pm.getInstalledPackages(0) }
        val savedEntitiesDeferred = async { appDao.getAllApps().associateBy { it.packageName } }
        val dexoptMapDeferred = async {
            if (ShizukuHelper.isShizukuAvailable() && ShizukuHelper.hasPermission()) {
                DexManager.getAllDexoptStates()
            } else {
                emptyMap()
            }
        }

        val packages = packagesDeferred.await()
        val savedEntities = savedEntitiesDeferred.await()
        val dexoptMap = dexoptMapDeferred.await()
        val shizukuReady = dexoptMap.isNotEmpty()
        val now = System.currentTimeMillis()

        val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val chunkSize = (packages.size / workerCount).coerceAtLeast(25)

        val processedChunks = packages.chunked(chunkSize).map { chunk ->
            async {
                val subList = ArrayList<AppInfo>(chunk.size)
                val subEntities = ArrayList<AppEntity>(chunk.size)

                for (pkg in chunk) {
                    val ai = pkg.applicationInfo ?: continue
                    val pkgName = pkg.packageName
                    val typedPkgName = PackageName(pkgName)
                    val lastUpdate = pkg.lastUpdateTime
                    val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    val saved = savedEntities[pkgName]
                    val isUnchanged = saved != null && saved.lastUpdateTime == lastUpdate

                    // Use cached label from SQLite if package has not been updated
                    val name = saved?.appName?.takeIf { isUnchanged && it.isNotEmpty() }
                        ?: pm.getApplicationLabel(ai).toString()

                    val source = if (isSystem) {
                        InstallSource.SYSTEM
                    } else {
                        val cachedSource = if (isUnchanged) {
                            saved?.installSource?.let {
                                try { InstallSource.valueOf(it) } catch (_: Exception) { null }
                            }
                        } else {
                            null
                        }
                        if (cachedSource != null) {
                            cachedSource
                        } else {
                            val installer = resolveInstallerPackage(pm, pkgName)
                            if (installer == "com.android.vending") InstallSource.GOOGLE_PLAY else InstallSource.USER
                        }
                    }

                    val dexState = dexoptMap[typedPkgName]
                    val status = dexState?.status ?: when {
                        shizukuReady -> DexStatus.Unknown
                        saved?.lastKnownDexStatus != null -> DexStatus(saved.lastKnownDexStatus)
                        else -> DexStatus.NotAvailable
                    }
                    val reason = dexState?.reason ?: when {
                        shizukuReady -> DexReason.Unknown
                        saved?.lastKnownDexReason != null -> DexReason(saved.lastKnownDexReason)
                        else -> DexReason.NotAvailable
                    }

                    var statusChangeTimestamp = saved?.statusChangeTimestamp

                    if (saved != null) {
                        if (saved.lastUpdateTime != lastUpdate) {
                            AppIconManager.invalidatePackage(appContext, pkgName)
                        }
                        if (saved.lastKnownDexStatus != null && saved.lastKnownDexStatus != status.value && status != DexStatus.NotAvailable) {
                            statusChangeTimestamp = now
                        }
                    }

                    val vCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        pkg.longVersionCode
                    } else {
                        pkg.versionCode.toLong()
                    }

                    subList.add(
                        AppInfo(
                            name = name,
                            packageName = typedPkgName,
                            source = source,
                            dexStatus = status,
                            dexReason = reason,
                            lastUpdateTime = lastUpdate,
                            lastStatusChangeTime = statusChangeTimestamp,
                            lastCompilationTime = saved?.lastCompilationTimestamp,
                            versionName = pkg.versionName ?: "N/A",
                            versionCode = vCode,
                            targetSdk = ai.targetSdkVersion,
                            minSdk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) ai.minSdkVersion else null,
                            codePath = ai.sourceDir,
                            dataDir = ai.dataDir
                        )
                    )

                    subEntities.add(
                        AppEntity(
                            packageName = pkgName,
                            lastKnownDexStatus = if (status != DexStatus.NotAvailable) status.value else saved?.lastKnownDexStatus,
                            lastKnownDexReason = if (reason != DexReason.NotAvailable) reason.value else saved?.lastKnownDexReason,
                            lastUpdateTime = lastUpdate,
                            lastCompilationTimestamp = saved?.lastCompilationTimestamp,
                            statusChangeTimestamp = statusChangeTimestamp ?: saved?.statusChangeTimestamp,
                            installSource = source.name,
                            appName = name
                        )
                    )
                }
                Pair(subList, subEntities)
            }
        }.awaitAll()

        val results = ArrayList<AppInfo>(packages.size)
        val entitiesToSave = ArrayList<AppEntity>(packages.size)
        val activePackages = HashSet<String>(packages.size)
        for (pair in processedChunks) {
            results.addAll(pair.first)
            entitiesToSave.addAll(pair.second)
            for (item in pair.first) {
                activePackages.add(item.packageName.value)
            }
        }

        val stalePackages = savedEntities.keys.filter { it !in activePackages }

        // Persist and prune in serialized background job without blocking UI return
        dbScope.launch {
            dbMutex.withLock {
                try {
                    appDao.insertApps(entitiesToSave)
                    if (stalePackages.isNotEmpty()) {
                        stalePackages.chunked(500).forEach { chunk ->
                            appDao.deleteByPackageNames(chunk)
                        }
                    }
                } catch (_: Exception) {
                    // Ignore background cache persistence errors
                }
            }
        }

        val sortedResults = results.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

        // Precompute package list for background icon disk caching
        val pkgNames = ArrayList<String>(sortedResults.size)
        for (app in sortedResults) {
            pkgNames.add(app.packageName.value)
        }
        AppIconManager.preheatDiskCache(appContext, pkgNames)

        sortedResults
    }

    /**
     * Query fresh dexopt details for a single package when opened in detail view.
     * Preserves lastCompilationTimestamp accurately (only updates statusChangeTimestamp if status changed).
     */
    suspend fun getFreshAppInfo(app: AppInfo): AppInfo = withContext(Dispatchers.IO) {
        val state = DexManager.getDexoptState(app.packageName)
        val now = System.currentTimeMillis()

        val newStatus = state?.status ?: app.dexStatus
        val newReason = state?.reason ?: app.dexReason
        val changed = newStatus != app.dexStatus

        dbMutex.withLock {
            val entity = appDao.getAppByPackageName(app.packageName.value)
            if (entity != null && (entity.lastKnownDexStatus != newStatus.value || entity.lastKnownDexReason != newReason.value)) {
                appDao.insertApp(
                    entity.copy(
                        lastKnownDexStatus = newStatus.value,
                        lastKnownDexReason = newReason.value,
                        statusChangeTimestamp = if (changed) now else entity.statusChangeTimestamp
                    )
                )
            }
        }

        app.copy(
            dexStatus = newStatus,
            dexReason = newReason,
            lastStatusChangeTime = if (changed) now else app.lastStatusChangeTime
        )
    }

    /**
     * Executes compiler mode via Shizuku and returns the refreshed dexopt state directly
     * so callers avoid redundant second queries.
     */
    suspend fun compileApp(packageName: PackageName, mode: CompileModeId): Result<CompileOutcome> = withContext(Dispatchers.IO) {
        val result = DexManager.compilePackage(packageName, mode)
        if (result.isSuccess) {
            val now = System.currentTimeMillis()
            val state = DexManager.getDexoptState(packageName)
            val newStatus = state?.status ?: DexStatus(mode.value)
            val newReason = state?.reason ?: DexReason.Cmdline

            dbMutex.withLock {
                val entity = appDao.getAppByPackageName(packageName.value)
                if (entity != null) {
                    val changed = entity.lastKnownDexStatus != newStatus.value
                    appDao.insertApp(
                        entity.copy(
                            lastKnownDexStatus = newStatus.value,
                            lastKnownDexReason = newReason.value,
                            lastCompilationTimestamp = now,
                            statusChangeTimestamp = if (changed) now else entity.statusChangeTimestamp
                        )
                    )
                }
            }
            Result.success(CompileOutcome(newStatus, newReason, now))
        } else {
            Result.failure(result.exceptionOrNull() ?: Exception("Failed to optimize $packageName. Check Shizuku permissions."))
        }
    }
}
