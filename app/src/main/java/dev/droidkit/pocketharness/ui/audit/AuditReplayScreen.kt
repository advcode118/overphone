package dev.droidkit.pocketharness.ui.audit

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.core.AuditEntryModel
import dev.droidkit.pocketharness.core.AuditRepository
import dev.droidkit.pocketharness.core.PolicyDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val auditTimeFormatter: DateTimeFormatter = DateTimeFormatter
    .ofPattern("HH:mm:ss.SSS", Locale.US)
    .withZone(ZoneId.systemDefault())

private enum class ScreenshotSide {
    BEFORE,
    AFTER
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AuditReplayScreen(container: AppContainer) {
    val recentEntries by container.auditRepository.recentEntries.collectAsState()
    var selectedSessionId by remember { mutableStateOf<String?>(null) }
    var sessionIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var allAuditEntries by remember { mutableStateOf<List<AuditEntryModel>>(emptyList()) }
    var hashChainVerified by remember { mutableStateOf<Boolean?>(null) }
    var currentIndex by remember { mutableStateOf(0) }
    var isPlaying by remember { mutableStateOf(false) }
    var playbackSpeed by remember { mutableStateOf(1f) }
    var screenshotSide by remember { mutableStateOf(ScreenshotSide.BEFORE) }

    LaunchedEffect(container, recentEntries) {
        val ids = container.auditRepository.getAllSessionIds()
        val entriesBySession = ids.flatMap { sessionId ->
            container.auditRepository.getEntriesForSession(sessionId)
        }
        sessionIds = ids
        allAuditEntries = (entriesBySession + recentEntries)
            .distinctBy { entry ->
                if (entry.id != 0L) entry.id.toString() else "${entry.sessionId}:${entry.timestampMs}:${entry.entryHash}"
            }
            .sortedWith(compareBy<AuditEntryModel> { it.timestampMs }.thenBy { it.id })
        hashChainVerified = container.auditRepository.verifyHashChain().valid
    }

    val entries = remember(allAuditEntries, selectedSessionId) {
        allAuditEntries.filter { selectedSessionId == null || it.sessionId == selectedSessionId }
    }

    LaunchedEffect(selectedSessionId, entries.size) {
        currentIndex = if (entries.isEmpty()) 0 else currentIndex.coerceIn(0, entries.lastIndex)
    }

    LaunchedEffect(isPlaying, playbackSpeed, entries) {
        if (!isPlaying || entries.isEmpty()) return@LaunchedEffect
        while (isActive) {
            delay((850f / playbackSpeed).toLong().coerceAtLeast(120L))
            if (currentIndex >= entries.lastIndex) {
                isPlaying = false
                break
            }
            currentIndex += 1
        }
    }

    val currentEntry = entries.getOrNull(currentIndex)

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            AuditReplayHeader(
                sessionIds = sessionIds,
                selectedSessionId = selectedSessionId,
                hashChainVerified = hashChainVerified,
                onSessionSelected = { sessionId ->
                    isPlaying = false
                    selectedSessionId = sessionId
                    currentIndex = 0
                }
            )
        }

        item {
            ReplayStageCard(
                entry = currentEntry,
                entriesCount = entries.size,
                currentIndex = currentIndex,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                screenshotSide = screenshotSide,
                auditRepository = container.auditRepository,
                onScreenshotSideChanged = { screenshotSide = it },
                onPlayPause = {
                    if (entries.isNotEmpty()) {
                        if (!isPlaying && currentIndex >= entries.lastIndex) currentIndex = 0
                        isPlaying = !isPlaying
                    }
                },
                onStepBack = {
                    isPlaying = false
                    currentIndex = (currentIndex - 1).coerceAtLeast(0)
                },
                onStepForward = {
                    isPlaying = false
                    currentIndex = (currentIndex + 1).coerceAtMost((entries.size - 1).coerceAtLeast(0))
                },
                onScrub = { index ->
                    isPlaying = false
                    currentIndex = index.coerceIn(0, (entries.size - 1).coerceAtLeast(0))
                },
                onSpeedSelected = { playbackSpeed = it }
            )
        }

        item {
            EntryInspectorCard(entry = currentEntry)
        }

