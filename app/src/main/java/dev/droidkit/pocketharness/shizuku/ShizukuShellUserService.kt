package dev.droidkit.pocketharness.shizuku

import android.content.Context
import android.content.ContextWrapper
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.annotation.Keep
import dev.droidkit.pocketharness.ghost.GhostCaptureWire
import dev.droidkit.pocketharness.ghost.GhostDisplayFlags
import dev.droidkit.pocketharness.ghost.RgbaPngEncoder
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class ShellExecutionResult(
    val exitCode: Int,
    val stdout: ByteArray = byteArrayOf(),
    val stderr: ByteArray = byteArrayOf()
) {
    val stdoutText: String
        get() = String(stdout, StandardCharsets.UTF_8)

    val stderrText: String
        get() = String(stderr, StandardCharsets.UTF_8)
}

interface ShellRuntime {
    fun execute(command: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellExecutionResult

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 10_000L
    }
}

class ProcessShellRuntime @JvmOverloads constructor(
    private val shellExecutable: String = "sh"
) : ShellRuntime {
    override fun execute(command: String, timeoutMs: Long): ShellExecutionResult {
        var process: Process? = null
        return try {
            val startedProcess = ProcessBuilder(shellExecutable, "-c", command).start()
            process = startedProcess

            val stdoutRef = AtomicReference(byteArrayOf())
            val stderrRef = AtomicReference(byteArrayOf())
            val stdoutThread = readStreamAsync(startedProcess.inputStream, stdoutRef, "droidkit-shell-stdout")
            val stderrThread = readStreamAsync(startedProcess.errorStream, stderrRef, "droidkit-shell-stderr")

            val finished = startedProcess.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            if (!finished) {
                startedProcess.destroy()
                if (!startedProcess.waitFor(300L, TimeUnit.MILLISECONDS)) {
                    startedProcess.destroyForcibly()
                    startedProcess.waitFor(500L, TimeUnit.MILLISECONDS)
                }
            }

            stdoutThread.join(1_000L)
            stderrThread.join(1_000L)

            val stderr = if (finished) {
                stderrRef.get()
            } else {
                appendTimeoutMessage(stderrRef.get(), timeoutMs)
            }

            ShellExecutionResult(
                exitCode = if (finished) startedProcess.exitValue() else -1,
                stdout = stdoutRef.get(),
                stderr = stderr
            )
        } catch (error: IOException) {
            ShellExecutionResult(
                exitCode = -1,
                stderr = (error.message ?: error.javaClass.simpleName).toByteArray(StandardCharsets.UTF_8)
            )
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            process?.destroyForcibly()
            ShellExecutionResult(
                exitCode = -1,
                stderr = (error.message ?: "Interrupted while executing shell command")
                    .toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    private fun readStreamAsync(
        stream: InputStream,
        target: AtomicReference<ByteArray>,
        threadName: String
    ): Thread {
        val thread = Thread {
            try {
                stream.use { input -> target.set(input.readBytes()) }
            } catch (_: IOException) {
                target.set(byteArrayOf())
            }
        }
        thread.name = threadName
        thread.isDaemon = true
        thread.start()
        return thread
    }

    private fun appendTimeoutMessage(stderr: ByteArray, timeoutMs: Long): ByteArray {
        val message = "Command timed out after ${timeoutMs}ms".toByteArray(StandardCharsets.UTF_8)
        if (stderr.isEmpty()) return message
        val separator = if (stderr.last() == '\n'.code.toByte()) byteArrayOf() else byteArrayOf('\n'.code.toByte())
        return stderr + separator + message
    }
}

private class ShellPackageContext(base: Context) : ContextWrapper(base) {
    override fun getPackageName(): String = SHELL_PACKAGE_NAME
    override fun getOpPackageName(): String = SHELL_PACKAGE_NAME

    companion object {
        const val SHELL_PACKAGE_NAME = "com.android.shell"
    }
}

private class ShellGhostDisplayRecord(
    val displayId: Int,
    private val width: Int,
    private val height: Int,
    private val virtualDisplay: VirtualDisplay,
    private val imageReader: ImageReader,
    private val handlerThread: HandlerThread
) {
    private val released = AtomicBoolean(false)

    // The newest frame is held (not encoded) as it arrives; encoding happens only when someone asks
    // for a screenshot. This never drops the final frame of a burst (the old throttle could leave a
    // stale picture once content stopped changing) and costs nothing while nobody is watching.
    // At most one image is held, well under the reader's maxImages.
    private var heldImage: Image? = null
    private var heldImageCapturedAtMs = 0L
    private var heldImageDirty = false
    private var cachedPng: ByteArray? = null
    private var cachedPngCapturedAtMs = 0L

    @Synchronized
    fun onImageAvailable() {
        if (released.get()) return
        val image = try {
            imageReader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return
        heldImage?.close()
        heldImage = image
        heldImageCapturedAtMs = System.currentTimeMillis()
        heldImageDirty = true
    }

    @Synchronized
    fun captureFrame(): ByteArray {
        if (released.get()) return byteArrayOf()
        val image = heldImage
        if (image != null && heldImageDirty) {
            RgbaPngEncoder.encode(image, width, height)?.let { encoded ->
                cachedPng = encoded
                cachedPngCapturedAtMs = heldImageCapturedAtMs
            }
            heldImageDirty = false
        }
        // A display that has never composed a frame (nothing launched on it yet) is blank: report
        // that honestly as a black frame instead of failing the screenshot.
        val pngBytes = cachedPng ?: RgbaPngEncoder.blank(width, height).also { blank ->
            cachedPng = blank
            cachedPngCapturedAtMs = System.currentTimeMillis()
        }
        return GhostCaptureWire.encode(pngBytes, cachedPngCapturedAtMs)
    }

    @Synchronized
    fun release() {
        if (!released.compareAndSet(false, true)) return
        runCatching { virtualDisplay.release() }
        runCatching { imageReader.setOnImageAvailableListener(null, null) }
        runCatching { heldImage?.close() }
        heldImage = null
        runCatching { imageReader.close() }
        handlerThread.quitSafely()
    }
}

@Keep
class ShizukuShellUserService @Keep @JvmOverloads constructor(
    context: Context? = null
) : IShizukuShellService.Stub() {
    @Suppress("unused")
    private val appContext: Context? = context?.applicationContext ?: context
    private val runtime: ShellRuntime = ProcessShellRuntime()
    private val ghostDisplays = ConcurrentHashMap<Int, ShellGhostDisplayRecord>()

    override fun destroy() {
        ghostDisplays.values.forEach { record -> runCatching { record.release() } }
        ghostDisplays.clear()
        System.exit(0)
    }

    override fun execCommand(command: String): String {
        val result = runtime.execute(command)
        if (result.exitCode != 0) {
            throw IllegalStateException(commandFailureMessage(command, result))
        }
        return result.stdoutText
    }

    override fun tap(x: Int, y: Int, displayId: Int): Int =
        executeForExitCode(ShellCommandBuilder.tap(x, y, displayId))

    override fun longPress(x: Int, y: Int, durationMs: Long, displayId: Int): Int =
        executeForExitCode(ShellCommandBuilder.longPress(x, y, durationMs, displayId))

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, displayId: Int): Int =
        executeForExitCode(ShellCommandBuilder.swipe(x1, y1, x2, y2, durationMs, displayId))

    override fun typeText(text: String, displayId: Int): Int =
        executeForExitCode(ShellCommandBuilder.typeText(text, displayId))

    override fun pressKey(keyCodeOrName: String, displayId: Int): Int =
        executeForExitCode(ShellCommandBuilder.pressKey(keyCodeOrName, displayId))

    override fun openApp(packageName: String, displayId: Int, activityName: String?): Int =
        executeForExitCode(ShellCommandBuilder.openApp(packageName, displayId, activityName))

    override fun listPackages(includeSystem: Boolean): String {
        val filterArg = if (includeSystem) "" else " -3"
        return execCommand("pm list packages -f$filterArg")
    }

    override fun getSetting(namespace: String, key: String): String? {
        val result = runtime.execute(ShellCommandBuilder.getSetting(namespace, key))
        if (result.exitCode != 0) return null
        val value = result.stdoutText.trimEnd('\r', '\n')
        return if (value == "null") null else value
    }

    override fun setSetting(namespace: String, key: String, value: String): Int =
        executeForExitCode(ShellCommandBuilder.setSetting(namespace, key, value))

    override fun screencap(displayId: Int): ByteArray {
        val command = ShellCommandBuilder.screencap(displayId)
        val result = runtime.execute(command)
        if (result.exitCode != 0) {
            throw IllegalStateException(commandFailureMessage(command, result))
        }
        if (result.stdout.isEmpty()) {
            throw IllegalStateException("screencap returned no image data")
        }
        return result.stdout
    }

    override fun getTopPackage(displayId: Int): String? {
        val activitiesResult = runtime.execute("dumpsys activity activities")
        if (activitiesResult.exitCode == 0) {
            ShellCommandBuilder.parseTopPackage(activitiesResult.stdoutText, displayId)?.let { return it }
        }

        val displaysResult = runtime.execute("dumpsys window displays")
        if (displaysResult.exitCode == 0) {
            return ShellCommandBuilder.parseTopPackage(displaysResult.stdoutText, displayId)
        }
        return null
    }

    override fun createGhostDisplay(name: String, width: Int, height: Int, dpi: Int): Int {
        require(width > 0 && height > 0 && dpi > 0) { "Ghost display dimensions and dpi must be positive" }
        val safeName = name.take(96).ifBlank { "droidkit-ghost" }
        var lastFailure: Exception? = null
        for (flags in listOf(
            GhostDisplayFlags.TRUSTED_INTERACTIVE,
            GhostDisplayFlags.PUBLIC_UNTRUSTED_INTERACTIVE
        )) {
            var record: ShellGhostDisplayRecord? = null
            try {
                record = createShellGhostDisplay(safeName, width, height, dpi, flags)
                val existing = ghostDisplays.putIfAbsent(record.displayId, record)
                if (existing == null) return record.displayId
                record.release()
            } catch (failure: Exception) {
                record?.release()
                lastFailure?.let(failure::addSuppressed)
                lastFailure = failure
            }
        }
        throw IllegalStateException(
            lastFailure?.message ?: "Unable to create shell-owned ghost display",
            lastFailure
        )
    }

    override fun destroyGhostDisplay(displayId: Int): Int {
        ghostDisplays.remove(displayId)?.release()
        return 0
    }

    override fun captureGhostDisplay(displayId: Int): ByteArray =
        ghostDisplays[displayId]?.captureFrame() ?: byteArrayOf()

    private fun createShellGhostDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        flags: Int
    ): ShellGhostDisplayRecord {
        val displayManager = shellDisplayContext().getSystemService(DisplayManager::class.java)
            ?: throw IllegalStateException("DisplayManager is unavailable in shell service")
        val handlerThread = HandlerThread("DroidKitGhost-$name").apply { start() }
        val handler = Handler(handlerThread.looper)
        val imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        try {
            val virtualDisplay = displayManager.createVirtualDisplay(
                name,
                width,
                height,
                dpi,
                imageReader.surface,
                flags
            ) ?: throw IllegalStateException("DisplayManager returned no virtual display")
            val displayId = virtualDisplay.display?.displayId ?: -1
            if (displayId <= 0) {
                virtualDisplay.release()
                throw IllegalStateException("Virtual display has invalid display ID $displayId")
            }
            val record = ShellGhostDisplayRecord(
                displayId = displayId,
                width = width,
                height = height,
                virtualDisplay = virtualDisplay,
                imageReader = imageReader,
                handlerThread = handlerThread
            )
            imageReader.setOnImageAvailableListener({ record.onImageAvailable() }, handler)
            return record
        } catch (throwable: Throwable) {
            runCatching { imageReader.setOnImageAvailableListener(null, null) }
            runCatching { imageReader.close() }
            handlerThread.quitSafely()
            throw throwable
        }
    }

    private fun shellDisplayContext(): Context {
        val seedContext = appContext ?: systemContext()
        val packageContext = runCatching {
            seedContext.createPackageContext(ShellPackageContext.SHELL_PACKAGE_NAME, 0)
        }.getOrDefault(seedContext)
        return ShellPackageContext(packageContext)
    }

    private fun systemContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val activityThread = activityThreadClass.getMethod("systemMain").invoke(null)
        return activityThreadClass.getMethod("getSystemContext").invoke(activityThread) as Context
    }

    private fun executeForExitCode(command: String): Int =
        runtime.execute(command).exitCode

    private fun commandFailureMessage(command: String, result: ShellExecutionResult): String {
        val stderr = result.stderrText.trim().take(500)
        return if (stderr.isEmpty()) {
            "Command exited with code ${result.exitCode}: $command"
        } else {
            "Command exited with code ${result.exitCode}: $command: $stderr"
        }
    }
}
