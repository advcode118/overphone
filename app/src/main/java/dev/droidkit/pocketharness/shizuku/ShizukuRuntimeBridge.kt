package dev.droidkit.pocketharness.shizuku

import android.content.ServiceConnection
import rikka.shizuku.Shizuku

interface ShizukuRuntimeBridge {
    fun pingBinder(): Boolean
    fun checkSelfPermission(): Int
    fun requestPermission(requestCode: Int)
    fun addBinderReceivedListenerSticky(listener: Shizuku.OnBinderReceivedListener)
    fun removeBinderReceivedListener(listener: Shizuku.OnBinderReceivedListener)
    fun addBinderDeadListener(listener: Shizuku.OnBinderDeadListener)
    fun addRequestPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener)
    fun bindUserService(args: Shizuku.UserServiceArgs, connection: ServiceConnection)
    fun unbindUserService(args: Shizuku.UserServiceArgs, connection: ServiceConnection, destroy: Boolean)
}

object AndroidShizukuRuntimeBridge : ShizukuRuntimeBridge {
    override fun pingBinder(): Boolean = Shizuku.pingBinder()
    override fun checkSelfPermission(): Int = Shizuku.checkSelfPermission()
    override fun requestPermission(requestCode: Int) = Shizuku.requestPermission(requestCode)
    override fun addBinderReceivedListenerSticky(listener: Shizuku.OnBinderReceivedListener) =
        Shizuku.addBinderReceivedListenerSticky(listener)
    override fun removeBinderReceivedListener(listener: Shizuku.OnBinderReceivedListener) {
        Shizuku.removeBinderReceivedListener(listener)
    }
    override fun addBinderDeadListener(listener: Shizuku.OnBinderDeadListener) =
        Shizuku.addBinderDeadListener(listener)
    override fun addRequestPermissionResultListener(listener: Shizuku.OnRequestPermissionResultListener) =
        Shizuku.addRequestPermissionResultListener(listener)
    override fun bindUserService(args: Shizuku.UserServiceArgs, connection: ServiceConnection) =
        Shizuku.bindUserService(args, connection)
    override fun unbindUserService(
        args: Shizuku.UserServiceArgs,
        connection: ServiceConnection,
        destroy: Boolean
    ) = Shizuku.unbindUserService(args, connection, destroy)
}
