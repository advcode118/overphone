package dev.droidkit.pocketharness.ghost

import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.droidkit.pocketharness.core.GhostDisplayInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class GhostPipActivity : ComponentActivity() {
    private val displayIdState = mutableIntStateOf(0)
    private val sessionIdState = mutableStateOf("")
    private val pipModeState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readIntent(intent)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = GhostAccent,
                    surface = GhostInk,
                    background = GhostInk
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = GhostInk
                ) {
                    GhostPipScreen(
                        displayId = displayIdState.intValue,
                        sessionId = sessionIdState.value,
                        isInPip = pipModeState.value,
                        frameStore = GhostDisplayFrameStore.shared,
                        onPipClick = ::enterPipMode
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readIntent(intent)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipModeState.value = isInPictureInPictureMode
    }

    private fun readIntent(intent: Intent?) {
        displayIdState.intValue = intent?.getIntExtra(EXTRA_DISPLAY_ID, 0) ?: 0
        sessionIdState.value = intent?.getStringExtra(EXTRA_SESSION_ID).orEmpty()
    }

    private fun enterPipMode() {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        enterPictureInPictureMode(
            PictureInPictureParams.Builder()
                .setAspectRatio(Rational(9, 16))
                .build()
        )
    }

    companion object {
        const val EXTRA_DISPLAY_ID = "dev.droidkit.pocketharness.ghost.EXTRA_DISPLAY_ID"
        const val EXTRA_SESSION_ID = "dev.droidkit.pocketharness.ghost.EXTRA_SESSION_ID"

        @Volatile
        var onTakeOverTap: ((displayId: Int, x: Int, y: Int) -> Unit)? = null

        @Volatile
        var onTogglePauseAgent: ((sessionId: String) -> Unit)? = null

        @Volatile
        var displayInfoProvider: ((displayId: Int) -> GhostDisplayInfo?)? = null

        fun createIntent(context: Context, displayId: Int, sessionId: String): Intent =
            Intent(context, GhostPipActivity::class.java)
                .putExtra(EXTRA_DISPLAY_ID, displayId)
                .putExtra(EXTRA_SESSION_ID, sessionId)
    }
}

private val GhostInk = Color(0xFF05090F)
private val GhostPanel = Color(0xFF0D1621)
private val GhostPanelRaised = Color(0xFF172536)
private val GhostEdge = Color(0xFF263B4E)
private val GhostAccent = Color(0xFF62D8CE)
private val GhostAccentDim = Color(0xFF2D827E)
private val TakeoverAmber = Color(0xFFFFB85C)
private val GhostText = Color(0xFFE7F0F4)
private val GhostTextMuted = Color(0xFF8FA3B3)

@Composable
private fun GhostPipScreen(
    displayId: Int,
    sessionId: String,
    isInPip: Boolean,
    frameStore: GhostDisplayFrameStore,
    onPipClick: () -> Unit
) {
    val frameBytes by frameStore.frameFlow(displayId).collectAsStateWithLifecycle()
    val metadata by frameStore.metadataFlow(displayId).collectAsStateWithLifecycle()
    val decodedBitmap by produceState<ImageBitmap?>(initialValue = null, frameBytes) {
        val bytes = frameBytes
        value = if (bytes == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }
        }
    }

    val displayInfo = remember(displayId) {
        GhostPipActivity.displayInfoProvider?.invoke(displayId)
    }
    val displayWidth = decodedBitmap?.width ?: displayInfo?.width ?: 1080
    val displayHeight = decodedBitmap?.height ?: displayInfo?.height ?: 2400
    var takeOverEnabled by remember(displayId) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(GhostInk)
    ) {
        if (!isInPip) {
            GhostTopBar(
                displayId = displayId,
                live = metadata != null,
                takeOverEnabled = takeOverEnabled,
                onPipClick = onPipClick,
                onTakeOverClick = {
                    takeOverEnabled = !takeOverEnabled
                    if (sessionId.isNotBlank()) {
                        GhostPipActivity.onTogglePauseAgent?.invoke(sessionId)
                    }
                }
            )
        }

        val cornerRadius = if (isInPip) 0.dp else 18.dp
        val borderColor = if (takeOverEnabled && !isInPip) TakeoverAmber else GhostEdge
        GhostDisplayPreview(
            bitmap = decodedBitmap,
            hasFrames = metadata != null,
            takeOverEnabled = takeOverEnabled,
            displayId = displayId,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(if (isInPip) 0.dp else 12.dp)
                .clip(RoundedCornerShape(cornerRadius))
                .background(Color.Black)
                .border(1.dp, borderColor, RoundedCornerShape(cornerRadius)),
            onTap = { x, y ->
                GhostPipActivity.onTakeOverTap?.invoke(displayId, x, y)
            }
        )
    }
}

