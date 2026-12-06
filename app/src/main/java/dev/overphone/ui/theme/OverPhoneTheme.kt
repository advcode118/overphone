package dev.overphone.ui.theme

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
import dev.overphone.core.ApprovalStatus
import dev.overphone.core.SessionStatus

object OverPhoneColors {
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

private val OverPhoneColorScheme = darkColorScheme(
    primary = OverPhoneColors.ElectricCyan,
    onPrimary = Color(0xFF03131D),
    primaryContainer = Color(0xFF123047),
    onPrimaryContainer = Color(0xFFC9F0FF),
    secondary = OverPhoneColors.GhostViolet,
    onSecondary = Color(0xFF130A26),
    secondaryContainer = Color(0xFF2A2247),
    onSecondaryContainer = Color(0xFFE7DFFF),
    tertiary = OverPhoneColors.Emerald,
    onTertiary = Color(0xFF02110C),
    tertiaryContainer = Color(0xFF123B31),
    onTertiaryContainer = Color(0xFFC8F7E7),
    error = OverPhoneColors.Crimson,
    onError = Color(0xFF1D0305),
    errorContainer = Color(0xFF4A1519),
    onErrorContainer = Color(0xFFFFD7D9),
    background = OverPhoneColors.Obsidian,
    onBackground = OverPhoneColors.TextPrimary,
    surface = OverPhoneColors.Slate,
    onSurface = OverPhoneColors.TextPrimary,
    surfaceVariant = OverPhoneColors.SlateRaised,
    onSurfaceVariant = OverPhoneColors.TextSecondary,
    surfaceTint = OverPhoneColors.ElectricCyan,
    inverseSurface = Color(0xFFE7EDF5),
    inverseOnSurface = Color(0xFF111722),
    inversePrimary = Color(0xFF087EA8),
    outline = OverPhoneColors.Hairline,
    outlineVariant = OverPhoneColors.HairlineStrong,
    scrim = Color(0xCC020409)
)

val OverPhoneTypography = Typography(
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

val OverPhoneMonoStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.Medium,
    fontSize = 12.sp,
    lineHeight = 17.sp
)

@Composable
fun OverPhoneTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OverPhoneColorScheme,
        typography = OverPhoneTypography,
        content = content
    )
}

@Composable
fun OverPhonePanel(
    modifier: Modifier = Modifier,
    raised: Boolean = false,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = if (raised) OverPhoneColors.SlateRaised else OverPhoneColors.Slate,
        contentColor = OverPhoneColors.TextPrimary,
        border = BorderStroke(1.dp, OverPhoneColors.Hairline),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        content = content
    )
}

@Composable
fun OverPhoneStatusPill(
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
    SessionStatus.ACTIVE -> OverPhoneColors.Emerald
    SessionStatus.PAUSED -> OverPhoneColors.GhostViolet
    SessionStatus.WAITING_APPROVAL -> OverPhoneColors.Amber
    SessionStatus.KILLED -> OverPhoneColors.Crimson
    SessionStatus.BUDGET_EXCEEDED -> OverPhoneColors.Amber
    SessionStatus.CLOSED -> OverPhoneColors.TextMuted
}

fun approvalStatusColor(status: ApprovalStatus): Color = when (status) {
    ApprovalStatus.PENDING -> OverPhoneColors.Amber
    ApprovalStatus.APPROVED -> OverPhoneColors.Emerald
    ApprovalStatus.DENIED -> OverPhoneColors.Crimson
    ApprovalStatus.TIMED_OUT -> OverPhoneColors.TextMuted
    ApprovalStatus.CANCELLED_BY_KILL_SWITCH -> OverPhoneColors.Crimson
    ApprovalStatus.INVALIDATED_STALE -> OverPhoneColors.Amber
}
