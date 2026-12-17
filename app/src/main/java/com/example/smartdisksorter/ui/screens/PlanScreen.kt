package com.example.smartdisksorter.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.smartdisksorter.core.ActionType
import com.example.smartdisksorter.core.CoreUtils
import com.example.smartdisksorter.core.Plan
import com.example.smartdisksorter.core.PlannedAction
import com.example.smartdisksorter.core.ReportExporter
import com.example.smartdisksorter.ui.ExportFormat
import com.example.smartdisksorter.ui.MainUiState
import com.example.smartdisksorter.ui.theme.MonoFontFamily

private enum class MoveFilter(val label: String, val type: ActionType?) {
    ALL("All actions", null),
    CROSS("Move to other disk", ActionType.MOVE_CROSS_DISK),
    SAME("Reorganize on disk", ActionType.MOVE_SAME_DISK),
    DUP("Duplicates", ActionType.DUPLICATE),
    IN_PLACE("Already in place", ActionType.IN_PLACE)
}

private enum class MoveSort(val label: String) {
    DEFAULT("Default"),
    LARGEST("Largest first"),
    CATEGORY("Category")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlanScreen(
    state: MainUiState,
    onExport: (ExportFormat) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("Summary", "Moves", "Skipped", "Issues")

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            tabs.forEachIndexed { index, title ->
                val countBadge = when (index) {
                    1 -> state.plan?.actions?.size
                    2 -> state.plan?.skipped?.size
                    3 -> state.plan?.let { it.conflicts.size + it.warnings.size }
                    else -> null
                }
                Tab(
                    selected = selectedTab == index,
                    onClick = { selectedTab = index },
                    modifier = Modifier.testTag("plan_tab_$title"),
                    text = {
                        Text(if (countBadge != null && countBadge > 0) "$title ($countBadge)" else title)
                    }
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 920.dp)
        ) {
            when (selectedTab) {
                0 -> SummaryTab(state, onExport)
                1 -> MovesTab(state.plan)
                2 -> SkippedTab(state.plan)
                3 -> IssuesTab(state.plan)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryTab(state: MainUiState, onExport: (ExportFormat) -> Unit) {
    val execSummary = state.executionSummaryText
    val plan = state.plan
    var exportMenuOpen by remember { mutableStateOf(false) }

    if (execSummary != null && plan == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Execution Result", style = MaterialTheme.typography.titleLarge)
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Text(
                    text = execSummary,
                    fontFamily = MonoFontFamily,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(14.dp)
                )
            }
        }
        return
    }

    if (plan == null) {
        EmptyPlanNotice("Select one or more disks in Volumes and tap 'Analyze (Dry Run)'.\n\nNothing is moved until you review the plan and confirm it.")
        return
    }

    val cross = plan.actionsOf(ActionType.MOVE_CROSS_DISK)
    val same = plan.actionsOf(ActionType.MOVE_SAME_DISK)
    val dups = plan.actionsOf(ActionType.DUPLICATE)
    val inPlace = plan.actionsOf(ActionType.IN_PLACE)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Dry Run Summary", style = MaterialTheme.typography.titleLarge)
                Box {
                    OutlinedButton(
                        onClick = { exportMenuOpen = true },
                        enabled = state.canExport,
                        modifier = Modifier.testTag("export_report_button")
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Export")
                    }
                    DropdownMenu(
                        expanded = exportMenuOpen,
                        onDismissRequest = { exportMenuOpen = false }
                    ) {
                        for (fmt in ExportFormat.entries) {
                            DropdownMenuItem(
                                text = { Text("Export ${fmt.label}") },
                                onClick = {
                                    exportMenuOpen = false
                                    onExport(fmt)
                                }
                            )
                        }
                    }
                }
            }
        }

        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricChip("Cross-disk", "${cross.size} (${CoreUtils.humanSize(cross.sumOf { it.size })})")
                MetricChip("Same-disk", "${same.size}")
                MetricChip("In place", "${inPlace.size}")
                MetricChip("Duplicates", "${dups.size} (${CoreUtils.humanSize(dups.sumOf { it.size })})")
                MetricChip("Skipped", "${plan.skipped.size}")
                MetricChip("Issues", "${plan.conflicts.size + plan.warnings.size}")
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Space & Size Bands per Disk", style = MaterialTheme.typography.titleMedium)
                    for (disk in plan.disks) {
                        val proj = plan.projections[disk.key]
                        val band = plan.bands[disk.key]
                        val bandLabel = if (band != null) ReportExporter.formatBandPublic(band.first, band.second) else "all"
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(disk.name, fontWeight = FontWeight.SemiBold)
                                    Text("Band: $bandLabel", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                                if (proj != null) {
                                    Text(
                                        "Free now: ${CoreUtils.humanSize(disk.free)}  ·  In: +${CoreUtils.humanSize(proj.bytesIn)}  ·  Out: -${CoreUtils.humanSize(proj.bytesOut)}  ·  After: ${CoreUtils.humanSize(proj.freeAfter)}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Text(
                    text = ReportExporter.planSummary(plan),
                    fontFamily = MonoFontFamily,
                    fontSize = 11.5.sp,
                    lineHeight = 17.sp,
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(14.dp)
                )
            }
        }
    }
}

