package dev.overphone.ui.voice

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.overphone.core.BuiltInAgentController
import dev.overphone.core.ChatMessage
import dev.overphone.ui.theme.OverPhoneColors
import dev.overphone.ui.theme.OverPhoneMonoStyle
import dev.overphone.ui.theme.OverPhoneStatusPill
import kotlinx.coroutines.launch

private val ExamplePrompts = listOf(
    "Open Settings and check battery usage",
    "Summarize my latest notifications",
    "Open Chrome and search for wireless earbuds",
    "Create a skill for ordering coffee"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentChatSheet(
    controller: BuiltInAgentController,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val messages by controller.messages.collectAsState()
    val isRunning by controller.isRunning.collectAsState()
    val isListeningVoice by controller.isListeningVoice.collectAsState()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = OverPhoneColors.Slate,
        contentColor = OverPhoneColors.TextPrimary,
        scrimColor = OverPhoneColors.Obsidian.copy(alpha = 0.82f),
        dragHandle = {
            BottomSheetDefaults.DragHandle(color = OverPhoneColors.HairlineStrong)
        }
    ) {
        AgentChatContent(
            controller = controller,
            messages = messages,
            isRunning = isRunning,
            isListeningVoice = isListeningVoice
        )
    }
}

@Composable
private fun AgentChatContent(
    controller: BuiltInAgentController,
    messages: List<ChatMessage>,
    isRunning: Boolean,
    isListeningVoice: Boolean
) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    fun sendPrompt(prompt: String) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty() || isRunning) return
        input = ""
        scope.launch {
            controller.sendUserPrompt(cleanPrompt)
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 460.dp, max = 690.dp)
            .imePadding()
            .padding(horizontal = 16.dp)
            .padding(bottom = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(13.dp),
                color = OverPhoneColors.GhostViolet.copy(alpha = 0.12f),
                contentColor = OverPhoneColors.GhostViolet,
                border = BorderStroke(1.dp, OverPhoneColors.GhostViolet.copy(alpha = 0.34f))
            ) {
                Icon(
                    imageVector = Icons.Filled.SmartToy,
                    contentDescription = null,
                    modifier = Modifier.padding(9.dp).size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Built-in agent",
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = "Text or hold the mic to speak",
                    style = MaterialTheme.typography.bodySmall,
                    color = OverPhoneColors.TextMuted
                )
            }
            OverPhoneStatusPill(
                text = when {
                    isListeningVoice -> "Listening"
                    isRunning -> "Running"
                    else -> "Ready"
                },
                color = when {
                    isListeningVoice -> OverPhoneColors.GhostViolet
                    isRunning -> OverPhoneColors.ElectricCyan
                    else -> OverPhoneColors.Emerald
                }
            )
        }

        Spacer(modifier = Modifier.height(14.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            if (messages.isEmpty()) {
                EmptyConversationState()
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    items(
                        items = messages,
                        key = { it.id }
                    ) { message ->
                        ChatMessageRow(message = message)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "Try",
            style = MaterialTheme.typography.labelMedium,
            color = OverPhoneColors.TextMuted
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            ExamplePrompts.forEach { prompt ->
                ExamplePromptChip(
                    text = prompt,
                    enabled = !isRunning,
                    onClick = { sendPrompt(prompt) }
                )
            }
        }

        Spacer(modifier = Modifier.height(11.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text(
                        text = if (isListeningVoice) "Listening…" else "Ask the agent",
                        color = OverPhoneColors.TextMuted
                    )
                },
                maxLines = 3,
                enabled = !isRunning,
                shape = RoundedCornerShape(15.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = OverPhoneColors.ElectricCyan,
                    unfocusedBorderColor = OverPhoneColors.Hairline,
                    disabledBorderColor = OverPhoneColors.Hairline.copy(alpha = 0.45f),
                    focusedContainerColor = OverPhoneColors.SlateInset,
                    unfocusedContainerColor = OverPhoneColors.SlateInset,
                    disabledContainerColor = OverPhoneColors.SlateInset.copy(alpha = 0.55f),
                    cursorColor = OverPhoneColors.ElectricCyan
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = { sendPrompt(input) }
                )
            )
            Spacer(modifier = Modifier.width(8.dp))
            PushToTalkButton(
                isListening = isListeningVoice,
                enabled = !isRunning,
                onStart = controller::startVoiceInput,
                onStop = controller::stopVoiceInput
            )
            Spacer(modifier = Modifier.width(7.dp))
            FilledIconButton(
                onClick = { sendPrompt(input) },
                enabled = input.isNotBlank() && !isRunning,
                modifier = Modifier.size(43.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = OverPhoneColors.ElectricCyan,
                    contentColor = OverPhoneColors.Obsidian,
                    disabledContainerColor = OverPhoneColors.SlateRaised,
                    disabledContentColor = OverPhoneColors.TextMuted
                )
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = "Send message",
                    modifier = Modifier.size(18.dp)
                )
            }
            if (isRunning) {
                Spacer(modifier = Modifier.width(7.dp))
                FilledIconButton(
                    onClick = controller::stopCurrentRun,
                    modifier = Modifier.size(43.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = OverPhoneColors.Crimson.copy(alpha = 0.18f),
                        contentColor = OverPhoneColors.Crimson
                    )
                ) {
                    Icon(
                        imageVector = Icons.Filled.Stop,
                        contentDescription = "Stop agent",
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyConversationState() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            shape = CircleShape,
            color = OverPhoneColors.ElectricCyan.copy(alpha = 0.1f),
            contentColor = OverPhoneColors.ElectricCyan,
            border = BorderStroke(1.dp, OverPhoneColors.ElectricCyan.copy(alpha = 0.28f))
        ) {
            Icon(
                imageVector = Icons.Filled.Mic,
                contentDescription = null,
                modifier = Modifier.padding(12.dp).size(24.dp)
            )
        }
        Spacer(modifier = Modifier.height(13.dp))
        Text(
            text = "Ready for a phone task",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Type below or hold the mic and speak naturally.",
            style = MaterialTheme.typography.bodyMedium,
            color = OverPhoneColors.TextSecondary
        )
    }
}

@Composable
private fun ExamplePromptChip(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = OverPhoneColors.SlateInset,
        contentColor = if (enabled) OverPhoneColors.TextSecondary else OverPhoneColors.TextMuted,
        border = BorderStroke(1.dp, OverPhoneColors.Hairline)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1
        )
    }
}

