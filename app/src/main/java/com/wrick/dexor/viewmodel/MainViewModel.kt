package com.wrick.dexor.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wrick.dexor.db.AppDatabase
import com.wrick.dexor.model.AppFilter
import com.wrick.dexor.model.AppInfo
import com.wrick.dexor.model.CompileModeId
import com.wrick.dexor.model.InstallSource
import com.wrick.dexor.model.PackageName
import com.wrick.dexor.model.ShizukuState
import com.wrick.dexor.model.SortMode
import com.wrick.dexor.repository.AppRepository
import com.wrick.dexor.shizuku.ShizukuHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BatchProgress(
    val current: Int,
    val total: Int,
    val packageName: PackageName,
    val mode: CompileModeId
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val repository: AppRepository

    init {
        val dao = AppDatabase.getDatabase(application).appDao()
        repository = AppRepository(application, dao)
    }

    // --- Master data ---
    private val _allApps = MutableStateFlow<List<AppInfo>>(emptyList())

    // --- Filter / Sort / Search ---
    private val _filter = MutableStateFlow(AppFilter.USER)
    val filter: StateFlow<AppFilter> = _filter.asStateFlow()

    private val _sortMode = MutableStateFlow(SortMode.NAME)
    val sortMode: StateFlow<SortMode> = _sortMode.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    /** Master filtered by search, sorted, and partitioned (computed on Dispatchers.Default) */
    private val _appLists = combine(
        _allApps, _sortMode, _searchQuery
    ) { apps, sort, query ->
        val filtered = if (query.isBlank()) {
            apps
        } else {
            val q = query.trim()
            apps.filter { app ->
                app.name.contains(q, ignoreCase = true) ||
                    app.packageName.value.contains(q, ignoreCase = true)
            }
        }
        val comparator = when (sort) {
            SortMode.NAME -> compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }
            SortMode.DEX_STATUS -> compareBy<AppInfo> {
                when (it.dexStatus.value.lowercase()) {
                    "speed", "speed-profile" -> 0
                    "everything" -> 1
                    "space" -> 2
                    "verify" -> 3
                    "run-from-apk", "interpret-only" -> 4
                    else -> 5
                }
            }.thenComparing(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            SortMode.SOURCE -> compareBy<AppInfo> { it.source.ordinal }
                .thenComparing(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
        val sorted = filtered.sortedWith(comparator)
        val user = ArrayList<AppInfo>(sorted.size)
        val system = ArrayList<AppInfo>(sorted.size)
        for (app in sorted) {
            if (app.source == InstallSource.SYSTEM) {
                system.add(app)
            } else {
                user.add(app)
            }
        }
        Pair<List<AppInfo>, List<AppInfo>>(user, system)
    }.flowOn(Dispatchers.Default).stateIn(
        viewModelScope,
        SharingStarted.Lazily,
        Pair(emptyList(), emptyList())
    )

    val userApps: StateFlow<List<AppInfo>> = _appLists.map { it.first }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val systemApps: StateFlow<List<AppInfo>> = _appLists.map { it.second }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    // --- UI state ---
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _shizukuState = MutableStateFlow(ShizukuState.NOT_RUNNING)
    val shizukuState: StateFlow<ShizukuState> = _shizukuState.asStateFlow()

    private val _selectedApps = MutableStateFlow<Set<PackageName>>(emptySet())
    val selectedApps: StateFlow<Set<PackageName>> = _selectedApps.asStateFlow()

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode.asStateFlow()

    private val _batchProgress = MutableStateFlow<BatchProgress?>(null)
    val batchProgress: StateFlow<BatchProgress?> = _batchProgress.asStateFlow()

    private val _snackMessage = MutableStateFlow<String?>(null)
    val snackMessage: StateFlow<String?> = _snackMessage.asStateFlow()

    // Single App Detail Screen State
    private val _detailApp = MutableStateFlow<AppInfo?>(null)
    val detailApp: StateFlow<AppInfo?> = _detailApp.asStateFlow()

    private val _isCompilingDetail = MutableStateFlow(false)
    val isCompilingDetail: StateFlow<Boolean> = _isCompilingDetail.asStateFlow()

    // Settings & Permissions Dialog State
    private val _showSettingsDialog = MutableStateFlow(false)
    val showSettingsDialog: StateFlow<Boolean> = _showSettingsDialog.asStateFlow()

    fun openSettingsDialog() { _showSettingsDialog.value = true }
    fun closeSettingsDialog() { _showSettingsDialog.value = false }

    // Compatibility aliases
    val showPermissionsDialog: StateFlow<Boolean> get() = showSettingsDialog
    fun openPermissionsDialog() = openSettingsDialog()
    fun closePermissionsDialog() = closeSettingsDialog()

    private var detailJob: Job? = null

    fun openAppDetail(app: AppInfo) {
        detailJob?.cancel()
        _detailApp.value = app
        detailJob = viewModelScope.launch {
            val fresh = repository.getFreshAppInfo(app)
            if (_detailApp.value?.packageName == app.packageName) {
                _detailApp.value = fresh
            }
            updateAppInList(fresh)
        }
    }

    fun closeAppDetail() {
        detailJob?.cancel()
        _detailApp.value = null
    }

    fun clearSnack() { _snackMessage.value = null }

    // --- Actions ---

    private fun resolveShizukuState(): ShizukuState {
        return when {
            !ShizukuHelper.isShizukuAvailable() -> ShizukuState.NOT_RUNNING
            !ShizukuHelper.hasPermission() -> ShizukuState.NO_PERMISSION
            else -> ShizukuState.READY
        }
    }

    fun refreshShizukuState() {
        viewModelScope.launch(Dispatchers.IO) {
            _shizukuState.value = resolveShizukuState()
        }
    }

    fun requestShizukuPermission() {
        ShizukuHelper.requestPermission()
    }

    fun setFilter(f: AppFilter) { _filter.value = f }
    fun setSortMode(s: SortMode) { _sortMode.value = s }
    fun setSearchQuery(q: String) { _searchQuery.value = q }

    private var loadJob: Job? = null

    fun loadApps(forceRefresh: Boolean = false) {
        if (!forceRefresh && (loadJob?.isActive == true || _allApps.value.isNotEmpty())) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _isLoading.value = true
            _shizukuState.value = withContext(Dispatchers.IO) { resolveShizukuState() }
            try {
                _allApps.value = repository.getInstalledApps()
            } catch (e: Exception) {
                _snackMessage.value = "Error loading apps: ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun refreshApps() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _isLoading.value = true
            _shizukuState.value = withContext(Dispatchers.IO) { resolveShizukuState() }
            try {
                val apps = repository.getInstalledApps()
                _allApps.value = apps
                _snackMessage.value = "Refreshed ${apps.size} packages"
            } catch (e: Exception) {
                _snackMessage.value = "Refresh failed: ${e.message}"
            } finally {
                _isLoading.value = false
            }
        }
    }

    private fun updateAppInList(updatedApp: AppInfo) {
        val current = _allApps.value
        val idx = current.indexOfFirst { it.packageName == updatedApp.packageName }
        if (idx != -1) {
            val mutable = current.toMutableList()
            mutable[idx] = updatedApp
            _allApps.value = mutable
        }
    }

    private fun applyBatchUpdatesInMemory(updates: Map<PackageName, AppRepository.CompileOutcome>) {
        if (updates.isEmpty()) return
        val current = _allApps.value
        val updated = current.map { app ->
            val outcome = updates[app.packageName]
            if (outcome != null) {
                val changed = app.dexStatus != outcome.status
                app.copy(
                    dexStatus = outcome.status,
                    dexReason = outcome.reason,
                    lastCompilationTime = outcome.timestamp,
                    lastStatusChangeTime = if (changed) outcome.timestamp else app.lastStatusChangeTime
                )
            } else {
                app
            }
        }
        _allApps.value = updated
        _detailApp.value?.let { detail ->
            updates[detail.packageName]?.let { outcome ->
                val changed = detail.dexStatus != outcome.status
                _detailApp.value = detail.copy(
                    dexStatus = outcome.status,
                    dexReason = outcome.reason,
                    lastCompilationTime = outcome.timestamp,
                    lastStatusChangeTime = if (changed) outcome.timestamp else detail.lastStatusChangeTime
                )
            }
        }
    }

    // --- Selection ---
    fun toggleSelectionMode() {
        _isSelectionMode.value = !_isSelectionMode.value
        if (!_isSelectionMode.value) _selectedApps.value = emptySet()
    }

    fun toggleAppSelection(pkg: PackageName) {
        val cur = _selectedApps.value.toMutableSet()
        if (!cur.add(pkg)) cur.remove(pkg)
        _selectedApps.value = cur
        if (cur.isEmpty()) _isSelectionMode.value = false
    }

    fun selectAll(packages: Collection<PackageName>) { _selectedApps.value = packages.toSet() }
    fun deselectAll() { _selectedApps.value = emptySet(); _isSelectionMode.value = false }

    // --- Compilation ---
    fun compileApp(packageName: PackageName, mode: CompileModeId) {
        if (_isCompilingDetail.value) return

        viewModelScope.launch {
            val state = withContext(Dispatchers.IO) { resolveShizukuState() }
            _shizukuState.value = state
            if (state != ShizukuState.READY) {
                _snackMessage.value = "Shizuku permission required to apply mode"
                _showSettingsDialog.value = true
                return@launch
            }

            _isCompilingDetail.value = true
            _snackMessage.value = "Optimizing $packageName ($mode)..."
            try {
                val result = repository.compileApp(packageName, mode)
                result.onSuccess { outcome ->
                    applyBatchUpdatesInMemory(mapOf(packageName to outcome))
                    _snackMessage.value = "$packageName optimized ($mode)"
                }.onFailure { err ->
                    _snackMessage.value = "Failed: ${err.message}"
                }
            } finally {
                _isCompilingDetail.value = false
            }
        }
    }

    fun compileBatch(mode: CompileModeId) {
        if (_batchProgress.value != null) return
        val pkgs = _selectedApps.value.toList()
        if (pkgs.isEmpty()) return

        viewModelScope.launch {
            val state = withContext(Dispatchers.IO) { resolveShizukuState() }
            _shizukuState.value = state
            if (state != ShizukuState.READY) {
                _snackMessage.value = "Shizuku permission required to apply mode"
                _showSettingsDialog.value = true
                return@launch
            }

            var ok = 0
            var fail = 0
            val outcomes = HashMap<PackageName, AppRepository.CompileOutcome>(pkgs.size)

            try {
                for ((i, pkg) in pkgs.withIndex()) {
                    _batchProgress.value = BatchProgress(i + 1, pkgs.size, pkg, mode)
                    val result = repository.compileApp(pkg, mode)
                    result.onSuccess { outcome ->
                        ok++
                        outcomes[pkg] = outcome
                    }.onFailure {
                        fail++
                    }
                }
            } finally {
                _batchProgress.value = null
            }

            _isSelectionMode.value = false
            _selectedApps.value = emptySet()
            applyBatchUpdatesInMemory(outcomes)
            _snackMessage.value = "Batch complete: $ok optimized, $fail failed"
        }
    }
}
