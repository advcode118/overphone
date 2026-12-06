package dev.droidkit.pocketharness.ui.approvals

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.core.ApprovalRequest
import dev.droidkit.pocketharness.core.ApprovalStatus
import dev.droidkit.pocketharness.core.DroidKitJson
import dev.droidkit.pocketharness.core.RiskCategory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.JsonElement

@Composable
fun ApprovalsScreen(container: AppContainer) {
    val pendingApprovals by container.trustEngine.pendingApprovals.collectAsStateWithLifecycle()
    val approvalHistory by container.trustEngine.approvalHistory.collectAsStateWithLifecycle()

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                ApprovalInboxHeader(pendingCount = pendingApprovals.size)
            }

            if (pendingApprovals.isEmpty()) {
                item { EmptyApprovalsState() }
            } else {
                items(
                    items = pendingApprovals,
                    key = { it.id }
                ) { request ->
                    ApprovalRequestCard(
                        request = request,
                        onApprove = { container.trustEngine.resolveApproval(request.id, true) },
                        onDeny = { container.trustEngine.resolveApproval(request.id, false) }
                    )
                }
            }

            item {
                RecentDecisionsSection(
                    decisions = approvalHistory
                        .filter { it.status != ApprovalStatus.PENDING }
                        .sortedByDescending { it.createdAtMs }
                        .take(8)
                )
            }

            item { Spacer(modifier = Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun ApprovalInboxHeader(pendingCount: Int) {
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
            Surface(
                modifier = Modifier.size(54.dp),
                shape = RoundedCornerShape(18.dp),
                color = scheme.primary.copy(alpha = 0.14f)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Security,
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(30.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Approval inbox",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onPrimaryContainer
                )
                Text(
                    text = if (pendingCount == 0) {
                        "No agent action is waiting on you."
                    } else {
                        "$pendingCount sensitive ${if (pendingCount == 1) "action needs" else "actions need"} your decision."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onPrimaryContainer.copy(alpha = 0.78f)
                )
            }
        }
    }
}

@Composable
private fun EmptyApprovalsState() {
    val scheme = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
        border = BorderStroke(1.dp, scheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                modifier = Modifier.size(58.dp),
                shape = RoundedCornerShape(20.dp),
                color = scheme.secondaryContainer
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Check,
                        contentDescription = null,
                        tint = scheme.onSecondaryContainer,
                        modifier = Modifier.size(30.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "The guardrail is holding",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "DroidKit automatically gates messages, payments, installs, deletions, permission grants, security settings, denylisted apps, injection-tainted actions, and other high-risk tool calls. Anything unclear or dangerous stops here before it touches the device.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ApprovalRequestCard(
    request: ApprovalRequest,
    onApprove: () -> Unit,
    onDeny: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val screenshot = rememberScreenshot(request.screenshotBase64)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(26.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainer),
        border = BorderStroke(1.dp, scheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RiskCategoryBadge(request.riskCategory)
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = formatTime(request.createdAtMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = request.agentName,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = buildString {
                    append(request.toolName)
                    request.targetPackage?.takeIf { it.isNotBlank() }?.let {
                        append("  ·  ")
                        append(it)
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.primary
            )

            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = request.summary,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = null,
                    tint = scheme.tertiary,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = request.reason,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant
                )
            }

            screenshot?.let { bitmap ->
                Spacer(modifier = Modifier.height(14.dp))
                Image(
                    bitmap = bitmap,
                    contentDescription = "Screenshot captured when approval was requested",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(190.dp)
                        .clip(RoundedCornerShape(18.dp)),
                    contentScale = ContentScale.Crop
                )
            }

            if (request.argsJson.isNotBlank()) {
                Spacer(modifier = Modifier.height(14.dp))
                ArgumentsBox(request.argsJson)
            }

            Spacer(modifier = Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = onDeny,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error)
                ) {
                    Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Deny")
                }
                Button(
                    onClick = onApprove,
                    modifier = Modifier.weight(1.35f),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Approve")
                }
            }
        }
    }
}

@Composable
private fun ArgumentsBox(argsJson: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, scheme.outlineVariant)
    ) {
        Text(
            text = prettyJson(argsJson),
            modifier = Modifier.padding(14.dp),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = scheme.onSurfaceVariant
        )
    }
}

@Composable
private fun RiskCategoryBadge(category: RiskCategory) {
    val scheme = MaterialTheme.colorScheme
    val (containerColor, contentColor) = when (category) {
        RiskCategory.NONE -> scheme.surfaceVariant to scheme.onSurfaceVariant
        RiskCategory.MESSAGING,
        RiskCategory.INSTALL_UNINSTALL,
        RiskCategory.PERMISSION_GRANT,
        RiskCategory.SECURITY_ACCOUNT,
        RiskCategory.PAYMENT,
        RiskCategory.DENYLISTED_APP,
        RiskCategory.PROTECTED_SYSTEM,
        RiskCategory.FACTORY_RESET,
        RiskCategory.PROMPT_INJECTION -> scheme.errorContainer to scheme.onErrorContainer
        RiskCategory.DELETION,
        RiskCategory.ALLOWLIST_VIOLATION,
        RiskCategory.BUDGET_EXCEEDED,
        RiskCategory.KILL_SWITCH_ACTIVE -> scheme.tertiaryContainer to scheme.onTertiaryContainer
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = containerColor
    ) {
        Text(
            text = humanizeEnum(category.name),
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = contentColor
        )
    }
}

@Composable
private fun RecentDecisionsSection(decisions: List<ApprovalRequest>) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.History,
                contentDescription = null,
                tint = scheme.primary,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Recent decisions",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.height(10.dp))

        if (decisions.isEmpty()) {
            Text(
                text = "Approved and denied actions will appear here for quick review.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant
            )
        } else {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = scheme.surfaceContainerLow),
                border = BorderStroke(1.dp, scheme.outlineVariant)
            ) {
                decisions.forEachIndexed { index, decision ->
                    DecisionRow(decision)
                    if (index != decisions.lastIndex) {
                        HorizontalDivider(color = scheme.outlineVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun DecisionRow(decision: ApprovalRequest) {
    val scheme = MaterialTheme.colorScheme
    val approved = decision.status == ApprovalStatus.APPROVED
    val statusColor = if (approved) scheme.primary else scheme.error

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.size(34.dp),
            shape = RoundedCornerShape(12.dp),
            color = statusColor.copy(alpha = 0.12f)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = if (approved) Icons.Filled.Check else Icons.Filled.Close,
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = decision.summary,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1
            )
            Text(
                text = "${decision.agentName} · ${decision.toolName}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = humanizeEnum(decision.status.name),
            style = MaterialTheme.typography.labelMedium,
            color = statusColor,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun rememberScreenshot(encoded: String?): ImageBitmap? {
    return remember(encoded) {
        encoded?.takeIf { it.isNotBlank() }?.let { value ->
            runCatching {
                val base64 = value.substringAfter("base64,", value)
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
    }
}

private fun prettyJson(raw: String): String = runCatching {
    val element = DroidKitJson.json.parseToJsonElement(raw)
    DroidKitJson.prettyJson.encodeToString(JsonElement.serializer(), element)
}.getOrDefault(raw)

private fun humanizeEnum(value: String): String = value
    .lowercase(Locale.US)
    .split('_')
    .joinToString(" ") { word ->
        word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }

private fun formatTime(timestampMs: Long): String = Instant.ofEpochMilli(timestampMs)
    .atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.getDefault()))