@Composable
private fun MetricChip(label: String, value: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MovesTab(plan: Plan?) {
    if (plan == null) {
        EmptyPlanNotice("Run Analyze (Dry Run) to inspect planned moves.")
        return
    }
    var filter by remember { mutableStateOf(MoveFilter.ALL) }
    var sort by remember { mutableStateOf(MoveSort.DEFAULT) }

    val filtered = remember(plan, filter, sort) {
        val base = plan.actions.filter { filter.type == null || it.action == filter.type }
        when (sort) {
            MoveSort.DEFAULT -> base
            MoveSort.LARGEST -> base.sortedByDescending { it.size }
            MoveSort.CATEGORY -> base.sortedBy { it.category }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (f in MoveFilter.entries) {
                    FilterChip(
                        selected = filter == f,
                        onClick = { filter = f },
                        label = { Text(f.label) }
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${filtered.size} action(s)", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                for (s in MoveSort.entries) {
                    FilterChip(
                        selected = sort == s,
                        onClick = { sort = s },
                        label = { Text(s.label) }
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            EmptyPlanNotice("No actions match the selected filter.")
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filtered.take(10_000)) { action ->
                    ActionItemCard(action)
                }
            }
        }
    }
}

@Composable
private fun ActionItemCard(action: PlannedAction) {
    val badgeColor = when (action.action) {
        ActionType.MOVE_CROSS_DISK -> MaterialTheme.colorScheme.primaryContainer
        ActionType.MOVE_SAME_DISK -> MaterialTheme.colorScheme.secondaryContainer
        ActionType.DUPLICATE -> MaterialTheme.colorScheme.tertiaryContainer
        ActionType.IN_PLACE -> MaterialTheme.colorScheme.surfaceVariant
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Surface(color = badgeColor, shape = MaterialTheme.shapes.small) {
                    Text(
                        text = action.action.label,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                Text(
                    text = "${action.category}  ·  ${CoreUtils.humanSize(action.size)}",
                    style = MaterialTheme.typography.labelLarge
                )
            }
            Text(
                text = "From: ${action.srcDiskName}:${action.srcRel}",
                fontFamily = MonoFontFamily,
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "To:   ${action.dstDiskName}:${action.dstRel}" + if (action.renamedDueToConflict) " (renamed)" else "",
                fontFamily = MonoFontFamily,
                fontSize = 11.5.sp
            )
            Text(
                text = action.reason,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SkippedTab(plan: Plan?) {
    if (plan == null) {
        EmptyPlanNotice("Run Analyze (Dry Run) to see skipped files.")
        return
    }
    if (plan.skipped.isEmpty()) {
        EmptyPlanNotice("No skipped files.")
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(plan.skipped.take(10_000)) { entry ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${entry.diskName}:${entry.relPath}", fontFamily = MonoFontFamily, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Text(CoreUtils.humanSize(entry.size), style = MaterialTheme.typography.labelLarge)
                    }
                    Text(entry.reason, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun IssuesTab(plan: Plan?) {
    if (plan == null) {
        EmptyPlanNotice("Run Analyze (Dry Run) to inspect conflicts and warnings.")
        return
    }
    if (plan.conflicts.isEmpty() && plan.warnings.isEmpty()) {
        EmptyPlanNotice("No conflicts or warnings.")
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (plan.conflicts.isNotEmpty()) {
            item { Text("Conflicts (${plan.conflicts.size})", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.error) }
            items(plan.conflicts) { c ->
                IssueCard(c, isError = true)
            }
        }
        if (plan.warnings.isNotEmpty()) {
            item {
                Spacer(Modifier.height(6.dp))
                Text("Warnings (${plan.warnings.size})", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.tertiary)
            }
            items(plan.warnings) { w ->
                IssueCard(w, isError = false)
            }
        }
    }
}

@Composable
private fun IssueCard(text: String, isError: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isError) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
            else MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.4f)
        )
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Icon(
                Icons.Filled.Warning,
                contentDescription = null,
                tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun EmptyPlanNotice(message: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Filled.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
            Text(message, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
