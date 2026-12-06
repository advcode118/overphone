package dev.droidkit.pocketharness.ui.skills

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.core.SkillScript
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun SkillsScreen(container: AppContainer) {
    val skills by container.skillEngine.skills.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var importDialogVisible by remember { mutableStateOf(false) }
    var importJson by remember { mutableStateOf("") }
    var replayTarget by remember { mutableStateOf<SkillScript?>(null) }
    var deleteTarget by remember { mutableStateOf<SkillScript?>(null) }
    var exportPreview by remember { mutableStateOf<Pair<SkillScript, String>?>(null) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                SkillsHeader(onImportClick = { importDialogVisible = true })
            }

            item {
                SkillKpiStrip(skills = skills)
            }

            if (skills.isEmpty()) {
                item {
                    EmptySkillsState(onImportClick = { importDialogVisible = true })
                }
            } else {
                items(
                    items = skills.sortedByDescending { it.updatedAtMs },
                    key = { it.id }
                ) { skill ->
                    SkillCard(
                        skill = skill,
                        onReplay = { replayTarget = skill },
                        onExport = {
                            scope.launch {
                                val json = runCatching {
                                    container.skillEngine.exportSkillJson(skill.id)
                                }.getOrNull()
                                if (json != null) {
                                    exportPreview = skill to json
                                } else {
                                    snackbarHostState.showSnackbar("Could not export ${skill.name}.")
                                }
                            }
                        },
                        onDelete = { deleteTarget = skill }
                    )
                }
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }

    if (importDialogVisible) {
        ImportSkillDialog(
            json = importJson,
            onJsonChange = { importJson = it },
            onDismiss = { importDialogVisible = false },
            onImport = {
                val payload = importJson
                importDialogVisible = false
                scope.launch {
                    try {
                        val imported = container.skillEngine.importSkillJson(payload)
                        importJson = ""
                        snackbarHostState.showSnackbar("Imported ${imported.name}.")
                    } catch (error: Exception) {
                        snackbarHostState.showSnackbar("Import failed: ${error.message ?: "invalid skill JSON"}")
                    }
                }
            }
        )
    }

    replayTarget?.let { skill ->
        ReplaySkillDialog(
            skill = skill,
            onDismiss = { replayTarget = null },
            onReplay = { params ->
                replayTarget = null
                scope.launch {
                    val session = container.trustEngine.createOrGetSession(
                        sessionId = null,
                        agentName = "Skill Library",
                        clientInfo = "ui/skill-replay",
                        appAllowlist = setOf(skill.targetPackage)
                    )
                    try {
                        val result = container.skillEngine.replaySkill(
                            skillId = skill.id,
                            params = params,
                            sessionId = session.sessionId,
                            displayId = session.displayId,
                            executor = container.toolExecutor
                        )
                        val message = if (result.success) {
                            "Replayed ${skill.name}: ${result.stepsExecuted}/${result.totalSteps} steps in ${result.durationMs} ms."
                        } else {
                            "Replay stopped at step ${(result.failedStepIndex ?: result.stepsExecuted) + 1}: ${result.failureReason ?: "unknown error"}"
                        }
                        snackbarHostState.showSnackbar(message)
                    } catch (error: Exception) {
                        snackbarHostState.showSnackbar("Replay failed: ${error.message ?: "unknown error"}")
                    } finally {
                        container.trustEngine.closeSession(session.sessionId)
                    }
                }
            }
        )
    }

    deleteTarget?.let { skill ->
        DeleteSkillDialog(
            skill = skill,
            onDismiss = { deleteTarget = null },
            onDelete = {
                deleteTarget = null
                scope.launch {
                    try {
                        container.skillEngine.deleteSkill(skill.id)
                        snackbarHostState.showSnackbar("Deleted ${skill.name}.")
                    } catch (error: Exception) {
                        snackbarHostState.showSnackbar("Delete failed: ${error.message ?: "unknown error"}")
                    }
                }
            }
        )
    }

    exportPreview?.let { (skill, json) ->
        ExportSkillDialog(
            skill = skill,
            json = json,
            onDismiss = { exportPreview = null },
            onCopied = {
                scope.launch { snackbarHostState.showSnackbar("Copied ${skill.name} JSON.") }
            }
        )
    }
}

