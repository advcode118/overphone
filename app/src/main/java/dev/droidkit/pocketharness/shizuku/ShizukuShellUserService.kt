package dev.droidkit.pocketharness.shizuku

import android.content.Context
import androidx.annotation.Keep
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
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

@Keep
class ShizukuShellUserService @Keep @JvmOverloads constructor(
    context: Context? = null
) : IShizukuShellService.Stub() {
    @Suppress("unused")
    private val appContext: Context? = context?.applicationContext ?: context
    private val runtime: ShellRuntime = ProcessShellRuntime()

    override fun destroy() {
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