@Composable
private fun ChatMessageRow(message: ChatMessage) {
    when (message.role.lowercase()) {
        "tool" -> ToolMessageRow(message)
        "system" -> SystemMessageRow(message)
        else -> ConversationMessageRow(message)
    }
}

@Composable
private fun ConversationMessageRow(message: ChatMessage) {
    val isUser = message.role.equals("user", ignoreCase = true)
    val bubbleColor = if (isUser) {
        OverPhoneColors.ElectricCyan.copy(alpha = 0.13f)
    } else {
        OverPhoneColors.SlateRaised
    }
    val borderColor = if (isUser) {
        OverPhoneColors.ElectricCyan.copy(alpha = 0.34f)
    } else {
        OverPhoneColors.Hairline
    }

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = if (isUser) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Column(modifier = Modifier.widthIn(max = 315.dp)) {
            Surface(
                shape = RoundedCornerShape(
                    topStart = 17.dp,
                    topEnd = 17.dp,
                    bottomStart = if (isUser) 17.dp else 5.dp,
                    bottomEnd = if (isUser) 5.dp else 17.dp
                ),
                color = bubbleColor,
                border = BorderStroke(1.dp, borderColor)
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    if (message.isVoice) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Mic,
                                contentDescription = null,
                                tint = if (isUser) OverPhoneColors.ElectricCyan else OverPhoneColors.GhostViolet,
                                modifier = Modifier.size(11.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Voice",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isUser) OverPhoneColors.ElectricCyan else OverPhoneColors.GhostViolet
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                    Text(
                        text = message.content,
                        style = MaterialTheme.typography.bodyMedium,
                        color = OverPhoneColors.TextPrimary
                    )
                }
            }
            if (message.toolCalls.isNotEmpty()) {
                Spacer(modifier = Modifier.height(5.dp))
                message.toolCalls.forEach { toolCall ->
                    ToolExecutionChip(toolName = toolCall)
                    Spacer(modifier = Modifier.height(4.dp))
                }
            }
        }
    }
}

@Composable
private fun ToolMessageRow(message: ChatMessage) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(11.dp),
            color = OverPhoneColors.SlateInset,
            border = BorderStroke(1.dp, OverPhoneColors.Hairline)
        ) {
            Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)) {
                Text(
                    text = "Tool execution",
                    style = MaterialTheme.typography.labelSmall,
                    color = OverPhoneColors.ElectricCyan
                )
                if (message.content.isNotBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = message.content,
                        style = OverPhoneMonoStyle,
                        color = OverPhoneColors.TextSecondary,
                        maxLines = 3
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemMessageRow(message: ChatMessage) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = message.content,
            style = MaterialTheme.typography.bodySmall,
            color = OverPhoneColors.TextMuted
        )
    }
}

@Composable
private fun ToolExecutionChip(toolName: String) {
    Surface(
        shape = CircleShape,
        color = OverPhoneColors.ElectricCyan.copy(alpha = 0.09f),
        contentColor = OverPhoneColors.ElectricCyan,
        border = BorderStroke(1.dp, OverPhoneColors.ElectricCyan.copy(alpha = 0.24f))
    ) {
        Text(
            text = toolName,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            style = OverPhoneMonoStyle,
            maxLines = 1
        )
    }
}

@Composable
private fun PushToTalkButton(
    isListening: Boolean,
    enabled: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val transition = rememberInfiniteTransition(label = "voicePulse")
    val pulse by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 760, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "voicePulseAlpha"
    )
    val activeColor = if (enabled) OverPhoneColors.GhostViolet else OverPhoneColors.TextMuted
    val backgroundColor = when {
        isListening -> activeColor.copy(alpha = 0.18f + (pulse * 0.12f))
        enabled -> activeColor.copy(alpha = 0.13f)
        else -> activeColor.copy(alpha = 0.07f)
    }
    val borderAlpha = when {
        isListening -> 0.45f + (pulse * 0.35f)
        enabled -> 0.36f
        else -> 0.18f
    }

    Box(
        modifier = Modifier
            .size(52.dp)
            .semantics {
                contentDescription = "Push to talk"
                role = Role.Button
            }
            .clip(CircleShape)
            .background(backgroundColor)
            .border(
                width = 1.dp,
                color = activeColor.copy(alpha = borderAlpha.coerceAtMost(1f)),
                shape = CircleShape
            )
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onPress = {
                        onStart()
                        try {
                            tryAwaitRelease()
                        } finally {
                            onStop()
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Filled.Mic,
            contentDescription = null,
            tint = if (isListening) Color.White else activeColor,
            modifier = Modifier.size(23.dp)
        )
    }
}
