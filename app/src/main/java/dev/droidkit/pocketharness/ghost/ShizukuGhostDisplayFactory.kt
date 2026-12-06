package dev.droidkit.pocketharness.ghost

import dev.droidkit.pocketharness.core.CapturedDisplayFrame
import dev.droidkit.pocketharness.shizuku.IShizukuShellService
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ShizukuGhostDisplayFactory(
    private val shellServiceProvider: () -> IShizukuShellService?,
    private val fallbackFactory: VirtualDisplayFactory,
    private val framePollIntervalMs: Long = 350L
) : VirtualDisplayFactory {
    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        frameCallback: GhostDisplayFrameCallback
    ): VirtualDisplayHandle {
        val service = shellServiceProvider()
        if (service != null) {
            try {
                val displayId = service.createGhostDisplay(name, width, height, dpi)
                if (displayId > 0) {
                    return ShizukuVirtualDisplayHandle(
                        displayId = displayId,
                        service = service,
                        frameCallback = frameCallback,
                        framePollIntervalMs = framePollIntervalMs
                    )
                }
            } catch (_: Exception) {
            }
        }
        return fallbackFactory.createVirtualDisplay(name, width, height, dpi, frameCallback)
    }
}

private class ShizukuVirtualDisplayHandle(
    override val displayId: Int,
    private val service: IShizukuShellService,
    frameCallback: GhostDisplayFrameCallback,
    framePollIntervalMs: Long
) : VirtualDisplayHandle {
    private val released = AtomicBoolean(false)
    @Volatile
    private var lastFrame: CapturedDisplayFrame? = null

    private val poller = thread(
        name = "GhostDisplayPoll-$displayId",
        isDaemon = true,
        start = true
    ) {
        while (!released.get()) {
            val frame = captureServiceFrame()
            if (frame != null && frame != lastFrame) {
                lastFrame = frame
                frameCallback.onFrame(displayId, frame.pngBytes, frame.capturedAtMs)
            }
            try {
                Thread.sleep(framePollIntervalMs.coerceAtLeast(100L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@thread
            }
        }
    }

    override fun attachPreviewSurface(surface: Any?) = Unit

    override fun captureFrame(): CapturedDisplayFrame? = captureServiceFrame()

    private fun captureServiceFrame(): CapturedDisplayFrame? {
        val envelope = runCatching { service.captureGhostDisplay(displayId) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return GhostCaptureWire.decode(envelope)
            ?.takeIf { it.pngBytes.isNotEmpty() }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { service.destroyGhostDisplay(displayId) }
        runCatching { poller.join(250L) }
    }
}