@Composable
private fun SkillsHeader(onImportClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = scheme.primaryContainer,
        tonalElevation = 2.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 22.dp, vertical = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Skill library",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onPrimaryContainer
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Reusable device workflows, tuned by every replay.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onPrimaryContainer.copy(alpha = 0.78f)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Button(
                onClick = onImportClick,
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Import")
            }
        }
    }
}

private data class SkillKpis(
    val totalSkills: Int,
    val totalReplays: Int,
    val averageSpeedup: Double,
    val llmCallsSaved: Int,
    val estimatedCostSaved: Double
)

@Composable
private fun SkillKpiStrip(skills: List<SkillScript>) {
    val kpis = remember(skills) {
        val speedups = skills.map { it.stats.speedupFactor }.filter { it > 0.0 }
        SkillKpis(
            totalSkills = skills.size,
            totalReplays = skills.sumOf { it.stats.replayCount },
            averageSpeedup = if (speedups.isEmpty()) 1.0 else speedups.average(),
            llmCallsSaved = skills.sumOf { it.stats.totalLlmCallsSaved },
            estimatedCostSaved = skills.sumOf { it.stats.estimatedCostSavedUsd }
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        KpiCard(value = kpis.totalSkills.toString(), label = "Total skills")
        KpiCard(value = kpis.totalReplays.toString(), label = "Total replays")
        KpiCard(value = formatMultiplier(kpis.averageSpeedup), label = "Avg speedup")
        KpiCard(value = kpis.llmCallsSaved.toString(), label = "LLM calls saved")
        KpiCard(value = formatCurrency(kpis.estimatedCostSaved), label = "Est. cost saved")
    }
}

@Composable
private fun KpiCard(value: String, label: String) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.width(138.dp),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
        border = BorderStroke(1.dp, scheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 13.dp)) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = scheme.primary
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun EmptySkillsState(onImportClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
        border = BorderStroke(1.dp, scheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(26.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                modifier = Modifier.size(56.dp),
                shape = RoundedCornerShape(19.dp),
                color = scheme.secondaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = scheme.onSecondaryContainer,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(15.dp))
            Text(
                text = "No reusable skills yet",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(7.dp))
            Text(
                text = "Record a workflow with the agent, or import a shared skill JSON. Each replay becomes faster and cheaper than solving the task from scratch.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(16.dp))
            OutlinedButton(onClick = onImportClick, shape = RoundedCornerShape(15.dp)) {
                Text("Import skill JSON")
            }
        }
    }
}

@Composable
private fun SkillCard(
    skill: SkillScript,
    onReplay: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
        border = BorderStroke(1.dp, scheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Surface(
                    modifier = Modifier.size(48.dp),
                    shape = RoundedCornerShape(17.dp),
                    color = scheme.primary.copy(alpha = 0.13f)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = skill.name.firstOrNull()?.uppercase() ?: "S",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = scheme.primary
                        )
                    }
                }
                Spacer(modifier = Modifier.width(13.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = skill.name,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    if (skill.description.isNotBlank()) {
                        Text(
                            text = skill.description,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
                VersionBadge(skill)
            }

            Spacer(modifier = Modifier.height(13.dp))
            Text(
                text = skill.targetPackage,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.primary,
                fontFamily = FontFamily.Monospace
            )

            if (skill.parameters.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    skill.parameters.forEach { parameter ->
                        ParameterChip(name = parameter.name, required = parameter.required)
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MetricPill(text = "${skill.steps.size} ${if (skill.steps.size == 1) "step" else "steps"}")
                MetricPill(
                    text = "${formatMultiplier(skill.stats.speedupFactor)} speedup",
                    emphasized = true
                )
                MetricPill(text = "${formatPercent(skill.stats.successRate)} success")
                MetricPill(text = "${formatCurrency(skill.stats.estimatedCostSavedUsd)} saved")
            }

            Spacer(modifier = Modifier.height(17.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                Button(
                    onClick = onReplay,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(15.dp)
                ) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(5.dp))
                    Text("Replay")
                }
                OutlinedButton(
                    onClick = onExport,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(15.dp)
                ) {
                    Text("Export JSON")
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "Delete ${skill.name}",
                        tint = scheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun VersionBadge(skill: SkillScript) {
    val scheme = MaterialTheme.colorScheme
    val healed = skill.skillVersion > 1 && skill.stats.healCount > 0
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (healed) scheme.tertiaryContainer else scheme.secondaryContainer
    ) {
        Text(
            text = if (healed) "v${skill.skillVersion} · Self-healed" else "v${skill.skillVersion}",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (healed) scheme.onTertiaryContainer else scheme.onSecondaryContainer
        )
    }
}

@Composable
private fun ParameterChip(name: String, required: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = scheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, scheme.outlineVariant)
    ) {
        Text(
            text = if (required) "{$name}" else "{$name?}",
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            color = scheme.onSurfaceVariant
        )
    }
}

@Composable
private fun MetricPill(text: String, emphasized: Boolean = false) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (emphasized) scheme.primaryContainer else scheme.surfaceContainerLow,
        border = BorderStroke(
            1.dp,
            if (emphasized) scheme.primary.copy(alpha = 0.28f) else scheme.outlineVariant
        )
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (emphasized) FontWeight.Bold else FontWeight.Medium,
            color = if (emphasized) scheme.onPrimaryContainer else scheme.onSurfaceVariant
        )
    }
}

