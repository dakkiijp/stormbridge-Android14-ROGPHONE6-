package com.example.stormbridge

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Process
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/** USB and HID must share the Shizuku process so LMK cannot sever their IPC link. */
// These framework calls run only in Shizuku's shell process, outside app hidden-API enforcement.
@SuppressLint("PrivateApi", "SoonBlockedPrivateApi")
class PrivilegedUsbReader(context: Context, private val output: (GamepadState) -> Unit) {
    init {
        // Shizuku creates its Context through ActivityThread.systemMain(). On Android
        // 10, UsbDevice's parcel constructor then incorrectly expects a local serial
        // reader Binder (the system_server case). This is a separate shell process.
        val activityThread = Class.forName("android.app.ActivityThread")
        val current = activityThread.getMethod("currentActivityThread").invoke(null)
        activityThread.getDeclaredField("mSystemThread").apply {
            isAccessible = true
            setBoolean(current, false)
        }
    }
    private val manager = context.getSystemService(UsbManager::class.java)
    @Volatile private var reader: XInputReader? = null
    @Volatile private var latest = GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f)
    @Volatile private var status = "USB reading stopped."
    private var deviceId = -1
    private val packets = AtomicLong()
    private var generation = 0

    val isRunning: Boolean get() = reader?.isRunning == true

    @Synchronized
    fun start(): String {
        val device = XInputDeviceFilter.findTargetDevice(manager.deviceList.values)
            ?: return "No XInput USB controller/receiver is connected."
        if (isRunning && deviceId == device.deviceId) return ""
        stop()
        return try {
            // Shizuku's shell UID has MANAGE_USB on this Android 10 device. Grant only
            // the selected receiver to that UID; keep the USB session in this process.
            if (!manager.hasPermission(device)) {
                UsbManager::class.java.getMethod("grantPermission", UsbDevice::class.java,
                    Int::class.javaPrimitiveType).invoke(manager, device, Process.myUid())
            }
            check(manager.hasPermission(device)) { "USB permission was not granted to the Shizuku process." }
            val currentGeneration = generation
            val candidate = XInputReader(manager, device) { state ->
                synchronized(this) {
                    if (currentGeneration == generation) {
                        latest = state
                        packets.incrementAndGet()
                        output(state)
                    }
                }
            }
            check(candidate.start()) { "Could not open the receiver's XInput interface." }
            reader = candidate
            deviceId = device.deviceId
            val usbId = XInputDeviceFilter.formatUsbId(device.vendorId, device.productId)
            status = "Active via Shizuku ($usbId): ${device.productName ?: device.deviceName}"
            ""
        } catch (e: Exception) {
            status = "USB reader failed: ${e.cause?.message ?: e.message}"
            status
        }
    }

    @Synchronized
    fun stop() {
        generation++
        reader?.stop()
        reader = null
        deviceId = -1
        latest = GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f)
        status = "USB reading stopped."
        output(latest)
    }

    fun snapshot(): String {
        val state = latest
        return JSONObject().apply {
            put("running", isRunning)
            put("status", if (isRunning) status else "USB reader stopped; reconnect the receiver.")
            put("packets", packets.get())
            put("buttons", state.buttons)
            put("lt", state.lt); put("rt", state.rt)
            put("lx", state.lx); put("ly", state.ly)
            put("rx", state.rx); put("ry", state.ry)
        }.toString()
    }
}
