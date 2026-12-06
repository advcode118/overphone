package dev.droidkit.pocketharness.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.droidkit.pocketharness.core.ApprovalStatus
import dev.droidkit.pocketharness.core.SessionStatus

object DroidKitColors {
    val Obsidian = Color(0xFF090C12)
    val Slate = Color(0xFF111622)
    val SlateRaised = Color(0xFF182032)
    val SlateInset = Color(0xFF0D121C)
    val Hairline = Color(0xFF243046)
    val HairlineStrong = Color(0xFF344563)
    val ElectricCyan = Color(0xFF38BDF8)
    val Emerald = Color(0xFF10B981)
    val Amber = Color(0xFFF59E0B)
    val Crimson = Color(0xFFEF4444)
    val GhostViolet = Color(0xFFA78BFA)
    val TextPrimary = Color(0xFFF3F7FB)
    val TextSecondary = Color(0xFFA9B6C8)
    val TextMuted = Color(0xFF65748A)
}

private val DroidKitColorScheme = darkColorScheme(
    primary = DroidKitColors.ElectricCyan,
    onPrimary = Color(0xFF03131D),
    primaryContainer = Color(0xFF123047),
    onPrimaryContainer = Color(0xFFC9F0FF),
    secondary = DroidKitColors.GhostViolet,
    onSecondary = Color(0xFF130A26),
    secondaryContainer = Color(0xFF2A2247),
    onSecondaryContainer = Color(0xFFE7DFFF),
    tertiary = DroidKitColors.Emerald,
    onTertiary = Color(0xFF02110C),
    tertiaryContainer = Color(0xFF123B31),
    onTertiaryContainer = Color(0xFFC8F7E7),
    error = DroidKitColors.Crimson,
    onError = Color(0xFF1D0305),
    errorContainer = Color(0xFF4A1519),
    onErrorContainer = Color(0xFFFFD7D9),
    background = DroidKitColors.Obsidian,
    onBackground = DroidKitColors.TextPrimary,
    surface = DroidKitColors.Slate,
    onSurface = DroidKitColors.TextPrimary,
    surfaceVariant = DroidKitColors.SlateRaised,
    onSurfaceVariant = DroidKitColors.TextSecondary,
    surfaceTint = DroidKitColors.ElectricCyan,
    inverseSurface = Color(0xFFE7EDF5),
    inverseOnSurface = Color(0xFF111722),
    inversePrimary = Color(0xFF087EA8),
    outline = DroidKitColors.Hairline,
    outlineVariant = DroidKitColors.HairlineStrong,
    scrim = Color(0xCC020409)
)

val DroidKitTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 29.sp,
        lineHeight = 35.sp,
        letterSpacing = (-0.45).sp
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 23.sp,
        lineHeight = 29.sp,
        letterSpacing = (-0.3).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 21.sp,
        letterSpacing = (-0.1).sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 11.5.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 17.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.15.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 9.5.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.35.sp
    )
)

val DroidKitMonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    lineHeight = 17.sp
)

@Composable
fun DroidKitTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DroidKitColorScheme,
        typography = DroidKitTypography,
        content = content
    )
}

@Composable
fun DroidKitPanel(
    modifier: Modifier = Modifier,
    raised: Boolean = false,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = if (raised) DroidKitColors.SlateRaised else DroidKitColors.Slate,
        contentColor = DroidKitColors.TextPrimary,
        border = BorderStroke(1.dp, DroidKitColors.Hairline),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        content = content
    )
}

@Composable
fun DroidKitStatusPill(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    showDot: Boolean = true
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = color.copy(alpha = 0.11f),
        contentColor = color,
        border = BorderStroke(1.dp, color.copy(alpha = 0.32f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showDot) {
                Surface(
                    modifier = Modifier.size(6.dp),
                    shape = CircleShape,
                    color = color
                ) {}
                Spacer(modifier = Modifier.width(5.dp))
            }
            Text(
                text = text.uppercase(),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

fun sessionStatusColor(status: SessionStatus): Color = when (status) {
    SessionStatus.ACTIVE -> DroidKitColors.Emerald
    SessionStatus.PAUSED -> DroidKitColors.GhostViolet
    SessionStatus.WAITING_APPROVAL -> DroidKitColors.Amber
    SessionStatus.KILLED -> DroidKitColors.Crimson
    SessionStatus.BUDGET_EXCEEDED -> DroidKitColors.Amber
    SessionStatus.CLOSED -> DroidKitColors.TextMuted
}

fun approvalStatusColor(status: ApprovalStatus): Color = when (status) {
    ApprovalStatus.PENDING -> DroidKitColors.Amber
    ApprovalStatus.APPROVED -> DroidKitColors.Emerald
    ApprovalStatus.DENIED -> DroidKitColors.Crimson
    ApprovalStatus.TIMED_OUT -> DroidKitColors.TextMuted
    ApprovalStatus.CANCELLED_BY_KILL_SWITCH -> DroidKitColors.Crimson
    ApprovalStatus.INVALIDATED_STALE -> DroidKitColors.Amber
}
