package com.example.smartdisksorter.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.smartdisksorter.core.ActionType
import com.example.smartdisksorter.core.AppConfig
import com.example.smartdisksorter.core.CancelToken
import com.example.smartdisksorter.core.DiskInfo
import com.example.smartdisksorter.core.ExecutionResult
import com.example.smartdisksorter.core.Executor
import com.example.smartdisksorter.core.HistoryEntry
import com.example.smartdisksorter.core.InventoryRecord
import com.example.smartdisksorter.core.Plan
import com.example.smartdisksorter.core.Planner
import com.example.smartdisksorter.core.ReportExporter
import com.example.smartdisksorter.core.Settings
import com.example.smartdisksorter.data.MetadataStore
import com.example.smartdisksorter.storage.DiskDetector
import com.example.smartdisksorter.ui.theme.ThemeMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AppDestination(val label: String) {
    VOLUMES("Volumes"),
    PLAN("Plan"),
    INVENTORY("Inventory"),
    LOG("Log")
}

enum class ExportFormat(val ext: String, val mime: String, val label: String) {
    CSV("csv", "text/csv", "CSV"),
    JSON("json", "application/json", "JSON"),
    TXT("txt", "text/plain", "Text Summary")
}

data class MainUiState(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val destination: AppDestination = AppDestination.VOLUMES,
    val disks: List<DiskInfo> = emptyList(),
    val selectedDiskKeys: Set<String> = emptySet(),
    val stagingDiskKey: String? = null,
    val showInternalVolumes: Boolean = false,
    val settings: Settings = Settings(),
    val isBusy: Boolean = false,
    val progressFraction: Float? = null,
    val progressMessage: String = "Ready",
    val plan: Plan? = null,
    val planSignature: String? = null,
    val planStale: Boolean = false,
    val executionSummaryText: String? = null,
    val lastExecutionResult: ExecutionResult? = null,
    val inventoryDiskKey: String? = null,
    val inventorySearch: String = "",
    val inventoryRecords: List<InventoryRecord> = emptyList(),
    val inventoryTotalCount: Int = 0,
    val inventoryHistory: List<HistoryEntry> = emptyList(),
    val inventoryShowHistory: Boolean = false,
    val inventoryError: String? = null,
    val logs: List<String> = emptyList(),
    val snackbarMessage: String? = null,
    val errorDialogMessage: String? = null
) {
    val canExecute: Boolean
        get() = !isBusy && plan != null && !plan.cancelled && plan.hasWork && !planStale

    val canExport: Boolean
        get() = !isBusy && plan != null && !plan.cancelled
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val detector = DiskDetector(application.applicationContext)
    private val cancelToken = CancelToken()
    private val _state = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    init {
        refreshDisks()
    }

    private fun appendLog(line: String) {
        val stamped = "${timeFmt.format(Date())}  $line"
        _state.update { s ->
            val next = (s.logs + stamped).takeLast(1500)
            s.copy(logs = next)
        }
    }

    private fun currentSignature(s: MainUiState = _state.value): String {
        val selected = s.selectedDiskKeys.sorted().joinToString(",")
        return "$selected|${s.stagingDiskKey.orEmpty()}|${s.settings.signatureKey()}"
    }

    private fun withStaleCheck(s: MainUiState): MainUiState {
        val stale = s.plan != null && s.planSignature != null && currentSignature(s) != s.planSignature
        return s.copy(
            planStale = stale,
            progressMessage = if (stale && !s.isBusy) {
                "Selection or options changed - run Analyze (Dry Run) again."
            } else {
                s.progressMessage
            }
        )
    }

    fun setThemeMode(mode: ThemeMode) {
        _state.update { it.copy(themeMode = mode) }
    }

    fun setDestination(dest: AppDestination) {
        _state.update { it.copy(destination = dest) }
        if (dest == AppDestination.INVENTORY) {
            loadInventory()
        }
    }

    fun refreshDisks() {
        if (_state.value.isBusy) return
        viewModelScope.launch(Dispatchers.IO) {
            val includeInternal = _state.value.showInternalVolumes
            val detected = try {
                detector.listVolumes(includeInternal = includeInternal)
            } catch (e: Throwable) {
                appendLog("Disk detection failed: ${e.message}")
                _state.update {
                    it.copy(
                        disks = emptyList(),
                        errorDialogMessage = "Could not detect disks:\n${e.message}"
                    )
                }
                return@launch
            }
            _state.update { s ->
                val validKeys = detected.filter { it.selectable }.map { it.key }.toSet()
                val keptSelected = s.selectedDiskKeys.intersect(validKeys)
                val keptStaging = s.stagingDiskKey?.takeIf { it in validKeys }
                val finalSelected = if (keptStaging != null) keptSelected - keptStaging else keptSelected
                val invKey = s.inventoryDiskKey?.takeIf { k -> detected.any { it.key == k } }
                    ?: detected.firstOrNull { it.selectable }?.key
                withStaleCheck(
                    s.copy(
                        disks = detected,
                        selectedDiskKeys = finalSelected,
                        stagingDiskKey = keptStaging,
                        inventoryDiskKey = invKey,
                        progressMessage = "${detected.size} volume(s) detected"
                    )
                )
            }
        }
    }

    fun addSafTree(uri: Uri) {
        detector.addTreeUri(uri)
        appendLog("Added storage folder: $uri")
        refreshDisks()
        _state.update { it.copy(snackbarMessage = "Folder volume added and ready to sort.") }
    }

    fun removeSafTree(uriStr: String) {
        detector.removeTreeUri(uriStr)
        appendLog("Removed folder volume: $uriStr")
        refreshDisks()
    }

    fun createTreeIntentForVolume(disk: DiskInfo) = detector.createOpenTreeIntentForVolume(disk)

    fun setShowInternalVolumes(show: Boolean) {
        _state.update { it.copy(showInternalVolumes = show) }
        refreshDisks()
    }

    fun toggleDiskSelection(diskKey: String) {
        _state.update { s ->
            val disk = s.disks.firstOrNull { it.key == diskKey } ?: return@update s
            if (!disk.selectable || diskKey == s.stagingDiskKey) return@update s
            val next = s.selectedDiskKeys.toMutableSet()
            if (diskKey in next) next.remove(diskKey) else next.add(diskKey)
            withStaleCheck(s.copy(selectedDiskKeys = next))
        }
    }

    fun setStagingDisk(diskKey: String?) {
        _state.update { s ->
            val nextSelected = if (diskKey != null) s.selectedDiskKeys - diskKey else s.selectedDiskKeys
            withStaleCheck(s.copy(stagingDiskKey = diskKey, selectedDiskKeys = nextSelected))
        }
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        _state.update { s ->
            withStaleCheck(s.copy(settings = transform(s.settings)))
        }
    }

    fun startAnalysis() {
        val current = _state.value
        if (current.isBusy) return
        val selected = current.disks.filter { it.key in current.selectedDiskKeys && it.selectable }
        if (selected.isEmpty()) {
            _state.update { it.copy(snackbarMessage = "Please select at least one writable volume.") }
            return
        }
        val staging = current.stagingDiskKey?.let { k -> current.disks.firstOrNull { it.key == k } }
        val effectiveSettings = current.settings.copy(
            libraryRoot = current.settings.libraryRoot.trim().ifEmpty { "SmartSorted" }
        )
        if (effectiveSettings.backupToStaging && staging == null) {
            _state.update { it.copy(snackbarMessage = "'Backup to staging first' requires a staging disk.") }
            return
        }

        val sig = currentSignature(current.copy(settings = effectiveSettings))
        cancelToken.reset()
        _state.update {
            it.copy(
                isBusy = true,
                plan = null,
                planSignature = sig,
                planStale = false,
                executionSummaryText = null,
                progressFraction = null,
                progressMessage = "Starting dry run..."
            )
        }
        appendLog("Dry run started for: ${selected.joinToString(", ") { it.name }}")

        viewModelScope.launch(Dispatchers.IO) {
            try {
                var lastEmitMs = 0L
                val planner = Planner(
                    context = getApplication(),
                    detector = detector,
                    settings = effectiveSettings,
                    progress = { frac, msg ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 80L || (frac != null && frac >= 1f)) {
                            lastEmitMs = now
                            _state.update { it.copy(progressFraction = frac, progressMessage = msg) }
                        }
                    },
                    cancel = cancelToken,
                    logger = ::appendLog
                )
                val plan = planner.plan(selected, staging)
                val moves = plan.actions.count { it.action != ActionType.IN_PLACE }
                _state.update {
                    it.copy(
                        isBusy = false,
                        plan = plan,
                        planStale = false,
                        progressFraction = 1f,
                        progressMessage = if (plan.cancelled) {
                            "Dry run cancelled."
                        } else {
                            "Dry run finished: $moves planned move(s). Review Plan, then Execute."
                        },
                        destination = AppDestination.PLAN
                    )
                }
                appendLog("Dry run complete in ${String.format(Locale.US, "%.1fs", plan.durationS)} ($moves moves)")
            } catch (e: Throwable) {
                appendLog("Dry run failed: ${e.message}")
                _state.update {
                    it.copy(
                        isBusy = false,
                        progressFraction = 0f,
                        progressMessage = "Dry run failed - see Log",
                        errorDialogMessage = "Dry run failed:\n\n${e.message ?: e::class.simpleName}"
                    )
                }
            }
        }
    }

    fun startExecution() {
        val current = _state.value
        val plan = current.plan ?: return
        if (!current.canExecute) return
        val effectiveSettings = current.settings.copy(
            libraryRoot = current.settings.libraryRoot.trim().ifEmpty { "SmartSorted" }
        )

        cancelToken.reset()
        _state.update {
            it.copy(
                isBusy = true,
                progressFraction = 0f,
                progressMessage = "Starting execution..."
            )
        }
        appendLog("Execution started")

        viewModelScope.launch(Dispatchers.IO) {
            try {
                var lastEmitMs = 0L
                val executor = Executor(
                    context = getApplication(),
                    detector = detector,
                    settings = effectiveSettings,
                    progress = { frac, msg ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 80L || (frac != null && frac >= 1f)) {
                            lastEmitMs = now
                            _state.update { it.copy(progressFraction = frac, progressMessage = msg) }
                        }
                    },
                    cancel = cancelToken,
                    logger = ::appendLog
                )
                val result = executor.execute(plan)
                val summary = ReportExporter.executionSummary(result) +
                    "\n\nRun a new dry run to see the current state."
                _state.update {
                    it.copy(
                        isBusy = false,
                        plan = null,
                        planStale = false,
                        lastExecutionResult = result,
                        executionSummaryText = summary,
                        progressFraction = 1f,
                        progressMessage = "Done: ${result.done} move(s), ${result.failed.size} failed" +
                            if (result.reconciliationNeeded.isNotEmpty()) ", ${result.reconciliationNeeded.size} need reconciliation." else ".",
                        destination = AppDestination.PLAN,
                        snackbarMessage = when {
                            result.reconciliationNeeded.isNotEmpty() ->
                                "${result.reconciliationNeeded.size} transfer(s) preserved verified copy and need reconciliation. See Summary."
                            result.failed.isNotEmpty() ->
                                "${result.failed.size} item(s) could not be moved. See Summary and Log."
                            else ->
                                "Sorting complete (${result.done} moved)."
                        }
                    )
                }
                refreshDisks()
            } catch (e: Throwable) {
                appendLog("Execution failed: ${e.message}")
                _state.update {
                    it.copy(
                        isBusy = false,
                        progressFraction = 0f,
                        progressMessage = "Execution error - see Log",
                        errorDialogMessage = "Execution failed:\n\n${e.message ?: e::class.simpleName}"
                    )
                }
            }
        }
    }

    fun cancelWork() {
        if (_state.value.isBusy) {
            cancelToken.cancel()
            _state.update { it.copy(progressMessage = "Cancelling after current file...") }
            appendLog("Cancellation requested")
        }
    }

    fun selectInventoryDisk(diskKey: String) {
        _state.update { it.copy(inventoryDiskKey = diskKey) }
        loadInventory()
    }

    fun setInventorySearch(query: String) {
        _state.update { it.copy(inventorySearch = query) }
    }

    fun setInventoryShowHistory(showHistory: Boolean) {
        _state.update { it.copy(inventoryShowHistory = showHistory) }
        loadInventory()
    }

    fun loadInventory() {
        val s = _state.value
        val disk = s.disks.firstOrNull { it.key == s.inventoryDiskKey }
            ?: s.disks.firstOrNull { it.selectable }
        if (disk == null) {
            _state.update {
                it.copy(
                    inventoryRecords = emptyList(),
                    inventoryHistory = emptyList(),
                    inventoryTotalCount = 0,
                    inventoryError = "No writable volumes selected or available."
                )
            }
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val handle = detector.openHandle(disk)
                if (!handle.exists("${AppConfig.META_DIR_NAME}/${AppConfig.DB_FILE_NAME}") &&
                    !s.inventoryShowHistory
                ) {
                    // Also check SAF local cache
                    _state.update {
                        it.copy(
                            inventoryDiskKey = disk.key,
                            inventoryRecords = emptyList(),
                            inventoryHistory = emptyList(),
                            inventoryTotalCount = 0,
                            inventoryError = "No inventory found on ${disk.name}. Run Analyze (Dry Run) first."
                        )
                    }
                    return@launch
                }
                MetadataStore(getApplication(), handle, create = false).use { store ->
                    val total = store.count()
                    val records = store.iterRecords(s.inventorySearch, limit = 5_000)
                    val history = store.historyRecords(limit = 1_000)
                    _state.update {
                        it.copy(
                            inventoryDiskKey = disk.key,
                            inventoryRecords = records,
                            inventoryTotalCount = total,
                            inventoryHistory = history,
                            inventoryError = null
                        )
                    }
                }
            } catch (e: Throwable) {
                _state.update {
                    it.copy(
                        inventoryDiskKey = disk.key,
                        inventoryRecords = emptyList(),
                        inventoryHistory = emptyList(),
                        inventoryTotalCount = 0,
                        inventoryError = "No inventory yet on ${disk.name}. Run Analyze (Dry Run) first."
                    )
                }
            }
        }
    }

    fun exportReportToUri(uri: Uri, format: ExportFormat) {
        val plan = _state.value.plan ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val content = when (format) {
                    ExportFormat.CSV -> ReportExporter.exportCsv(plan)
                    ExportFormat.JSON -> ReportExporter.exportJson(plan)
                    ExportFormat.TXT -> ReportExporter.planSummary(plan, maxLines = 10_000)
                }
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                appendLog("Exported ${format.label} report")
                _state.update { it.copy(snackbarMessage = "${format.label} report exported.") }
            } catch (e: Throwable) {
                _state.update { it.copy(errorDialogMessage = "Export failed:\n${e.message}") }
            }
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun consumeSnackbar() {
        _state.update { it.copy(snackbarMessage = null) }
    }

    fun dismissErrorDialog() {
        _state.update { it.copy(errorDialogMessage = null) }
    }
}
