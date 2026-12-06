package dev.droidkit.pocketharness.shizuku

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import dev.droidkit.pocketharness.BuildConfig
import dev.droidkit.pocketharness.core.AppInfo
import dev.droidkit.pocketharness.core.DeviceController
import dev.droidkit.pocketharness.core.SettingNamespace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class ShellCommandException(
    message: String,
    val exitCode: Int? = null,
    val stderr: String? = null,
    cause: Throwable? = null
) : Exception(message, cause)

class ShizukuDeviceController @JvmOverloads constructor(
    private val context: Context? = null,
    injectedShellService: IShizukuShellService? = null,
    private val shellRuntime: ShellRuntime = ProcessShellRuntime(),
    private val shizukuBridge: ShizukuRuntimeBridge = AndroidShizukuRuntimeBridge,
    private val timeProvider: () -> Long = { System.currentTimeMillis() },
    private val bindTimeoutMs: Long = DEFAULT_BIND_TIMEOUT_MS,
    private val userServiceComponentName: ComponentName? = null
) : DeviceController {
    private class UserServiceBinding(
        val args: Shizuku.UserServiceArgs,
        val connection: ServiceConnection,
        val startedAtMs: Long,
        val generation: Long,
        var releaseAttempted: Boolean = false
    )

    @Volatile
    private var shellService: IShizukuShellService? = injectedShellService

    @Volatile
    private var activeUserServiceBinding: UserServiceBinding? = null

    @Volatile
    private var boundBinder: IBinder? = null

    @Volatile
    private var binderDeathRecipient: IBinder.DeathRecipient? = null

    @Volatile
    private var binderDeathListenerRegistered = false

    @Volatile
    private var binderReceivedListenerRegistered = false

    private val serviceLock = Any()
    private var bindGeneration = 0L

    init {
        require(bindTimeoutMs > 0L) { "bindTimeoutMs must be positive" }
    }

    private val shizukuBinderReceivedListener = object : Shizuku.OnBinderReceivedListener {
        override fun onBinderReceived() {
            bindIfPermitted()
        }
    }

    private val shizukuBinderDeadListener = object : Shizuku.OnBinderDeadListener {
        override fun onBinderDead() {
            synchronized(serviceLock) {
                activeUserServiceBinding?.let { binding ->
                    activeUserServiceBinding = null
                    releaseBindingLocked(binding)
                }
                clearBoundService()
            }
        }
    }

    private val shizukuPermissionResultListener = object : Shizuku.OnRequestPermissionResultListener {
        override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindIfPermitted()
            }
        }
    }

    @Volatile
    private var permissionResultListenerRegistered = false

    private inner class ShellServiceConnection(
        private val generation: Long,
        private val args: Shizuku.UserServiceArgs
    ) : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            synchronized(serviceLock) {
                val binding = activeUserServiceBinding
                if (binding?.generation != generation || binding.connection !== this) {
                    unbindOrphanedConnectionLocked(args, this)
                    return
                }

                if (service == null) {
                    failUserServiceBindingLocked(binding)
                    return
                }

                val shellServiceProxy = try {
                    IShizukuShellService.Stub.asInterface(service)
                } catch (_: Exception) {
                    null
                }
                if (shellServiceProxy == null) {
                    failUserServiceBindingLocked(binding)
                    return
                }

                clearBoundService()
                val recipient = object : IBinder.DeathRecipient {
                    override fun binderDied() {
                        onUserServiceBinderDied(generation)
                    }
                }

                try {
                    service.linkToDeath(recipient, 0)
                    boundBinder = service
                    binderDeathRecipient = recipient
                    shellService = shellServiceProxy
                } catch (_: Exception) {
                    failUserServiceBindingLocked(binding)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(serviceLock) {
                val binding = activeUserServiceBinding
                if (binding?.generation != generation || binding.connection !== this) {
                    unbindOrphanedConnectionLocked(args, this)
                    return
                }
                activeUserServiceBinding = null
                clearBoundService()
                releaseBindingLocked(binding)
            }
        }
    }

    override fun isShizukuReady(): Boolean = shellService != null

    fun shellServiceOrNull(): IShizukuShellService? = shellService

    fun awaitShellService(timeoutMs: Long = 1_500L): IShizukuShellService? {
        shellService?.let { return it }
        if (!bindIfPermitted()) return null
        val deadlineMs = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        while (System.nanoTime() < deadlineMs) {
            shellService?.let { return it }
            bindIfPermitted()
            try {
                Thread.sleep(25L)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return shellService
    }

    override fun backendMode(): String = if (shellService != null) "shizuku" else "shell_fallback"

    fun bindWhenShizukuAvailable(): Boolean {
        if (context == null && userServiceComponentName == null) return false
        registerBinderReceivedListener()
        return bindIfPermitted()
    }

    fun bindIfPermitted(): Boolean = synchronized(serviceLock) {
        if (shellService != null) return@synchronized true

        activeUserServiceBinding?.let { pendingBinding ->
            val elapsedMs = timeProvider() - pendingBinding.startedAtMs
            if (elapsedMs >= 0L && elapsedMs < bindTimeoutMs) {
                return@synchronized true
            }
            activeUserServiceBinding = null
            releaseBindingLocked(pendingBinding)
        }

        val componentName = userServiceComponentName ?: run {
            val appContext = context ?: return@synchronized false
            ComponentName(appContext, ShizukuShellUserService::class.java)
        }
        if (!isShizukuBinderAvailable() || !hasShizukuPermission()) return@synchronized false

        val generation = ++bindGeneration
        return@synchronized try {
            registerBinderDeathListener()
            val args = Shizuku.UserServiceArgs(componentName)
                .daemon(false)
                .processNameSuffix("shizuku_shell")
                .tag("droidkit-shell-g$generation")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
            val connection = ShellServiceConnection(generation, args)
            val binding = UserServiceBinding(
                args = args,
                connection = connection,
                startedAtMs = timeProvider(),
                generation = generation
            )
            activeUserServiceBinding = binding
            shizukuBridge.bindUserService(args, connection)
            true
        } catch (_: Exception) {
            activeUserServiceBinding?.let { binding ->
                if (binding.generation == generation) {
                    activeUserServiceBinding = null
                    releaseBindingLocked(binding)
                }
            }
            false
        }
    }

    fun requestPermission(requestCode: Int = DEFAULT_PERMISSION_REQUEST_CODE): Boolean {
        if (!isShizukuBinderAvailable()) return false
        if (hasShizukuPermission()) return true
        return try {
            shizukuBridge.requestPermission(requestCode)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Requests Shizuku authorization and binds only after Shizuku's permission-result
     * callback confirms that DroidKit is present in Shizuku's own allow list.
     */
    fun requestPermissionAndBind(requestCode: Int = DEFAULT_PERMISSION_REQUEST_CODE): Boolean {
        if (!isShizukuBinderAvailable()) return false
        if (hasShizukuPermission()) return bindIfPermitted()
        return try {
            if (!permissionResultListenerRegistered) {
                shizukuBridge.addRequestPermissionResultListener(shizukuPermissionResultListener)
                permissionResultListenerRegistered = true
            }
            shizukuBridge.requestPermission(requestCode)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun unbind() = synchronized(serviceLock) {
        if (binderReceivedListenerRegistered) {
            try {
                shizukuBridge.removeBinderReceivedListener(shizukuBinderReceivedListener)
            } catch (_: Throwable) {
            }
            binderReceivedListenerRegistered = false
        }
        activeUserServiceBinding?.let { binding ->
            activeUserServiceBinding = null
            releaseBindingLocked(binding)
        }
        clearBoundService()
    }

    private fun failUserServiceBindingLocked(binding: UserServiceBinding) {
        if (activeUserServiceBinding === binding) {
            activeUserServiceBinding = null
        }
        clearBoundService()
        releaseBindingLocked(binding)
    }

    private fun onUserServiceBinderDied(generation: Long) {
        synchronized(serviceLock) {
            val binding = activeUserServiceBinding
            if (binding?.generation == generation) {
                activeUserServiceBinding = null
                clearBoundService()
                releaseBindingLocked(binding)
            }
        }
    }

    private fun releaseBindingLocked(binding: UserServiceBinding) {
        if (binding.releaseAttempted) return
        binding.releaseAttempted = true
        try {
            shizukuBridge.unbindUserService(binding.args, binding.connection, true)
        } catch (_: Exception) {
        }
    }

    private fun unbindOrphanedConnectionLocked(
        args: Shizuku.UserServiceArgs,
        connection: ServiceConnection
    ) {
        try {
            shizukuBridge.unbindUserService(args, connection, true)
        } catch (_: Exception) {
        }
    }

    override suspend fun tap(x: Int, y: Int, displayId: Int): Result<Unit> =
        executeUnitCommand(
            commandBuilder = { ShellCommandBuilder.tap(x, y, displayId) },
            serviceCall = { service -> service.tap(x, y, displayId) }
        )

    override suspend fun longPress(x: Int, y: Int, durationMs: Long, displayId: Int): Result<Unit> =
        executeUnitCommand(
            commandBuilder = { ShellCommandBuilder.longPress(x, y, durationMs, displayId) },
            serviceCall = { service -> service.longPress(x, y, durationMs, displayId) }
        )

    override suspend fun swipe(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        displayId: Int
    ): Result<Unit> =
        executeUnitCommand(
            commandBuilder = { ShellCommandBuilder.swipe(x1, y1, x2, y2, durationMs, displayId) },
            serviceCall = { service -> service.swipe(x1, y1, x2, y2, durationMs, displayId) }
        )

    override suspend fun typeText(text: String, displayId: Int): Result<Unit> =
        executeUnitCommand(
            commandBuilder = { ShellCommandBuilder.typeText(text, displayId) },
            serviceCall = { service -> service.typeText(text, displayId) }
        )

    override suspend fun pressKey(keyCodeOrName: String, displayId: Int): Result<Unit> =
        executeUnitCommand(
            commandBuilder = { ShellCommandBuilder.pressKey(keyCodeOrName, displayId) },
            serviceCall = { service -> service.pressKey(keyCodeOrName, displayId) }
        )

    override suspend fun openApp(packageName: String, displayId: Int, activityName: String?): Result<Unit> =
        withContext(Dispatchers.IO) {
            resultOf {
                val shellCommand = ShellCommandBuilder.openApp(packageName, displayId, activityName)
                val service = shellService
                if (service != null) {
                    ensureExitZero(
                        exitCode = service.openApp(packageName, displayId, activityName),
                        action = "open app $packageName",
                        stderr = null
                    )
                } else {
                    openAppFallback(packageName, displayId, activityName, shellCommand)
                }
            }
        }

    override suspend fun listApps(includeSystem: Boolean): Result<List<AppInfo>> =
        withContext(Dispatchers.IO) {
            resultOf {
                val service = shellService
                if (service != null) {
                    parsePackageList(service.listPackages(includeSystem))
                } else {
                    listAppsFallback(includeSystem)
                }
            }
        }

    override suspend fun getSetting(namespace: SettingNamespace, key: String): Result<String?> =
        withContext(Dispatchers.IO) {
            resultOf<String?> {
                ShellCommandBuilder.getSetting(namespace, key)
                val service = shellService
                if (service != null) {
                    normalizeMissingSettingValue(service.getSetting(namespace.cliName(), key))
                } else {
                    getSettingFallback(namespace, key)
                }
            }
        }

    override suspend fun setSetting(namespace: SettingNamespace, key: String, value: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            resultOf {
                val shellCommand = ShellCommandBuilder.setSetting(namespace, key, value)
                val service = shellService
                if (service != null) {
                    ensureExitZero(
                        exitCode = service.setSetting(namespace.cliName(), key, value),
                        action = "set setting ${namespace.cliName()}.$key",
                        stderr = null
                    )
                } else {
                    setSettingFallback(namespace, key, value, shellCommand)
                }
            }
        }

    override suspend fun screencap(displayId: Int): Result<ByteArray> =
        withContext(Dispatchers.IO) {
            resultOf {
                val shellCommand = ShellCommandBuilder.screencap(displayId)
                val service = shellService
                val bytes = if (service != null) {
                    service.screencap(displayId)
                } else {
                    val result = shellRuntime.execute(shellCommand)
                    ensureExitZero(result.exitCode, "capture screen", result.stderrText)
                    result.stdout
                }
                if (bytes == null || bytes.isEmpty()) {
                    throw ShellCommandException("Screen capture returned no image data")
                }
                bytes
            }
        }

    override suspend fun getTopPackage(displayId: Int): Result<String?> =
        withContext(Dispatchers.IO) {
            resultOf<String?> {
                if (displayId < 0) throw IllegalArgumentException("displayId must be non-negative")
                val service = shellService
                if (service != null) {
                    service.getTopPackage(displayId)?.takeIf { it.isNotBlank() }
                } else {
                    getTopPackageFallback(displayId)
                }
            }
        }

    override suspend fun executeShell(command: String): Result<String> =
        withContext(Dispatchers.IO) {
            resultOf {
                val service = shellService
                if (service != null) {
                    service.execCommand(command)
                } else {
                    val result = shellRuntime.execute(command)
                    ensureExitZero(result.exitCode, command, result.stderrText)
                    result.stdoutText
                }
            }
        }

    private suspend fun executeUnitCommand(
        commandBuilder: () -> String,
        serviceCall: (IShizukuShellService) -> Int
    ): Result<Unit> = withContext(Dispatchers.IO) {
        resultOf {
            val shellCommand = commandBuilder()
            val service = shellService
            if (service != null) {
                ensureExitZero(serviceCall(service), shellCommand, null)
            } else {
                val result = shellRuntime.execute(shellCommand)
                ensureExitZero(result.exitCode, shellCommand, result.stderrText)
            }
        }
    }

    private fun ensureExitZero(exitCode: Int, action: String, stderr: String?) {
        if (exitCode == 0) return
        val cleanStderr = stderr?.trim().orEmpty()
        val message = if (cleanStderr.isEmpty()) {
            "$action failed with exit code $exitCode"
        } else {
            "$action failed with exit code $exitCode: ${cleanStderr.take(500)}"
        }
        throw ShellCommandException(message, exitCode = exitCode, stderr = cleanStderr.ifEmpty { null })
    }

    private fun openAppFallback(
        packageName: String,
        displayId: Int,
        activityName: String?,
        shellCommand: String
    ) {
        var packageManagerError: Throwable? = null
        val appContext = context
        if (appContext != null) {
            try {
                openAppWithPackageManager(appContext, packageName, displayId, activityName)
                return
            } catch (error: Exception) {
                packageManagerError = error
            }
        }

        val result = shellRuntime.execute(shellCommand)
        if (result.exitCode != 0) {
            val stderr = result.stderrText.trim().ifEmpty { null }
            throw ShellCommandException(
                "open app $packageName failed with exit code ${result.exitCode}",
                exitCode = result.exitCode,
                stderr = stderr,
                cause = packageManagerError
            )
        }
    }

    private fun openAppWithPackageManager(
        appContext: Context,
        packageName: String,
        displayId: Int,
        activityName: String?
    ) {
        val packageManager = appContext.packageManager
        val launchIntent = if (activityName == null) {
            packageManager.getLaunchIntentForPackage(packageName)
                ?: throw IllegalStateException("No launcher activity found for $packageName")
        } else {
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
                .setComponent(ComponentName(packageName, resolveActivityClassName(packageName, activityName)))
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        if (displayId > 0) {
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            appContext.startActivity(launchIntent, options.toBundle())
        } else {
            appContext.startActivity(launchIntent)
        }
    }

    private fun resolveActivityClassName(packageName: String, activityName: String): String {
        val activityPart = activityName.substringAfter('/', activityName)
        return when {
            activityPart.startsWith(".") -> packageName + activityPart
            activityPart.contains('.') -> activityPart
            else -> "$packageName.$activityPart"
        }
    }

    private fun listAppsFallback(includeSystem: Boolean): List<AppInfo> {
        var packageManagerError: Throwable? = null
        val appContext = context
        if (appContext != null) {
            try {
                return listAppsWithPackageManager(appContext, includeSystem)
            } catch (error: Exception) {
                packageManagerError = error
            }
        }

        val filterArg = if (includeSystem) "" else " -3"
        val command = "pm list packages -f$filterArg"
        val result = shellRuntime.execute(command)
        if (result.exitCode != 0) {
            val stderr = result.stderrText.trim().ifEmpty { null }
            throw ShellCommandException(
                "List packages failed with exit code ${result.exitCode}",
                exitCode = result.exitCode,
                stderr = stderr,
                cause = packageManagerError
            )
        }
        return parsePackageList(result.stdoutText)
    }

    private fun listAppsWithPackageManager(appContext: Context, includeSystem: Boolean): List<AppInfo> {
        val packageManager = appContext.packageManager
        val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstalledPackages(0)
        }

        return packages.mapNotNull { packageInfo ->
            val applicationInfo = packageInfo.applicationInfo ?: return@mapNotNull null
            val packageName = packageInfo.packageName
            val isSystemApp = applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
            if (!includeSystem && isSystemApp) return@mapNotNull null

            AppInfo(
                packageName = packageName,
                label = applicationInfo.loadLabel(packageManager).toString(),
                versionName = packageInfo.versionName,
                isSystemApp = isSystemApp,
                launchable = packageManager.getLaunchIntentForPackage(packageName) != null
            )
        }
    }

    private fun parsePackageList(rawOutput: String): List<AppInfo> {
        val packageRegex = Regex("^[a-zA-Z0-9._]+$")
        return rawOutput.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:") }
            .mapNotNull { entry ->
                val packageName = entry.substringAfterLast('=').trim()
                if (!packageRegex.matches(packageName)) return@mapNotNull null
                val apkPath = entry.substringBeforeLast('=', "").takeIf { entry.contains('=') }
                val isSystemApp = apkPath?.let { path ->
                    path.startsWith("/system/") ||
                        path.startsWith("/product/") ||
                        path.startsWith("/vendor/") ||
                        path.startsWith("/apex/")
                } == true
                packageName to isSystemApp
            }
            .distinctBy { it.first }
            .map { (packageName, isSystemApp) ->
                AppInfo(
                    packageName = packageName,
                    label = packageName,
                    versionName = null,
                    isSystemApp = isSystemApp,
                    launchable = true
                )
            }
            .toList()
    }

    private fun getSettingFallback(namespace: SettingNamespace, key: String): String? {
        val appContext = context
        if (appContext != null) {
            try {
                return readSettingWithFrameworkApi(appContext, namespace, key)
            } catch (_: Exception) {
            }
        }

        val result = shellRuntime.execute(ShellCommandBuilder.getSetting(namespace, key))
        ensureExitZero(result.exitCode, "get setting ${namespace.cliName()}.$key", result.stderrText)
        return normalizeMissingSettingValue(result.stdoutText.trimEnd('\r', '\n'))
    }

    private fun readSettingWithFrameworkApi(
        appContext: Context,
        namespace: SettingNamespace,
        key: String
    ): String? = when (namespace) {
        SettingNamespace.SYSTEM -> Settings.System.getString(appContext.contentResolver, key)
        SettingNamespace.SECURE -> Settings.Secure.getString(appContext.contentResolver, key)
        SettingNamespace.GLOBAL -> Settings.Global.getString(appContext.contentResolver, key)
    }

    private fun setSettingFallback(
        namespace: SettingNamespace,
        key: String,
        value: String,
        shellCommand: String
    ) {
        var frameworkError: Throwable? = null
        val appContext = context
        if (appContext != null) {
            try {
                if (writeSettingWithFrameworkApi(appContext, namespace, key, value)) return
                frameworkError = SecurityException("Android settings provider rejected the write")
            } catch (error: Exception) {
                frameworkError = error
            }
        }

        val result = shellRuntime.execute(shellCommand)
        if (result.exitCode != 0) {
            val stderr = result.stderrText.trim().ifEmpty { null }
            throw ShellCommandException(
                "set setting ${namespace.cliName()}.$key failed with exit code ${result.exitCode}",
                exitCode = result.exitCode,
                stderr = stderr,
                cause = frameworkError
            )
        }
    }

    private fun writeSettingWithFrameworkApi(
        appContext: Context,
        namespace: SettingNamespace,
        key: String,
        value: String
    ): Boolean = when (namespace) {
        SettingNamespace.SYSTEM -> Settings.System.putString(appContext.contentResolver, key, value)
        SettingNamespace.SECURE -> Settings.Secure.putString(appContext.contentResolver, key, value)
        SettingNamespace.GLOBAL -> Settings.Global.putString(appContext.contentResolver, key, value)
    }

    private fun normalizeMissingSettingValue(value: String?): String? =
        if (value == "null") null else value

    private fun getTopPackageFallback(displayId: Int): String? {
        executeLocalTextOrNull("dumpsys activity activities")?.let { output ->
            ShellCommandBuilder.parseTopPackage(output, displayId)?.let { return it }
        }
        executeLocalTextOrNull("dumpsys window displays")?.let { output ->
            return ShellCommandBuilder.parseTopPackage(output, displayId)
        }
        return null
    }

    private fun executeLocalTextOrNull(command: String): String? = try {
        val result = shellRuntime.execute(command)
        if (result.exitCode == 0) result.stdoutText else null
    } catch (_: Exception) {
        null
    }

    private fun clearBoundService() {
        val binder = boundBinder
        val recipient = binderDeathRecipient
        if (binder != null && recipient != null) {
            try {
                binder.unlinkToDeath(recipient, 0)
            } catch (_: Exception) {
            }
        }
        boundBinder = null
        binderDeathRecipient = null
        shellService = null
    }

    private fun registerBinderReceivedListener() {
        if (binderReceivedListenerRegistered) return
        try {
            shizukuBridge.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            binderReceivedListenerRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun registerBinderDeathListener() {
        if (binderDeathListenerRegistered) return
        try {
            shizukuBridge.addBinderDeadListener(shizukuBinderDeadListener)
            binderDeathListenerRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun isShizukuBinderAvailable(): Boolean = try {
        shizukuBridge.pingBinder()
    } catch (_: Throwable) {
        false
    }

    private fun hasShizukuPermission(): Boolean = try {
        shizukuBridge.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private inline fun <T> resultOf(block: () -> T): Result<T> {
        return try {
            Result.success(block())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    companion object {
        const val DEFAULT_PERMISSION_REQUEST_CODE: Int = 10_037
        const val DEFAULT_BIND_TIMEOUT_MS: Long = 4_000L
    }
}