@Composable
private fun GhostTopBar(
    displayId: Int,
    live: Boolean,
    takeOverEnabled: Boolean,
    onPipClick: () -> Unit,
    onTakeOverClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(GhostPanel)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(if (live) GhostAccent else GhostAccentDim)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "GHOST DISPLAY #$displayId",
                color = GhostText,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.1.sp
            )
            Text(
                text = if (takeOverEnabled) "You control this screen" else "Agent screen live",
                color = if (takeOverEnabled) TakeoverAmber else GhostTextMuted,
                fontSize = 11.sp
            )
        }
        TextButton(
            onClick = onPipClick,
            colors = ButtonDefaults.textButtonColors(contentColor = GhostAccent)
        ) {
            Text("PiP")
        }
        Spacer(modifier = Modifier.width(4.dp))
        Button(
            onClick = onTakeOverClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (takeOverEnabled) TakeoverAmber else GhostPanelRaised,
                contentColor = if (takeOverEnabled) Color(0xFF171007) else GhostText
            )
        ) {
            Text("Take Over", fontSize = 12.sp)
        }
    }
}

@Composable
private fun GhostDisplayPreview(
    bitmap: ImageBitmap?,
    hasFrames: Boolean,
    takeOverEnabled: Boolean,
    displayId: Int,
    displayWidth: Int,
    displayHeight: Int,
    modifier: Modifier = Modifier,
    onTap: (x: Int, y: Int) -> Unit
) {
    var previewSize by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier = modifier
            .onSizeChanged { previewSize = it }
            .pointerInput(takeOverEnabled, displayId, displayWidth, displayHeight) {
                detectTapGestures { offset ->
                    if (takeOverEnabled) {
                        mapTapToDisplay(
                            offset = offset,
                            viewSize = previewSize,
                            displayWidth = displayWidth,
                            displayHeight = displayHeight
                        )?.let { mapped ->
                            onTap(mapped.first, mapped.second)
                        }
                    }
                }
            }
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "Live ghost display preview",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit
            )
        } else {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (hasFrames) GhostAccent else GhostEdge)
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "Waiting for display $displayId",
                    color = GhostText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "The agent screen appears here as soon as it renders.",
                    color = GhostTextMuted,
                    fontSize = 12.sp
                )
            }
        }
    }
}

private fun mapTapToDisplay(
    offset: Offset,
    viewSize: IntSize,
    displayWidth: Int,
    displayHeight: Int
): Pair<Int, Int>? {
    if (
        viewSize.width <= 0 ||
        viewSize.height <= 0 ||
        displayWidth <= 0 ||
        displayHeight <= 0
    ) {
        return null
    }

    val scale = minOf(
        viewSize.width.toFloat() / displayWidth.toFloat(),
        viewSize.height.toFloat() / displayHeight.toFloat()
    )
    if (scale <= 0f) return null

    val renderedWidth = displayWidth * scale
    val renderedHeight = displayHeight * scale
    val left = (viewSize.width - renderedWidth) / 2f
    val top = (viewSize.height - renderedHeight) / 2f

    if (
        offset.x < left ||
        offset.y < top ||
        offset.x >= left + renderedWidth ||
        offset.y >= top + renderedHeight
    ) {
        return null
    }

    val x = ((offset.x - left) / scale).toInt().coerceIn(0, displayWidth - 1)
    val y = ((offset.y - top) / scale).toInt().coerceIn(0, displayHeight - 1)
    return x to y
}
