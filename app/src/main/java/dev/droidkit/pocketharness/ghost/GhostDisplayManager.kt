package dev.droidkit.pocketharness.ghost

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import dev.droidkit.pocketharness.core.CapturedDisplayFrame
import dev.droidkit.pocketharness.core.GhostDisplayController
import dev.droidkit.pocketharness.core.GhostDisplayInfo
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

fun interface GhostDisplayFrameCallback {
    fun onFrame(displayId: Int, pngBytes: ByteArray, capturedAtMs: Long)
}

interface VirtualDisplayHandle {
    val displayId: Int
    fun attachPreviewSurface(surface: Any?)
    fun captureFrame(): CapturedDisplayFrame? = null
    fun release()
}

interface VirtualDisplayFactory {
    fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        frameCallback: GhostDisplayFrameCallback
    ): VirtualDisplayHandle
}

class AndroidVirtualDisplayFactory(
    private val context: Context
) : VirtualDisplayFactory {
    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        frameCallback: GhostDisplayFrameCallback
    ): VirtualDisplayHandle {
        val displayManager = context.getSystemService(DisplayManager::class.java)
            ?: throw IllegalStateException("DisplayManager is unavailable")
        val handlerThread = HandlerThread("GhostDisplayFrames-$name").apply { start() }
        val handler = Handler(handlerThread.looper)
        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

        fun publishLatestImage(reader: ImageReader, targetDisplayId: Int) {
            val image = try {
                reader.acquireLatestImage()
            } catch (_: IllegalStateException) {
                null
            } ?: return
            val capturedAtMs = System.currentTimeMillis()
            try {
                RgbaPngEncoder.encode(image, width, height)?.let { pngBytes ->
                    frameCallback.onFrame(targetDisplayId, pngBytes, capturedAtMs)
                }
            } finally {
                image.close()
            }
        }

        try {
            val surface = imageReader.surface
            val flagSets = listOf(
                GhostDisplayFlags.TRUSTED_INTERACTIVE,
                GhostDisplayFlags.PUBLIC_UNTRUSTED_INTERACTIVE,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            )
            var virtualDisplay: VirtualDisplay? = null
            var lastFailure: Exception? = null
            for (flags in flagSets) {
                try {
                    virtualDisplay = displayManager.createVirtualDisplay(
                        name,
                        width,
                        height,
                        dpi,
                        surface,
                        flags
                    )
                    if (virtualDisplay != null) break
                } catch (failure: SecurityException) {
                    lastFailure?.let(failure::addSuppressed)
                    lastFailure = failure
                }
            }
            val createdDisplay = virtualDisplay
                ?: throw (lastFailure ?: IllegalStateException("DisplayManager returned no virtual display"))

            val displayId = createdDisplay.display?.displayId ?: -1
            if (displayId <= 0) {
                createdDisplay.release()
                throw IllegalStateException("Virtual display has invalid display ID $displayId")
            }
            imageReader.setOnImageAvailableListener({ reader ->
                publishLatestImage(reader, displayId)
            }, handler)
            handler.post { publishLatestImage(imageReader, displayId) }

            return AndroidVirtualDisplayHandle(
                displayId = displayId,
                virtualDisplay = createdDisplay,
                imageReader = imageReader,
                handlerThread = handlerThread
            )
        } catch (throwable: Throwable) {
            imageReader.setOnImageAvailableListener(null, null)
            imageReader.close()
            handlerThread.quitSafely()
            throw throwable
        }
    }
}

