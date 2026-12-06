package dev.droidkit.pocketharness.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.droidkit.pocketharness.core.AppContainer
import dev.droidkit.pocketharness.core.LlmConfig
import dev.droidkit.pocketharness.core.LlmProviderType
import dev.droidkit.pocketharness.shizuku.ShizukuDeviceController
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun SettingsScreen(container: AppContainer) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column {
            Text(
                text = "Settings",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Control bridges, network exposure, model access, and hard-deny policy.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        SystemBridgesCard(
            container = container,
            onOpenAccessibilitySettings = {
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            onOpenNotificationSettings = {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        )

        NetworkSecurityCard(container = container)
        LlmProviderCard(container = container)
        DenylistCard(container = container)
    }
}

@Composable
private fun SettingsCard(
    title: String,
    subtitle: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            content()
        }
    }
}

@Composable
private fun SystemBridgesCard(
    container: AppContainer,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenNotificationSettings: () -> Unit
) {
    var shizukuReady by remember { mutableStateOf(container.deviceController.isShizukuReady()) }
    var backendMode by remember { mutableStateOf(container.deviceController.backendMode()) }
    var accessibilityConnected by remember { mutableStateOf(container.screenReader.isServiceConnected()) }
    var notificationConnected by remember { mutableStateOf(container.notificationProvider.isListenerConnected()) }
    var shizukuMessage by remember { mutableStateOf<String?>(null) }
    val shizukuController = container.deviceController as? ShizukuDeviceController

    LaunchedEffect(container) {
        while (true) {
            shizukuReady = container.deviceController.isShizukuReady()
            backendMode = container.deviceController.backendMode()
            accessibilityConnected = container.screenReader.isServiceConnected()
            notificationConnected = container.notificationProvider.isListenerConnected()
            delay(2_000L)
        }
    }

    SettingsCard(
        title = "System bridges",
        subtitle = "The device-control surfaces DroidKit uses to observe and act."
    ) {
        BridgeStatusRow(
            title = "Shizuku",
            description = "Privileged shell and input bridge",
            connected = shizukuReady,
            detail = backendMode,
            actionLabel = if (!shizukuReady && shizukuController != null) "Grant Shizuku" else null,
            onAction = if (!shizukuReady && shizukuController != null) {
                {
                    val requested = shizukuController.requestPermissionAndBind()
                    shizukuMessage = if (requested) {
                        "Approve DroidKit in the Shizuku prompt; binding completes after authorization."
                    } else {
                        "Shizuku is unavailable. Start Shizuku, then try again."
                    }
                }
            } else {
                null
            }
        )
        shizukuMessage?.let { message ->
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        BridgeStatusRow(
            title = "Accessibility",
            description = "Screen tree reading and UI interaction",
            connected = accessibilityConnected,
            detail = if (accessibilityConnected) "Service connected" else "Service disconnected",
            actionLabel = "Open settings",
            onAction = onOpenAccessibilitySettings
        )
        BridgeStatusRow(
            title = "Notification bridge",
            description = "Read notifications and use inline actions",
            connected = notificationConnected,
            detail = if (notificationConnected) "Listener connected" else "Listener disconnected",
            actionLabel = "Open settings",
            onAction = onOpenNotificationSettings
        )
    }
}

@Composable
private fun BridgeStatusRow(
    title: String,
    description: String,
    connected: Boolean,
    detail: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (connected) Icons.Filled.CheckCircle else Icons.Filled.Error,
                contentDescription = null,
                tint = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.size(24.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
            }
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NetworkSecurityCard(container: AppContainer) {
    val clipboardManager = LocalClipboardManager.current
    val isServerRunning by container.serverControl.isRunning.collectAsState()
    val bindHost by container.serverControl.bindHost.collectAsState()
    val port by container.serverControl.port.collectAsState()
    val tailscaleEnabled by container.serverControl.tailscaleEnabled.collectAsState()

    var pairingToken by remember { mutableStateOf(container.trustEngine.getPairingToken()) }
    var tokenVisible by remember { mutableStateOf(false) }
    var tailscaleMessage by remember { mutableStateOf<String?>(null) }
    var copiedMessage by remember { mutableStateOf<String?>(null) }

    SettingsCard(
        title = "Network & pairing security",
        subtitle = "Keep the control server local, explicit, and paired."
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Control server",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "$bindHost:$port",
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            StatusPill(
                connected = isServerRunning,
                connectedLabel = "Running",
                disconnectedLabel = "Stopped"
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(50)
        ) {
            Text(
                text = "0.0.0.0 binding disabled in code",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Tailscale access",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Bind pairing access to your tailnet instead of open LAN exposure.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = tailscaleEnabled,
                onCheckedChange = { enabled ->
                    val result = container.serverControl.setTailscaleEnabled(enabled)
                    tailscaleMessage = result.getOrNull() ?: result.exceptionOrNull()?.message
                }
            )
        }
        tailscaleMessage?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "Pairing token",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Required by remote clients before any tool can run.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { tokenVisible = !tokenVisible }) {
                        Icon(
                            imageVector = if (tokenVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (tokenVisible) "Hide token" else "Reveal token"
                        )
                    }
                }

                Text(
                    text = if (tokenVisible) pairingToken else "•".repeat(28),
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth()
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = {
                        clipboardManager.setText(AnnotatedString(pairingToken))
                        copiedMessage = "Pairing token copied"
                    }) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Copy token")
                    }
                    OutlinedButton(onClick = {
                        pairingToken = container.trustEngine.rotatePairingToken()
                        tokenVisible = false
                        copiedMessage = "Pairing token rotated"
                    }) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Rotate token")
                    }
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Connect from another machine",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "npx pocket-harness connect",
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(onClick = {
                    clipboardManager.setText(AnnotatedString("npx pocket-harness connect"))
                    copiedMessage = "Connect command copied"
                }) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = "Copy connect command")
                }
            }
        }

        copiedMessage?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun LlmProviderCard(container: AppContainer) {
    val savedConfig by container.builtInAgent.llmConfig.collectAsState()
    var provider by remember(savedConfig) { mutableStateOf(savedConfig.provider) }
    var model by remember(savedConfig) { mutableStateOf(savedConfig.model) }
    var baseUrl by remember(savedConfig) { mutableStateOf(savedConfig.baseUrl) }
    var apiKey by remember(savedConfig) { mutableStateOf(savedConfig.apiKey) }
    var saveMessage by remember { mutableStateOf<String?>(null) }

    SettingsCard(
        title = "Built-in agent LLM provider",
        subtitle = "Choose the model backend used by the on-device agent."
    ) {
        Text(
            text = "Provider",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LlmProviderType.entries.forEach { providerType ->
                FilterChip(
                    selected = provider == providerType,
                    onClick = {
                        provider = providerType
                        saveMessage = null
                    },
                    label = { Text(providerType.displayName()) }
                )
            }
        }

        OutlinedTextField(
            value = model,
            onValueChange = {
                model = it
                saveMessage = null
            },
            label = { Text("Model") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = baseUrl,
            onValueChange = {
                baseUrl = it
                saveMessage = null
            },
            label = { Text("Base URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        OutlinedTextField(
            value = apiKey,
            onValueChange = {
                apiKey = it
                saveMessage = null
            },
            label = { Text("API key") },
            supportingText = { Text("Stored locally and masked while typing.") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(onClick = {
                container.builtInAgent.updateConfig(
                    LlmConfig(
                        provider = provider,
                        apiKey = apiKey.trim(),
                        baseUrl = baseUrl.trim(),
                        model = model.trim()
                    )
                )
                saveMessage = "Provider settings saved"
            }) {
                Text("Save provider settings")
            }
            saveMessage?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DenylistCard(container: AppContainer) {
    val denylistedPackages by container.trustEngine.denylistedPackages.collectAsState()
    var newPackageName by remember { mutableStateOf("") }

    SettingsCard(
        title = "Hard-deny denylist",
        subtitle = "Banking, password managers, and other packages agents must never control."
    ) {
        if (denylistedPackages.isEmpty()) {
            Text(
                text = "No additional packages are denylisted.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                denylistedPackages.sorted().forEach { packageName ->
                    DenylistChip(
                        packageName = packageName,
                        locked = container.trustEngine.isDenylistedPackageLocked(packageName),
                        onRemove = { container.trustEngine.removeDenylistedPackage(packageName) }
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = newPackageName,
                onValueChange = { newPackageName = it },
                label = { Text("Add package") },
                placeholder = { Text("com.example.bank") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    val packageName = newPackageName.trim()
                    if (packageName.isNotEmpty()) {
                        container.trustEngine.addDenylistedPackage(packageName)
                        newPackageName = ""
                    }
                },
                enabled = newPackageName.isNotBlank()
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add package to denylist")
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(
                text = "Shizuku, Developer Options, DroidKit itself, and Factory Reset are permanently hard-denied in code.",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(12.dp)
            )
        }
    }
}

@Composable
private fun DenylistChip(
    packageName: String,
    locked: Boolean,
    onRemove: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(50)
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = packageName,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (locked) {
                Icon(
                    imageVector = Icons.Filled.Lock,
                    contentDescription = "$packageName is permanently denylisted",
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .size(14.dp)
                )
            } else {
                IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = "Remove $packageName from denylist",
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusPill(
    connected: Boolean,
    connectedLabel: String,
    disconnectedLabel: String
) {
    Surface(
        color = if (connected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.errorContainer,
        contentColor = if (connected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(50)
    ) {
        Text(
            text = if (connected) connectedLabel else disconnectedLabel,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

private fun LlmProviderType.displayName(): String = when (this) {
    LlmProviderType.OPENAI_COMPATIBLE -> "OpenAI compatible"
    LlmProviderType.ANTHROPIC -> "Anthropic"
    LlmProviderType.GEMINI -> "Gemini"
}
