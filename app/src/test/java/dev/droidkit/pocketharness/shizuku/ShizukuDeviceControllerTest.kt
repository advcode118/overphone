package dev.droidkit.pocketharness.shizuku

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import dev.droidkit.pocketharness.core.SettingNamespace
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import rikka.shizuku.Shizuku

class ShizukuDeviceControllerTest {
    @Test
    fun `injected shizuku service selects shizuku backend`() {
        val controller = ShizukuDeviceController(null, FakeShellService(), FakeShellRuntime())

        assertTrue(controller.isShizukuReady())
        assertEquals("shizuku", controller.backendMode())
    }

    @Test
    fun `input injection delegates to shizuku service with display ids`() = runTest {
        val service = FakeShellService()
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, service, runtime)

        assertTrue(controller.tap(10, 20, displayId = 3).isSuccess)
        assertTrue(controller.longPress(11, 21, durationMs = 900L, displayId = 4).isSuccess)
        assertTrue(controller.swipe(1, 2, 3, 4, durationMs = 250L, displayId = 5).isSuccess)
        assertTrue(controller.typeText("hello world", displayId = 6).isSuccess)
        assertTrue(controller.pressKey("BACK", displayId = 7).isSuccess)

        assertEquals(
            listOf(
                "tap:10:20:3",
                "longPress:11:21:900:4",
                "swipe:1:2:3:4:250:5",
                "typeText:hello world:6",
                "pressKey:BACK:7"
            ),
            service.calls
        )
        assertTrue(runtime.commands.isEmpty())
    }

    @Test
    fun `device operations delegate to shizuku service`() = runTest {
        val service = FakeShellService().apply {
            packagesOutput = "package:/data/app/example/base.apk=com.example.app"
            settingValue = "secure-value"
            screenshot = byteArrayOf(1, 2, 3, 4)
            topPackage = "com.example.top"
            commandOutput = "shell stdout"
        }
        val controller = ShizukuDeviceController(null, service, FakeShellRuntime())

        assertTrue(controller.openApp("com.example.app", displayId = 8, activityName = ".Main").isSuccess)

        val apps = controller.listApps(includeSystem = true).getOrThrow()
        assertEquals(listOf("com.example.app"), apps.map { it.packageName })

        assertEquals("secure-value", controller.getSetting(SettingNamespace.SECURE, "secure_key").getOrThrow())
        assertTrue(controller.setSetting(SettingNamespace.GLOBAL, "global_key", "new value").isSuccess)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), controller.screencap(displayId = 8).getOrThrow())
        assertEquals("com.example.top", controller.getTopPackage(displayId = 8).getOrThrow())
        assertEquals("shell stdout", controller.executeShell("echo hi").getOrThrow())

        assertEquals(
            listOf(
                "openApp:com.example.app:8:.Main",
                "listPackages:true",
                "getSetting:secure:secure_key",
                "setSetting:global:global_key:new value",
                "screencap:8",
                "getTopPackage:8",
                "exec:echo hi"
            ),
            service.calls
        )
    }

    @Test
    fun `nonzero shizuku exit codes become result failures`() = runTest {
        val service = FakeShellService().apply { exitCode = 23 }
        val controller = ShizukuDeviceController(null, service, FakeShellRuntime())

        val result = controller.tap(1, 2)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is ShellCommandException)
    }

    @Test
    fun `invalid input fails before calling injected service`() = runTest {
        val service = FakeShellService()
        val controller = ShizukuDeviceController(null, service, FakeShellRuntime())

        assertTrue(controller.typeText("bad\u0000text").isFailure)
        assertTrue(controller.pressKey("HOME;rm -rf /").isFailure)
        assertTrue(controller.tap(1, 2, displayId = -1).isFailure)
        assertTrue(service.calls.isEmpty())
    }

    @Test
    fun `fallback mode executes input commands locally`() = runTest {
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, null, runtime)

        assertFalse(controller.isShizukuReady())
        assertEquals("shell_fallback", controller.backendMode())
        assertTrue(controller.tap(10, 20, displayId = 3).isSuccess)
        assertTrue(controller.longPress(10, 20, durationMs = 700L, displayId = 3).isSuccess)
        assertTrue(controller.swipe(1, 2, 3, 4, durationMs = 250L, displayId = 0).isSuccess)
        assertTrue(controller.typeText("hello world", displayId = 3).isSuccess)
        assertTrue(controller.pressKey("HOME", displayId = 3).isSuccess)

        assertEquals(
            listOf(
                "input -d 3 tap 10 20",
                "input -d 3 swipe 10 20 10 20 700",
                "input swipe 1 2 3 4 250",
                "input -d 3 text 'hello%sworld'",
                "input -d 3 keyevent KEYCODE_HOME"
            ),
            runtime.commands
        )
    }

    @Test
    fun `fallback openApp uses local shell when no android context is available`() = runTest {
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, null, runtime)

        assertTrue(controller.openApp("com.example.app").isSuccess)
        assertTrue(controller.openApp("com.example.app", displayId = 5, activityName = ".Main").isSuccess)

        assertEquals(
            listOf(
                "monkey -p com.example.app -c android.intent.category.LAUNCHER 1",
                "am start --display 5 -n com.example.app/.Main"
            ),
            runtime.commands
        )
    }

    @Test
    fun `fallback settings screencap and top package use local shell`() = runTest {
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, null, runtime)
        val screenshot = byteArrayOf(9, 8, 7)
        val dumpsys = "mResumedActivity: ActivityRecord{111 u0 com.example.app/.MainActivity t42}"

        runtime.enqueue(ShellExecutionResult(exitCode = 0, stdout = utf8("enabled\n")))
        runtime.enqueue(ShellExecutionResult(exitCode = 0))
        runtime.enqueue(ShellExecutionResult(exitCode = 0, stdout = screenshot))
        runtime.enqueue(ShellExecutionResult(exitCode = 0, stdout = utf8(dumpsys)))

        assertEquals("enabled", controller.getSetting(SettingNamespace.SECURE, "secure_key").getOrThrow())
        assertTrue(controller.setSetting(SettingNamespace.SYSTEM, "system_key", "don't").isSuccess)
        assertArrayEquals(screenshot, controller.screencap(displayId = 4).getOrThrow())
        assertEquals("com.example.app", controller.getTopPackage(displayId = 0).getOrThrow())

        assertEquals(
            listOf(
                "settings get secure secure_key",
                "settings put system system_key 'don'\\''t'",
                "screencap -d 4 -p",
                "dumpsys activity activities"
            ),
            runtime.commands
        )
    }

    @Test
    fun `fallback settings maps android null sentinel to null`() = runTest {
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, null, runtime)
        runtime.enqueue(ShellExecutionResult(exitCode = 0, stdout = utf8("null\n")))

        val result = controller.getSetting(SettingNamespace.SYSTEM, "missing_key")

        assertTrue(result.isSuccess)
        assertNull(result.getOrThrow())
    }

    @Test
    fun `fallback package list parses apk paths and system packages`() = runTest {
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, null, runtime)
        runtime.enqueue(
            ShellExecutionResult(
                exitCode = 0,
                stdout = utf8(
                    "package:/system/app/Settings/Settings.apk=com.android.settings\n" +
                        "package:/data/app/~~abc==/com.example.app-xyz==/base.apk=com.example.app\n" +
                        "package:com.simple\n" +
                        "not a package line\n"
                )
            )
        )

        val apps = controller.listApps(includeSystem = true).getOrThrow()

        assertEquals(
            listOf("com.android.settings", "com.example.app", "com.simple"),
            apps.map { it.packageName }
        )
        assertEquals(listOf(true, false, false), apps.map { it.isSystemApp })
        assertEquals("pm list packages -f", runtime.commands.single())
    }

    @Test
    fun `fallback executeShell returns stdout and propagates failures`() = runTest {
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, null, runtime)
        runtime.enqueue(ShellExecutionResult(exitCode = 0, stdout = utf8("hello\n")))
        runtime.enqueue(ShellExecutionResult(exitCode = 2, stderr = utf8("boom")))

        assertEquals("hello\n", controller.executeShell("echo hello").getOrThrow())
        val failure = controller.executeShell("bad-command")

        assertTrue(failure.isFailure)
        val error = failure.exceptionOrNull()
        assertTrue(error is ShellCommandException)
        assertEquals(2, (error as ShellCommandException).exitCode)
        assertEquals("boom", error.stderr)
    }

    @Test
    fun `fallback validation failure does not execute local shell`() = runTest {
        val runtime = FakeShellRuntime()
        val controller = ShizukuDeviceController(null, null, runtime)

        assertTrue(controller.tap(1, 2, displayId = -1).isFailure)
        assertTrue(controller.openApp("bad;package").isFailure)
        assertTrue(controller.setSetting(SettingNamespace.SYSTEM, "bad;key", "value").isFailure)
        assertTrue(runtime.commands.isEmpty())
    }

    @Test
    fun `null service binder clears pending bind so retry is immediate`() {
        val harness = BindingHarness()

        assertTrue(harness.controller.bindIfPermitted())
        assertEquals(1, harness.bridge.bindCount)

        harness.bridge.connections.single().onServiceConnected(null, null)

        assertTrue(harness.controller.bindIfPermitted())
        assertEquals(2, harness.bridge.bindCount)
        assertEquals(1, harness.bridge.unbindCount)
    }

    @Test
    fun `linkToDeath failure clears pending bind so retry is immediate`() {
        val harness = BindingHarness()

        assertTrue(harness.controller.bindIfPermitted())
        harness.bridge.connections.single().onServiceConnected(null, FakeBinder(failLinkToDeath = true))

        assertFalse(harness.controller.isShizukuReady())
        assertTrue(harness.controller.bindIfPermitted())
        assertEquals(2, harness.bridge.bindCount)
        assertEquals(1, harness.bridge.unbindCount)
    }

    @Test
    fun `stuck pending bind retries after bind timeout`() {
        val harness = BindingHarness()

        assertTrue(harness.controller.bindIfPermitted())
        harness.nowMs = 999L
        assertTrue(harness.controller.bindIfPermitted())
        assertEquals(1, harness.bridge.bindCount)

        harness.nowMs = 1_000L
        assertTrue(harness.controller.bindIfPermitted())

        assertEquals(2, harness.bridge.bindCount)
        assertEquals(1, harness.bridge.unbindCount)
    }

    @Test
    fun `successful bind is treated as bound rather than pending after timeout`() {
        val harness = BindingHarness()

        assertTrue(harness.controller.bindIfPermitted())
        harness.bridge.connections.single().onServiceConnected(null, FakeBinder())
        assertTrue(harness.controller.isShizukuReady())

        harness.nowMs = 5_000L
        assertTrue(harness.controller.bindIfPermitted())

        assertEquals(1, harness.bridge.bindCount)
        assertEquals(0, harness.bridge.unbindCount)
    }

    @Test
    fun `service disconnect clears bound state and permits a new bind`() {
        val harness = BindingHarness()

        assertTrue(harness.controller.bindIfPermitted())
        val connection = harness.bridge.connections.single()
        connection.onServiceConnected(null, FakeBinder())
        assertTrue(harness.controller.isShizukuReady())

        connection.onServiceDisconnected(null)

        assertFalse(harness.controller.isShizukuReady())
        assertTrue(harness.controller.bindIfPermitted())
        assertEquals(2, harness.bridge.bindCount)
    }

    @Test
    fun `stale generation bind callback uses a distinct service tag and cannot remove replacement`() {
        val harness = BindingHarness()

        assertTrue(harness.controller.bindIfPermitted())
        harness.nowMs = 1_000L
        assertTrue(harness.controller.bindIfPermitted())
        assertEquals(2, harness.bridge.bindCount)
        val staleArgs = harness.bridge.boundArgs[0]
        val replacementArgs = harness.bridge.boundArgs[1]
        assertNotEquals(userServiceTag(staleArgs), userServiceTag(replacementArgs))

        harness.bridge.connections[1].onServiceConnected(null, FakeBinder())
        assertTrue(harness.controller.isShizukuReady())
        harness.bridge.connections[0].onServiceConnected(null, FakeBinder())

        assertTrue(harness.controller.isShizukuReady())
        assertEquals(2, harness.bridge.unbindCount)
        assertEquals(userServiceTag(staleArgs), userServiceTag(harness.bridge.unboundArgs.last()))
        assertNotEquals(userServiceTag(replacementArgs), userServiceTag(harness.bridge.unboundArgs.last()))
    }

    private fun utf8(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)



    private fun userServiceTag(args: Shizuku.UserServiceArgs): String {
        val field = Shizuku.UserServiceArgs::class.java.getDeclaredField("tag")
        field.isAccessible = true
        return field.get(args) as String
    }

    private class BindingHarness {
        var nowMs = 0L
        val bridge = FakeShizukuRuntimeBridge()
        val controller = ShizukuDeviceController(
            context = null,
            injectedShellService = null,
            shellRuntime = FakeShellRuntime(),
            shizukuBridge = bridge,
            timeProvider = { nowMs },
            bindTimeoutMs = 1_000L,
            userServiceComponentName = ComponentName("dev.droidkit.test", "TestShellService")
        )
    }

    private class FakeBinder(
        private val failLinkToDeath: Boolean = false
    ) : Binder() {
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (failLinkToDeath) throw RemoteException("link failed")
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = true
    }

    private class FakeShizukuRuntimeBridge : ShizukuRuntimeBridge {
        var binderAvailable = true
        var permissionGranted = true
        val connections = mutableListOf<ServiceConnection>()
        val boundArgs = mutableListOf<Shizuku.UserServiceArgs>()
        val unboundArgs = mutableListOf<Shizuku.UserServiceArgs>()
        var bindCount = 0
        var unbindCount = 0

        override fun pingBinder(): Boolean = binderAvailable

        override fun checkSelfPermission(): Int =
            if (permissionGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED

        override fun requestPermission(requestCode: Int) = Unit

        override fun addBinderReceivedListenerSticky(listener: Shizuku.OnBinderReceivedListener) = Unit

        override fun removeBinderReceivedListener(listener: Shizuku.OnBinderReceivedListener) = Unit

        override fun addBinderDeadListener(listener: Shizuku.OnBinderDeadListener) = Unit

        override fun addRequestPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) = Unit

        override fun bindUserService(args: Shizuku.UserServiceArgs, connection: ServiceConnection) {
            bindCount++
            boundArgs += args
            connections += connection
        }

        override fun unbindUserService(
            args: Shizuku.UserServiceArgs,
            connection: ServiceConnection,
            destroy: Boolean
        ) {
            unbindCount++
            unboundArgs += args
        }
    }

    private class FakeShellRuntime : ShellRuntime {
        val commands = mutableListOf<String>()
        private val queuedResults = ArrayDeque<ShellExecutionResult>()
        var defaultResult: ShellExecutionResult = ShellExecutionResult(exitCode = 0)

        fun enqueue(result: ShellExecutionResult) {
            queuedResults.addLast(result)
        }

        override fun execute(command: String, timeoutMs: Long): ShellExecutionResult {
            commands += command
            return if (queuedResults.isEmpty()) defaultResult else queuedResults.removeFirst()
        }
    }

    private class FakeShellService : IShizukuShellService {
        val calls = mutableListOf<String>()
        var exitCode = 0
        var commandOutput = ""
        var packagesOutput = ""
        var settingValue: String? = null
        var screenshot = byteArrayOf(1)
        var topPackage: String? = null
        var destroyCalled = false

        override fun asBinder(): IBinder? = null

        override fun destroy() {
            destroyCalled = true
        }

        override fun execCommand(command: String): String {
            calls += "exec:$command"
            return commandOutput
        }

        override fun tap(x: Int, y: Int, displayId: Int): Int {
            calls += "tap:$x:$y:$displayId"
            return exitCode
        }

        override fun longPress(x: Int, y: Int, durationMs: Long, displayId: Int): Int {
            calls += "longPress:$x:$y:$durationMs:$displayId"
            return exitCode
        }

        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, displayId: Int): Int {
            calls += "swipe:$x1:$y1:$x2:$y2:$durationMs:$displayId"
            return exitCode
        }

        override fun typeText(text: String, displayId: Int): Int {
            calls += "typeText:$text:$displayId"
            return exitCode
        }

        override fun pressKey(keyCodeOrName: String, displayId: Int): Int {
            calls += "pressKey:$keyCodeOrName:$displayId"
            return exitCode
        }

        override fun openApp(packageName: String, displayId: Int, activityName: String?): Int {
            calls += "openApp:$packageName:$displayId:$activityName"
            return exitCode
        }

        override fun listPackages(includeSystem: Boolean): String {
            calls += "listPackages:$includeSystem"
            return packagesOutput
        }

        override fun getSetting(namespace: String, key: String): String? {
            calls += "getSetting:$namespace:$key"
            return settingValue
        }

        override fun setSetting(namespace: String, key: String, value: String): Int {
            calls += "setSetting:$namespace:$key:$value"
            return exitCode
        }

        override fun screencap(displayId: Int): ByteArray {
            calls += "screencap:$displayId"
            return screenshot
        }

        override fun getTopPackage(displayId: Int): String? {
            calls += "getTopPackage:$displayId"
            return topPackage
        }

        override fun createGhostDisplay(name: String, width: Int, height: Int, dpi: Int): Int {
            calls += "createGhostDisplay:$name:$width:$height:$dpi"
            return 42
        }

        override fun destroyGhostDisplay(displayId: Int): Int {
            calls += "destroyGhostDisplay:$displayId"
            return 0
        }

        override fun captureGhostDisplay(displayId: Int): ByteArray {
            calls += "captureGhostDisplay:$displayId"
            return screenshot
        }
    }
}
