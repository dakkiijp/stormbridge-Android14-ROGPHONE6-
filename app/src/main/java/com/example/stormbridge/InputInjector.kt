package com.example.stormbridge

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

/** Sends state through a registered Android gamepad instead of anonymous injected events. */
class InputInjector {
    // Keep the Shizuku /dev/uhid daemon alive across transient BridgeService kills (e.g. LMK).
    private val args = Shizuku.UserServiceArgs(
        ComponentName("com.example.stormbridge", GamepadUserService::class.java.name)
    ).tag("stormbridge_virtual_gamepad").processNameSuffix("virtual_gamepad")
        .daemon(true).version(1)

    @Volatile private var service: IGamepadService? = null
    @Volatile private var ready = false
    @Volatile private var binding = false
    @Volatile private var closed = false
    @Volatile private var statusListener: ((Boolean, String) -> Unit)? = null
    @Volatile private var lastReport: ByteArray? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (closed) return
            binding = false
            val remote = IGamepadService.Stub.asInterface(binder)
            service = remote
            thread(name = "StartVirtualGamepad") {
                try {
                    val error = remote.start()
                    if (closed || service !== remote) return@thread
                    lastReport = null
                    ready = error.isNullOrEmpty()
                    statusListener?.invoke(ready, if (ready) {
                        "Shizuku connected; virtual gamepad ready."
                    } else {
                        "Could not create the virtual gamepad: $error"
                    })
                } catch (e: Exception) {
                    if (!closed && service === remote) {
                        ready = false
                        statusListener?.invoke(false, "Could not start the virtual gamepad: ${e.message}")
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            ready = false
            binding = false
            service = null
            lastReport = null
            statusListener?.invoke(false, "Virtual gamepad disconnected. Use Connect Shizuku to retry.")
        }
    }

    fun initShizuku(onStatus: (Boolean, String) -> Unit) {
        if (closed) return
        statusListener = onStatus
        if (ready && service?.asBinder()?.pingBinder() == true) {
            onStatus(true, "Shizuku connected; virtual gamepad ready.")
            return
        }
        onStatus(false, "Shizuku connected; creating virtual gamepad...")
        if (binding) return
        binding = true
        try {
            Shizuku.bindUserService(args, connection)
        } catch (e: Exception) {
            binding = false
            onStatus(false, "Could not start the gamepad service: ${e.message}")
        }
    }

    @Synchronized
    fun dispatch(state: GamepadState) {
        if (!ready) return
        val remote = service ?: return
        val report = VirtualGamepadReport.encode(state)
        if (lastReport?.contentEquals(report) == true) return
        try {
            remote.sendReport(report)
            lastReport = report
        } catch (e: Exception) {
            ready = false
            Log.e("InputInjector", "Gamepad service disconnected", e)
            statusListener?.invoke(false, "Virtual gamepad disconnected: ${e.message}")
        }
    }

    fun releaseAll() {
        dispatch(GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f))
    }

    fun close() {
        closed = true
        ready = false
        statusListener = null
        try {
            Shizuku.unbindUserService(args, connection, true)
        } catch (e: Exception) {
            Log.w("InputInjector", "Cannot unbind gamepad service", e)
        }
        service = null
    }
}