        item {
            Text(
                text = "Event timeline",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        if (entries.isEmpty()) {
            item {
                EmptyAuditTimeline()
            }
        } else {
            itemsIndexed(entries) { index, entry ->
                AuditEventRow(
                    index = index,
                    entry = entry,
                    selected = index == currentIndex,
                    onClick = {
                        isPlaying = false
                        currentIndex = index
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AuditReplayHeader(
    sessionIds: List<String>,
    selectedSessionId: String?,
    hashChainVerified: Boolean?,
    onSessionSelected: (String?) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Audit replay",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Scrub every tool call with its visual evidence.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            HashChainBadge(verified = hashChainVerified)
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = selectedSessionId == null,
                onClick = { onSessionSelected(null) },
                label = { Text("All") }
            )
            sessionIds.forEach { sessionId ->
                FilterChip(
                    selected = selectedSessionId == sessionId,
                    onClick = { onSessionSelected(sessionId) },
                    label = { Text(shortSessionId(sessionId)) }
                )
            }
        }
    }
}

@Composable
private fun HashChainBadge(verified: Boolean?) {
    val colors = MaterialTheme.colorScheme
    val containerColor = when (verified) {
        true -> colors.primaryContainer
        false -> colors.errorContainer
        null -> colors.surfaceVariant
    }
    val contentColor = when (verified) {
        true -> colors.onPrimaryContainer
        false -> colors.onErrorContainer
        null -> colors.onSurfaceVariant
    }
    val label = when (verified) {
        true -> "Hash Chain Verified"
        false -> "Hash Chain Broken"
        null -> "Verifying hash chain"
    }
    val icon = when (verified) {
        true -> Icons.Filled.CheckCircle
        false -> Icons.Filled.Error
        null -> Icons.Filled.Shield
    }

    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(50)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(text = label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReplayStageCard(
    entry: AuditEntryModel?,
    entriesCount: Int,
    currentIndex: Int,
    isPlaying: Boolean,
    playbackSpeed: Float,
    screenshotSide: ScreenshotSide,
    auditRepository: AuditRepository,
    onScreenshotSideChanged: (ScreenshotSide) -> Unit,
    onPlayPause: () -> Unit,
    onStepBack: () -> Unit,
    onStepForward: () -> Unit,
    onScrub: (Int) -> Unit,
    onSpeedSelected: (Float) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Replay stage",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = entry?.let { "${it.toolName} · ${formatAuditTime(it.timestampMs)}" } ?: "No audit entries yet",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = screenshotSide == ScreenshotSide.BEFORE,
                        onClick = { onScreenshotSideChanged(ScreenshotSide.BEFORE) },
                        label = { Text("Before") }
                    )
                    FilterChip(
                        selected = screenshotSide == ScreenshotSide.AFTER,
                        onClick = { onScreenshotSideChanged(ScreenshotSide.AFTER) },
                        label = { Text("After") }
                    )
                }
            }

            val screenshotPath = when (screenshotSide) {
                ScreenshotSide.BEFORE -> entry?.beforeScreenshotPath
                ScreenshotSide.AFTER -> entry?.afterScreenshotPath
            }
            AuditScreenshotPreview(
                path = screenshotPath,
                label = screenshotSide.name.lowercase(Locale.US),
                auditRepository = auditRepository,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onStepBack, enabled = entriesCount > 0) {
                    Icon(Icons.Filled.SkipPrevious, contentDescription = "Step back")
                }
                FilledIconButton(onClick = onPlayPause, enabled = entriesCount > 0) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause replay" else "Play replay"
                    )
                }
                IconButton(onClick = onStepForward, enabled = entriesCount > 0) {
                    Icon(Icons.Filled.SkipNext, contentDescription = "Step forward")
                }
            }

