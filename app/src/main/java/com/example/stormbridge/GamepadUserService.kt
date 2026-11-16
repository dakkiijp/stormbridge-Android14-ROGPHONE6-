package com.example.stormbridge

import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Runs with Shizuku's shell identity, which can access /dev/uhid. */
class GamepadUserService : IGamepadService.Stub() {
    @Volatile
    private var hidProcess: Process? = null
    private var writer: BufferedWriter? = null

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
        stopHid()
        exitProcess(0)
    }
}
