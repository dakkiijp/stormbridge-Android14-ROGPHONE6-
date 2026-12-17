package com.example.stormbridge

import android.content.Context
import android.os.Binder
import androidx.annotation.Keep
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Runs with Shizuku's shell identity, which can access /dev/uhid. */
@Keep
class GamepadUserService @Keep constructor(context: Context) : IGamepadService.Stub() {
    @Volatile
    private var hidProcess: Process? = null
    private var writer: BufferedWriter? = null
    private val bridgeWatchLock = Any()
    @Volatile
    private var watchedToken: IBinder? = null
    private var watchedRecipient: IBinder.DeathRecipient? = null
    private val restartTimestampsMs = ArrayDeque<Long>()
    private var lastUsbReport: ByteArray? = null
    private val usb = PrivilegedUsbReader(context) { state ->
        val report = VirtualGamepadReport.encode(state)
        if (lastUsbReport?.contentEquals(report) != true) {
            sendReport(report)
            lastUsbReport = report
        }
    }

    override fun startUsb(): String {
        val identity = Binder.clearCallingIdentity()
        return try {
            val error = usb.start()
            Log.i("StormVirtualGamepad", "Privileged USB start: ${if (error.isEmpty()) "ready" else error}")
            error
        } catch (e: Exception) {
            Log.e("StormVirtualGamepad", "Privileged USB start failed", e)
            "USB start failed: ${e.message}"
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun stopUsb() = usb.stop()

    override fun usbSnapshot(): String = usb.snapshot()

    @Synchronized
    override fun start(): String {
        if (hidProcess?.isAlive == true && findDevice() != null) return ""
        stopHid()
        return try {
            val child = ProcessBuilder("/system/bin/hid", "-")
                .redirectErrorStream(true)
                .start()
            hidProcess = child
            writer = child.outputStream.bufferedWriter(Charsets.UTF_8)
            thread(name = "HidOutput", isDaemon = true) {
                try {
                    child.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { Log.i("StormVirtualGamepad", it) }
                    }
                } catch (e: Exception) {
                    if (hidProcess === child) Log.e("StormVirtualGamepad", "HID output ended", e)
                }
                if (hidProcess === child) {
                    Log.e("StormVirtualGamepad", "HID process exited unexpectedly")
                    exitProcess(1)
                }
            }
            writeCommand(JSONObject().apply {
                put("id", 1)
                put("command", "register")
                put("name", VirtualGamepadReport.DEVICE_NAME)
                put("vid", VirtualGamepadReport.VENDOR_ID)
                put("pid", VirtualGamepadReport.PRODUCT_ID)
                put("bus", "usb")
                put("descriptor", JSONArray(VirtualGamepadReport.descriptor))
            })

            // UHID_OPEN precedes InputReader registration. Wait for Android's real device.
            val deadline = SystemClock.elapsedRealtime() + 5000L
            var device = findDevice()
            while (device == null && child.isAlive && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(50L)
                device = findDevice()
            }
            check(device != null && device.supportsSource(InputDevice.SOURCE_GAMEPAD) &&
                device.getMotionRange(android.view.MotionEvent.AXIS_X) != null) {
                "Android could not register the virtual gamepad."
            }
            writeReport(VirtualGamepadReport.neutral())
            Log.i("StormVirtualGamepad", "Gamepad ready: id=${device.id}, sources=${device.sources}")
            ""
        } catch (e: Exception) {
            Log.e("StormVirtualGamepad", "Cannot create gamepad", e)
            stopHid()
            e.message ?: e.javaClass.simpleName
        }
    }

    @Synchronized
    override fun sendReport(report: ByteArray) {
        if (report.size != VirtualGamepadReport.REPORT_SIZE || writer == null) return
        try {
            writeReport(report)
        } catch (e: Exception) {
            Log.e("StormVirtualGamepad", "Cannot write gamepad report", e)
            stopHid()
            exitProcess(1)
        }
    }

    override fun watchBridge(bridgeToken: IBinder?, componentName: String?) {
        if (bridgeToken == null || componentName.isNullOrBlank() ||
            !componentName.startsWith("com.example.stormbridge/")) {
            return
        }
        val recipient = IBinder.DeathRecipient { onWatchedBridgeDied(bridgeToken, componentName) }
        synchronized(bridgeWatchLock) {
            clearWatchedLocked()
            watchedToken = bridgeToken
            watchedRecipient = recipient
        }
        try {
            bridgeToken.linkToDeath(recipient, 0)
            Log.i("StormVirtualGamepad", "Watching bridge process for $componentName")
        } catch (_: RemoteException) {
            onWatchedBridgeDied(bridgeToken, componentName)
        }
    }

    override fun unwatchBridge(bridgeToken: IBinder?) {
        if (bridgeToken == null) return
        synchronized(bridgeWatchLock) {
            if (watchedToken === bridgeToken) {
                clearWatchedLocked()
                Log.i("StormVirtualGamepad", "Unwatched bridge intentionally")
            }
        }
    }

    private fun onWatchedBridgeDied(deadToken: IBinder, componentName: String) {
        val backoffMs: Long
        synchronized(bridgeWatchLock) {
            if (watchedToken !== deadToken) return
            watchedToken = null
            watchedRecipient = null
            if (usb.isRunning) {
                Log.i("StormVirtualGamepad", "Monitor service died; USB/HID forwarding continues in Shizuku")
                return
            }
            val now = SystemClock.elapsedRealtime()
            while (restartTimestampsMs.isNotEmpty() &&
                now - restartTimestampsMs.first() > RESTART_WINDOW_MS) {
                restartTimestampsMs.removeFirst()
            }
            if (restartTimestampsMs.size >= MAX_RESTARTS_PER_WINDOW) {
                Log.e("StormVirtualGamepad", "Bridge died repeatedly; pausing auto-resuscitation")
                return
            }
            restartTimestampsMs.addLast(now)
            backoffMs = 400L * restartTimestampsMs.size
        }

        // Never leave buttons or sticks pressed after an unexpected LMK kill.
        resetToNeutralSafely()

        thread(name = "ResuscitateBridge", isDaemon = true) {
            SystemClock.sleep(backoffMs)
            synchronized(bridgeWatchLock) {
                if (watchedToken != null) return@thread
            }
            try {
                val process = ProcessBuilder(
                    "/system/bin/am", "start-foreground-service",
                    "--user", "0",
                    "-a", BridgeService.ACTION_RESUSCITATE,
                    "-n", componentName
                ).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText().trim()
                val exit = process.waitFor()
                Log.i("StormVirtualGamepad", "Resuscitated $componentName (exit=$exit): $output")
            } catch (e: Exception) {
                Log.e("StormVirtualGamepad", "Failed to resuscitate $componentName", e)
            }
        }
    }

    @Synchronized
    private fun resetToNeutralSafely() {
        if (writer == null) return
        try {
            writeReport(VirtualGamepadReport.neutral())
        } catch (e: Exception) {
            Log.w("StormVirtualGamepad", "Could not reset HID to neutral after bridge death", e)
        }
    }

    private fun clearWatchedLocked() {
        val token = watchedToken
        val recipient = watchedRecipient
        watchedToken = null
        watchedRecipient = null
        if (token != null && recipient != null) {
            try {
                token.unlinkToDeath(recipient, 0)
            } catch (_: Exception) {
            }
        }
    }

    private fun writeReport(report: ByteArray) {
        writeCommand(JSONObject().apply {
            put("id", 1)
            put("command", "report")
            put("report", JSONArray(report.map { it.toInt() and 0xff }))
        })
    }

    private fun writeCommand(command: JSONObject) {
        checkNotNull(writer).apply {
            write(command.toString())
            newLine()
            flush()
        }
    }

    private fun findDevice(): InputDevice? = InputDevice.getDeviceIds()
        .asSequence()
        .mapNotNull(InputDevice::getDevice)
        .firstOrNull { it.name == VirtualGamepadReport.DEVICE_NAME &&
            it.vendorId == VirtualGamepadReport.VENDOR_ID &&
            it.productId == VirtualGamepadReport.PRODUCT_ID }

    @Synchronized
    private fun stopHid() {
        val child = hidProcess
        hidProcess = null
        try {
            if (writer != null) writeReport(VirtualGamepadReport.neutral())
            writer?.close()
        } catch (_: Exception) {
        } finally {
            writer = null
            child?.destroy()
        }
    }

    override fun destroy() {
        synchronized(bridgeWatchLock) {
            clearWatchedLocked()
        }
        usb.stop()
        stopHid()
        exitProcess(0)
    }

    companion object {
        private const val RESTART_WINDOW_MS = 20_000L
        private const val MAX_RESTARTS_PER_WINDOW = 5
    }
}
