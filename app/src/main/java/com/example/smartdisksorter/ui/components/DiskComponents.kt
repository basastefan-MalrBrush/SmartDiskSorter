package com.example.smartdisksorter.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.smartdisksorter.R
import com.example.smartdisksorter.core.CoreUtils
import com.example.smartdisksorter.core.DiskInfo
import com.example.smartdisksorter.core.Settings

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiskRowCard(
    disk: DiskInfo,
    selected: Boolean,
    isStaging: Boolean,
    onToggleSelect: () -> Unit,
    onGrantAccess: () -> Unit,
    onRemoveSaf: (() -> Unit)?
) {
    val enabled = disk.selectable && !isStaging
    val border = if (selected) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
    } else if (isStaging) {
        BorderStroke(1.5.dp, MaterialTheme.colorScheme.tertiary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("disk_card_${disk.name}")
            .then(
                if (enabled) Modifier.clickable { onToggleSelect() } else Modifier
            ),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        border = border
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { if (enabled) onToggleSelect() },
                    enabled = enabled,
                    modifier = Modifier.testTag("disk_checkbox_${disk.name}")
                )
                Icon(
                    imageVector = if (disk.isRemovable) Icons.Filled.Usb else Icons.Filled.Storage,
                    contentDescription = null,
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = disk.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = disk.mountLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (isStaging) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = "STAGING",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                if (onRemoveSaf != null) {
                    IconButton(onClick = onRemoveSaf) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.cd_remove_volume),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Spacer(Modifier.height(8.dp))

            val barColor = if (disk.usedFraction > 0.9f) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.primary
            }
            LinearProgressIndicator(
                progress = { disk.usedFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(7.dp),
                color = barColor,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )

            Spacer(Modifier.height(8.dp))

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!disk.capacityUnknown && disk.total > 0L) {
                    Text(
                        text = "${CoreUtils.humanSize(disk.total)} total  ·  ${CoreUtils.humanSize(disk.used)} used  ·  ${CoreUtils.humanSize(disk.free)} free",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (disk.capacityUnknown) {
                    Text(
                        text = "Capacity unavailable via SAF provider",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
                if (disk.bus.isNotEmpty()) {
                    BadgeTag(disk.bus)
                }
                if (disk.fsType.isNotEmpty()) {
                    BadgeTag(disk.fsType)
                }
                if (disk.isRemovable) {
                    BadgeTag("Removable")
                } else if (disk.isInternal) {
                    BadgeTag("Internal")
                }
            }

            if (disk.needsPermissionGrant) {
                Spacer(Modifier.height(10.dp))
                FilledTonalButton(
                    onClick = onGrantAccess,
                    modifier = Modifier.testTag("grant_access_${disk.name}")
                ) {
                    Icon(Icons.Filled.LockOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Grant Folder Access (SAF)")
                }
            } else if (!disk.selectable) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Unavailable: ${disk.unselectableReason}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            } else if (!disk.capabilityWarning.isNullOrBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = disk.capabilityWarning,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }
    }
}

@Composable
private fun BadgeTag(text: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OptionsPanelCard(
    disks: List<DiskInfo>,
    stagingDiskKey: String?,
    settings: Settings,
    enabled: Boolean,
    onStagingChange: (String?) -> Unit,
    onSettingsChange: ((Settings) -> Settings) -> Unit
) {
    val selectableDisks = disks.filter { it.selectable }
    var stagingExpanded by remember { mutableStateOf(false) }
    val selectedStagingLabel = selectableDisks.firstOrNull { it.key == stagingDiskKey }?.name ?: "None"

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Sorting Options", style = MaterialTheme.typography.titleMedium)

            ExposedDropdownMenuBox(
                expanded = stagingExpanded && enabled,
                onExpandedChange = { if (enabled) stagingExpanded = !stagingExpanded }
            ) {
                OutlinedTextField(
                    value = selectedStagingLabel,
                    onValueChange = {},
                    readOnly = true,
                    enabled = enabled,
                    label = { Text("Staging disk (temporary / backup)") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = stagingExpanded) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        .testTag("staging_dropdown")
                )
                ExposedDropdownMenu(
                    expanded = stagingExpanded && enabled,
                    onDismissRequest = { stagingExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("None") },
                        onClick = {
                            onStagingChange(null)
                            stagingExpanded = false
                        }
                    )
                    for (d in selectableDisks) {
                        DropdownMenuItem(
                            text = { Text("${d.name} (${CoreUtils.humanSize(d.free)} free)") },
                            onClick = {
                                onStagingChange(d.key)
                                stagingExpanded = false
                            }
                        )
                    }
                }
            }

            OutlinedTextField(
                value = settings.libraryRoot,
                onValueChange = { next ->
                    onSettingsChange { it.copy(libraryRoot = next) }
                },
                enabled = enabled,
                singleLine = true,
                label = { Text("Library folder name") },
                leadingIcon = { Icon(Icons.Filled.FolderOpen, contentDescription = null) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("library_folder_input")
            )

            SettingSwitchRow(
                title = "Keep projects together",
                subtitle = "Keep files belonging to the same detected project on one disk",
                checked = settings.keepProjectsTogether,
                enabled = enabled,
                testTag = "switch_keep_projects",
                onCheckedChange = { v -> onSettingsChange { it.copy(keepProjectsTogether = v) } }
            )
            SettingSwitchRow(
                title = "Re-verify hashes (slow)",
                subtitle = "Re-read and verify SHA-256 hashes of already processed files",
                checked = settings.verifyHashes,
                enabled = enabled,
                testTag = "switch_verify_hashes",
                onCheckedChange = { v -> onSettingsChange { it.copy(verifyHashes = v) } }
            )
            SettingSwitchRow(
                title = "Backup to staging first",
                subtitle = "Keep a verified safety copy on the staging disk before removing source",
                checked = settings.backupToStaging,
                enabled = enabled,
                testTag = "switch_backup_staging",
                onCheckedChange = { v -> onSettingsChange { it.copy(backupToStaging = v) } }
            )
            SettingSwitchRow(
                title = "Remove empty folders",
                subtitle = "Clean up folders left empty after moving files",
                checked = settings.cleanupEmptyDirs,
                enabled = enabled,
                testTag = "switch_cleanup_dirs",
                onCheckedChange = { v -> onSettingsChange { it.copy(cleanupEmptyDirs = v) } }
            )
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
fun ProgressBanner(
    visible: Boolean,
    fraction: Float?,
    message: String,
    onCancel: () -> Unit
) {
    AnimatedVisibility(visible = visible) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier.testTag("cancel_operation_button")
                    ) {
                        Icon(
                            Icons.Filled.Cancel,
                            contentDescription = stringResource(R.string.cd_cancel_work),
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("Cancel", color = MaterialTheme.colorScheme.error)
                    }
                }
                Spacer(Modifier.height(6.dp))
                if (fraction == null) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}
