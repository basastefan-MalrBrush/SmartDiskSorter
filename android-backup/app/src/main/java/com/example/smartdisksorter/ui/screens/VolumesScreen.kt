package com.example.smartdisksorter.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.smartdisksorter.core.ActionType
import com.example.smartdisksorter.core.CoreUtils
import com.example.smartdisksorter.core.DiskInfo
import com.example.smartdisksorter.ui.MainUiState
import com.example.smartdisksorter.ui.components.DiskRowCard
import com.example.smartdisksorter.ui.components.OptionsPanelCard

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VolumesScreen(
    state: MainUiState,
    onRefreshDisks: () -> Unit,
    onAddSafVolume: () -> Unit,
    onGrantVolumeAccess: (DiskInfo) -> Unit,
    onRemoveSafVolume: (String) -> Unit,
    onToggleShowInternal: (Boolean) -> Unit,
    onToggleSelectDisk: (String) -> Unit,
    onSelectStaging: (String?) -> Unit,
    onUpdateSettings: ((com.example.smartdisksorter.core.Settings) -> com.example.smartdisksorter.core.Settings) -> Unit,
    onStartAnalysis: () -> Unit,
    onConfirmExecute: () -> Unit
) {
    var showConfirmDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Disks to include", style = MaterialTheme.typography.titleLarge)
                                Text(
                                    text = "${state.selectedDiskKeys.size} selected  ·  ${state.disks.size} volume(s) detected",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Internal", style = MaterialTheme.typography.labelLarge)
                                Spacer(Modifier.width(6.dp))
                                Switch(
                                    checked = state.showInternalVolumes,
                                    onCheckedChange = onToggleShowInternal,
                                    enabled = !state.isBusy,
                                    modifier = Modifier.testTag("switch_show_internal")
                                )
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilledTonalButton(
                                onClick = onAddSafVolume,
                                enabled = !state.isBusy,
                                modifier = Modifier.testTag("add_folder_button")
                            ) {
                                Icon(Icons.Filled.AddCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Add Folder / Drive")
                            }
                            OutlinedButton(
                                onClick = onRefreshDisks,
                                enabled = !state.isBusy,
                                modifier = Modifier.testTag("refresh_disks_button")
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Refresh")
                            }
                        }
                    }
                }
            }

            if (state.disks.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(28.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                Icons.Filled.Storage,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(40.dp)
                            )
                            Text("No external volumes found", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Connect a USB drive or SD card, toggle 'Internal', or tap 'Add Folder / Drive' to select storage directories.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(state.disks, key = { it.key }) { disk ->
                    DiskRowCard(
                        disk = disk,
                        selected = disk.key in state.selectedDiskKeys,
                        isStaging = disk.key == state.stagingDiskKey,
                        onToggleSelect = { onToggleSelectDisk(disk.key) },
                        onGrantAccess = { onGrantVolumeAccess(disk) },
                        onRemoveSaf = if (disk.treeUri != null) {
                            { onRemoveSafVolume(disk.treeUri) }
                        } else null
                    )
                }
            }

            item {
                OptionsPanelCard(
                    disks = state.disks,
                    stagingDiskKey = state.stagingDiskKey,
                    settings = state.settings,
                    enabled = !state.isBusy,
                    onStagingChange = onSelectStaging,
                    onSettingsChange = onUpdateSettings
                )
            }

            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = state.progressMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (state.planStale) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = onStartAnalysis,
                                enabled = !state.isBusy && state.selectedDiskKeys.isNotEmpty(),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("analyze_button")
                            ) {
                                Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Analyze (Dry Run)")
                            }
                            Button(
                                onClick = { showConfirmDialog = true },
                                enabled = state.canExecute,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.secondary,
                                    contentColor = MaterialTheme.colorScheme.onSecondary
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("execute_button")
                            ) {
                                Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Execute Sorting")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showConfirmDialog && state.plan != null) {
        val plan = state.plan
        val cross = plan.actionsOf(ActionType.MOVE_CROSS_DISK)
        val local = plan.actionsOf(ActionType.MOVE_SAME_DISK)
        val dups = plan.actionsOf(ActionType.DUPLICATE)
        AlertDialog(
            onDismissRequest = { showConfirmDialog = false },
            icon = { Icon(Icons.Filled.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary) },
            title = { Text("Confirm sorting") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("This will now:", fontWeight = FontWeight.SemiBold)
                    Text("• Move ${cross.size} item(s) to other disks (${CoreUtils.humanSize(cross.sumOf { it.size })})")
                    Text("• Reorganize ${local.size} item(s) on their disk")
                    Text("• Move ${dups.size} duplicate(s) to '${state.settings.todeleteRoot}/Duplicates'")
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Every cross-disk copy is verified by SHA-256 hash before the source is removed. Nothing is overwritten or deleted permanently.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showConfirmDialog = false
                        onConfirmExecute()
                    },
                    modifier = Modifier.testTag("confirm_execute_button")
                ) {
                    Text("Start Sorting")
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}
