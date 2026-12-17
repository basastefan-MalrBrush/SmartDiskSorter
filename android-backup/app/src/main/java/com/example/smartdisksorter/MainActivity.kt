package com.example.smartdisksorter

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.Analytics
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.smartdisksorter.core.AppConfig
import com.example.smartdisksorter.ui.AppDestination
import com.example.smartdisksorter.ui.ExportFormat
import com.example.smartdisksorter.ui.MainViewModel
import com.example.smartdisksorter.ui.components.ProgressBanner
import com.example.smartdisksorter.ui.screens.InventoryScreen
import com.example.smartdisksorter.ui.screens.LogScreen
import com.example.smartdisksorter.ui.screens.PlanScreen
import com.example.smartdisksorter.ui.screens.VolumesScreen
import com.example.smartdisksorter.ui.theme.SmartDiskSorterTheme
import com.example.smartdisksorter.ui.theme.ThemeMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val vm: MainViewModel = viewModel()
            val state by vm.state.collectAsStateWithLifecycle()
            SmartDiskSorterTheme(themeMode = state.themeMode) {
                SmartDiskSorterApp(vm = vm)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartDiskSorterApp(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var pendingExportFormat by remember { mutableStateOf<ExportFormat?>(null) }

    val openTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            vm.addSafTree(uri)
        }
    }

    val openVolumeIntentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri -> vm.addSafTree(uri) }
        }
    }

    val createReportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        val fmt = pendingExportFormat
        pendingExportFormat = null
        if (uri != null && fmt != null) {
            vm.exportReportToUri(uri, fmt)
        }
    }

    LaunchedEffect(state.snackbarMessage) {
        state.snackbarMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            vm.consumeSnackbar()
        }
    }

    if (state.destination != AppDestination.VOLUMES) {
        BackHandler {
            vm.setDestination(AppDestination.VOLUMES)
        }
    }

    val navItems = listOf(
        Triple(AppDestination.VOLUMES, stringResource(R.string.nav_disks), Icons.Filled.Storage),
        Triple(AppDestination.PLAN, stringResource(R.string.nav_plan), Icons.Filled.Analytics),
        Triple(AppDestination.INVENTORY, stringResource(R.string.nav_inventory), Icons.Filled.Inventory2),
        Triple(AppDestination.LOG, stringResource(R.string.nav_log), Icons.AutoMirrored.Filled.ListAlt)
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 680.dp

        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(AppConfig.APP_NAME, style = MaterialTheme.typography.titleLarge)
                            Text(
                                stringResource(R.string.app_subtitle),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    ),
                    actions = {
                        IconButton(
                            onClick = {
                                val next = when (state.themeMode) {
                                    ThemeMode.SYSTEM -> ThemeMode.LIGHT
                                    ThemeMode.LIGHT -> ThemeMode.DARK
                                    ThemeMode.DARK -> ThemeMode.SYSTEM
                                }
                                vm.setThemeMode(next)
                            },
                            modifier = Modifier.testTag("theme_toggle_button")
                        ) {
                            val icon = when (state.themeMode) {
                                ThemeMode.SYSTEM -> Icons.Filled.BrightnessAuto
                                ThemeMode.LIGHT -> Icons.Filled.LightMode
                                ThemeMode.DARK -> Icons.Filled.DarkMode
                            }
                            Icon(icon, contentDescription = stringResource(R.string.cd_theme_toggle))
                        }
                    }
                )
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar {
                        for ((dest, label, icon) in navItems) {
                            NavigationBarItem(
                                selected = state.destination == dest,
                                onClick = { vm.setDestination(dest) },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_${dest.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail {
                        for ((dest, label, icon) in navItems) {
                            NavigationRailItem(
                                selected = state.destination == dest,
                                onClick = { vm.setDestination(dest) },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label) },
                                modifier = Modifier.testTag("rail_${dest.name.lowercase()}")
                            )
                        }
                    }
                }

                Column(modifier = Modifier.fillMaxSize()) {
                    ProgressBanner(
                        visible = state.isBusy,
                        fraction = state.progressFraction,
                        message = state.progressMessage,
                        onCancel = vm::cancelWork
                    )

                    Box(modifier = Modifier.weight(1f)) {
                        when (state.destination) {
                            AppDestination.VOLUMES -> VolumesScreen(
                                state = state,
                                onRefreshDisks = vm::refreshDisks,
                                onAddSafVolume = { openTreeLauncher.launch(null) },
                                onGrantVolumeAccess = { disk ->
                                    val intent = vm.createTreeIntentForVolume(disk)
                                    if (intent != null) {
                                        openVolumeIntentLauncher.launch(intent)
                                    } else {
                                        openTreeLauncher.launch(null)
                                    }
                                },
                                onRemoveSafVolume = vm::removeSafTree,
                                onToggleShowInternal = vm::setShowInternalVolumes,
                                onToggleSelectDisk = vm::toggleDiskSelection,
                                onSelectStaging = vm::setStagingDisk,
                                onUpdateSettings = vm::updateSettings,
                                onStartAnalysis = vm::startAnalysis,
                                onConfirmExecute = vm::startExecution
                            )
                            AppDestination.PLAN -> PlanScreen(
                                state = state,
                                onExport = { fmt ->
                                    pendingExportFormat = fmt
                                    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                                    createReportLauncher.launch("SmartDiskSorter-plan-$stamp.${fmt.ext}")
                                }
                            )
                            AppDestination.INVENTORY -> InventoryScreen(
                                state = state,
                                onSelectDisk = vm::selectInventoryDisk,
                                onSearchChange = vm::setInventorySearch,
                                onReload = vm::loadInventory,
                                onToggleHistory = vm::setInventoryShowHistory
                            )
                            AppDestination.LOG -> LogScreen(
                                state = state,
                                onClearLogs = vm::clearLogs
                            )
                        }
                    }
                }
            }
        }
    }

    state.errorDialogMessage?.let { err ->
        AlertDialog(
            onDismissRequest = vm::dismissErrorDialog,
            title = { Text(AppConfig.APP_NAME) },
            text = { Text(err) },
            confirmButton = {
                TextButton(onClick = vm::dismissErrorDialog) {
                    Text("OK")
                }
            }
        )
    }
}