@Composable
private fun ImportSkillDialog(
    json: String,
    onJsonChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onImport: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import skill JSON") },
        text = {
            Column {
                Text(
                    text = "Paste an exported DroidKit skill. Its parameters, steps, version, and replay statistics will be validated before import.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = json,
                    onValueChange = onJsonChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 300.dp),
                    placeholder = { Text("{ \"name\": \"Send a message\", ... }") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
        },
        confirmButton = {
            Button(onClick = onImport, enabled = json.isNotBlank()) {
                Text("Import")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun ReplaySkillDialog(
    skill: SkillScript,
    onDismiss: () -> Unit,
    onReplay: (Map<String, String>) -> Unit
) {
    val values = remember(skill.id) { mutableStateMapOf<String, String>() }
    val missingRequired = skill.parameters.any { parameter ->
        parameter.required && values[parameter.name].isNullOrBlank()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Replay ${skill.name}") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (skill.parameters.isEmpty()) {
                    Text(
                        text = "This skill has no parameters. It will replay exactly as recorded in ${skill.targetPackage}.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        text = "Fill in the values for this run.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    skill.parameters.forEach { parameter ->
                        OutlinedTextField(
                            value = values[parameter.name].orEmpty(),
                            onValueChange = { values[parameter.name] = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 5.dp),
                            label = { Text("${parameter.name}${if (parameter.required) "" else " (optional)"}") },
                            placeholder = { Text(parameter.example) },
                            supportingText = {
                                if (parameter.description.isNotBlank()) {
                                    Text(parameter.description)
                                }
                            },
                            singleLine = true
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onReplay(values.toMap()) },
                enabled = !missingRequired
            ) {
                Text("Start replay")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun DeleteSkillDialog(
    skill: SkillScript,
    onDismiss: () -> Unit,
    onDelete: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error
            )
        },
        title = { Text("Delete ${skill.name}?") },
        text = {
            Text("This removes the skill and its compiled steps from this device. Replay statistics cannot be recovered.")
        },
        confirmButton = {
            Button(onClick = onDelete) { Text("Delete") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Keep skill") }
        }
    )
}

@Composable
private fun ExportSkillDialog(
    skill: SkillScript,
    json: String,
    onDismiss: () -> Unit,
    onCopied: () -> Unit
) {
    val clipboardManager = LocalClipboardManager.current
    val scrollState = rememberScrollState()

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = { Text("Export ${skill.name}") },
        text = {
            Column {
                Text(
                    text = "Share this JSON with another DroidKit device or keep it as a backup.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Text(
                        text = json,
                        modifier = Modifier
                            .verticalScroll(scrollState)
                            .padding(13.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    clipboardManager.setText(AnnotatedString(json))
                    onCopied()
                }
            ) {
                Text("Copy JSON")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

private fun formatMultiplier(value: Double): String =
    String.format(Locale.US, "%.1f×", value.coerceAtLeast(0.0))

private fun formatPercent(value: Double): String =
    "${(value.coerceIn(0.0, 1.0) * 100).toInt()}%"

private fun formatCurrency(value: Double): String =
    String.format(Locale.US, "$%.2f", value)