            Slider(
                value = if (entriesCount == 0) 0f else currentIndex.toFloat(),
                onValueChange = { onScrub(it.roundToInt()) },
                valueRange = 0f..(entriesCount - 1).coerceAtLeast(1).toFloat(),
                steps = (entriesCount - 2).coerceAtLeast(0),
                enabled = entriesCount > 1,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (entriesCount == 0) "0 events" else "Step ${currentIndex + 1} of $entriesCount",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0.5f, 1f, 2f).forEach { speed ->
                        FilterChip(
                            selected = playbackSpeed == speed,
                            onClick = { onSpeedSelected(speed) },
                            label = { Text("${speed}x") }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AuditScreenshotPreview(
    path: String?,
    label: String,
    auditRepository: AuditRepository,
    modifier: Modifier = Modifier
) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, key1 = path) {
        value = if (path == null) {
            null
        } else {
            withContext(Dispatchers.IO) {
                auditRepository.loadScreenshotBytes(path)?.let { bytes ->
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }
            }
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = "$label screenshot",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit
            )
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(40.dp)
                )
                Text(
                    text = if (path == null) "No $label screenshot captured" else "Screenshot unavailable",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(50),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(10.dp)
        ) {
            Text(
                text = label.replaceFirstChar { it.titlecase(Locale.US) },
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }
}

@Composable
private fun EntryInspectorCard(entry: AuditEntryModel?) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Step inspector",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                entry?.let { PolicyBadge(decision = it.policyDecision) }
            }

            if (entry == null) {
                Text(
                    text = "Select an event to inspect its policy decision, arguments, and result.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                if (entry.injectionFlagged) {
                    Surface(
                        color = Color(0xFF9F1239),
                        contentColor = Color.White,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Warning, contentDescription = null)
                            Column {
                                Text(
                                    text = "PROMPT INJECTION FLAGGED",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold
                                )
                                entry.injectionReason?.let {
                                    Text(text = it, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }

                InspectorMetaRow("Tool", entry.toolName)
                InspectorMetaRow("Agent", entry.agentName)
                InspectorMetaRow("Session", shortSessionId(entry.sessionId))
                InspectorMetaRow("Display", entry.displayId.toString())
                InspectorMetaRow("Duration", formatDuration(entry.durationMs))
                InspectorMetaRow("Risk", entry.riskCategory.name.lowercase(Locale.US).replace('_', ' '))

                Text(
                    text = "Arguments JSON",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = entry.argsJson.ifBlank { "{}" },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp)
                    )
                }

                Text(
                    text = "Result summary",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = entry.resultSummary.ifBlank { "No result summary recorded." },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )

                if (entry.entryHash.isNotBlank()) {
                    Text(
                        text = "Entry hash ${entry.entryHash.take(16)}…",
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun InspectorMetaRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(16.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun PolicyBadge(decision: PolicyDecision) {
    val colors = MaterialTheme.colorScheme
    val (containerColor, contentColor) = when (decision) {
        PolicyDecision.ALLOW -> colors.primaryContainer to colors.onPrimaryContainer
        PolicyDecision.REQUIRE_APPROVAL -> colors.tertiaryContainer to colors.onTertiaryContainer
        PolicyDecision.HARD_DENY -> colors.errorContainer to colors.onErrorContainer
    }
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(50)
    ) {
        Text(
            text = decision.name.replace('_', ' '),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun AuditEventRow(
    index: Int,
    entry: AuditEntryModel,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        shape = shape,
        tonalElevation = if (selected) 0.dp else 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(
                        if (entry.injectionFlagged) Color(0xFF9F1239)
                        else if (selected) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = (index + 1).toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (entry.injectionFlagged || selected) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = entry.toolName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = formatAuditTime(entry.timestampMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = entry.resultSummary.ifBlank { entry.policyReason },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (entry.injectionFlagged) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = "Prompt injection flagged",
                    tint = Color(0xFF9F1239),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun EmptyAuditTimeline() {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(36.dp)
            )
            Text(
                text = "No audit events in this view",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Run an agent session and its tool calls will appear here for replay.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun shortSessionId(sessionId: String): String =
    if (sessionId.length <= 10) sessionId else sessionId.take(8) + "…"

private fun formatAuditTime(timestampMs: Long): String =
    auditTimeFormatter.format(Instant.ofEpochMilli(timestampMs))

private fun formatDuration(durationMs: Long): String =
    if (durationMs >= 1_000L) String.format(Locale.US, "%.2f s", durationMs / 1_000f) else "$durationMs ms"