private class AndroidVirtualDisplayHandle(
    override val displayId: Int,
    private val virtualDisplay: VirtualDisplay,
    private val imageReader: ImageReader,
    private val handlerThread: HandlerThread
) : VirtualDisplayHandle {
    private val released = AtomicBoolean(false)

    override fun attachPreviewSurface(surface: Any?) {
        if (released.get()) return
        when (surface) {
            null -> virtualDisplay.setSurface(imageReader.surface)
            is Surface -> virtualDisplay.setSurface(surface)
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { virtualDisplay.release() }
        runCatching { imageReader.setOnImageAvailableListener(null, null) }
        runCatching { imageReader.close() }
        handlerThread.quitSafely()
    }
}

class GhostDisplayManager(
    private val virtualDisplayFactory: VirtualDisplayFactory,
    private val frameStore: GhostDisplayFrameStore = GhostDisplayFrameStore.shared,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }
) : GhostDisplayController {
    constructor(context: Context) : this(AndroidVirtualDisplayFactory(context))

    private class DisplayRecord(
        var info: GhostDisplayInfo,
        val handle: VirtualDisplayHandle?
    )

    private val lock = Any()
    private val recordsBySession = mutableMapOf<String, DisplayRecord>()
    private val virtualDisplayIds = mutableMapOf<Int, String>()
    private val _displays = MutableStateFlow<List<GhostDisplayInfo>>(emptyList())

    override val displays: StateFlow<List<GhostDisplayInfo>> = _displays.asStateFlow()

    override fun isGhostModeSupported(): Boolean = sdkIntProvider() >= 34

    override fun createDisplayForSession(
        sessionId: String,
        width: Int,
        height: Int,
        dpi: Int,
        name: String?
    ): GhostDisplayInfo = synchronized(lock) {
        recordsBySession[sessionId]?.let { return@synchronized it.info }

        if (!isGhostModeSupported()) {
            return@synchronized registerFallbackLocked(sessionId, width, height, dpi)
        }

        val displayName = name?.takeIf { it.isNotBlank() } ?: "ghost-$sessionId"
        try {
            val handle = virtualDisplayFactory.createVirtualDisplay(
                name = displayName,
                width = width,
                height = height,
                dpi = dpi,
                frameCallback = GhostDisplayFrameCallback { displayId, pngBytes, capturedAtMs ->
                    frameStore.putFrame(displayId, pngBytes, capturedAtMs)
                }
            )
            if (handle.displayId <= 0 || virtualDisplayIds.containsKey(handle.displayId)) {
                handle.release()
                throw IllegalStateException("Virtual display allocation returned unusable display ID ${handle.displayId}")
            }

            val info = GhostDisplayInfo(
                displayId = handle.displayId,
                sessionId = sessionId,
                name = displayName,
                width = width,
                height = height,
                dpi = dpi,
                isVirtual = true,
                isFallbackMainDisplay = false
            )
            recordsBySession[sessionId] = DisplayRecord(info, handle)
            virtualDisplayIds[handle.displayId] = sessionId
            refreshDisplaysLocked()
            info
        } catch (failure: Exception) {
            throw failure
        }
    }

    override fun getDisplay(displayId: Int): GhostDisplayInfo? = synchronized(lock) {
        recordForDisplayLocked(displayId)?.info
    }

    override fun getDisplayForSession(sessionId: String): GhostDisplayInfo? = synchronized(lock) {
        recordsBySession[sessionId]?.info
    }

    override fun destroyDisplay(displayId: Int) {
        val handles = mutableListOf<VirtualDisplayHandle>()
        synchronized(lock) {
            if (displayId == 0) {
                val sessionIds = recordsBySession
                    .filterValues { it.info.displayId == 0 }
                    .keys
                    .toList()
                sessionIds.forEach { sessionId ->
                    recordsBySession.remove(sessionId)?.handle?.let(handles::add)
                }
            } else {
                virtualDisplayIds.remove(displayId)?.let { sessionId ->
                    recordsBySession.remove(sessionId)?.handle?.let(handles::add)
                }
            }
            refreshDisplaysLocked()
        }
        handles.forEach { handle -> runCatching { handle.release() } }
        frameStore.clear(displayId)
    }

    override fun destroyDisplayForSession(sessionId: String) {
        val removed = synchronized(lock) {
            val record = recordsBySession.remove(sessionId)
            if (record != null && record.info.isVirtual) {
                virtualDisplayIds.remove(record.info.displayId)
            }
            refreshDisplaysLocked()
            record
        } ?: return

        removed.handle?.let { handle -> runCatching { handle.release() } }
        frameStore.clear(removed.info.displayId)
    }

    override fun captureFrame(displayId: Int): CapturedDisplayFrame? {
        val handle = synchronized(lock) { recordForDisplayLocked(displayId)?.handle }
        val directFrame = handle?.captureFrame()
        if (directFrame != null) {
            frameStore.putFrame(displayId, directFrame.pngBytes, directFrame.capturedAtMs)
            return directFrame
        }
        return frameStore.latestCapturedFrame(displayId)
    }

    override fun captureFrameTimestampMs(displayId: Int): Long? =
        frameStore.metadata(displayId)?.timestampMs

    override fun updateActivePackage(displayId: Int, packageName: String?) {
        synchronized(lock) {
            var changed = false
            recordsBySession.values.forEach { record ->
                if (record.info.displayId == displayId) {
                    record.info = record.info.copy(activePackage = packageName)
                    changed = true
                }
            }
            if (changed) refreshDisplaysLocked()
        }
    }

    override fun attachPreviewSurface(displayId: Int, surface: Any?) {
        synchronized(lock) {
            recordForDisplayLocked(displayId)?.handle?.attachPreviewSurface(surface)
        }
    }

    private fun registerFallbackLocked(
        sessionId: String,
        width: Int,
        height: Int,
        dpi: Int
    ): GhostDisplayInfo {
        val info = GhostDisplayInfo(
            displayId = 0,
            sessionId = sessionId,
            name = "main-display",
            width = width,
            height = height,
            dpi = dpi,
            isVirtual = false,
            isFallbackMainDisplay = true
        )
        recordsBySession[sessionId] = DisplayRecord(info, handle = null)
        refreshDisplaysLocked()
        return info
    }

    private fun recordForDisplayLocked(displayId: Int): DisplayRecord? {
        val sessionId = virtualDisplayIds[displayId]
            ?: recordsBySession.entries.firstOrNull { it.value.info.displayId == displayId }?.key
        return sessionId?.let(recordsBySession::get)
    }

    private fun refreshDisplaysLocked() {
        _displays.value = recordsBySession.values.map { it.info }
    }
}
