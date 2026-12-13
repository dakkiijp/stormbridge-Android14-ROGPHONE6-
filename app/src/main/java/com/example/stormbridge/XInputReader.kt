package com.example.stormbridge

import android.hardware.usb.*
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

data class GamepadState(
    val buttons: Int,      // Combined bitmask from bytes 2 and 3.
    val lt: Float,         // 0.0f .. 1.0f
    val rt: Float,         // 0.0f .. 1.0f
    val lx: Float,         // -1.0f .. 1.0f
    val ly: Float,         // -1.0f .. 1.0f (inverted for Android's Y axis).
    val rx: Float,         // -1.0f .. 1.0f
    val ry: Float          // -1.0f .. 1.0f (inverted for Android's Y axis).
)

class XInputReader(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onStateUpdate: (GamepadState) -> Unit
) {
    @Volatile
    private var session: Session? = null

    val isRunning: Boolean
        get() = session?.running == true

    private class Session(
        val connection: UsbDeviceConnection,
        val claimedInterfaces: List<UsbInterface>,
        val input: UsbRequest,
        val output: UsbRequest?
    ) {
        @Volatile
        var running = true
            private set

        @Synchronized
        fun close() {
            if (!running) return
            running = false
            input.cancel()
            output?.cancel()
            releaseInterfaces(connection, claimedInterfaces)
            connection.close()
        }
    }

    private companion object {
        fun releaseInterfaces(conn: UsbDeviceConnection, interfaces: List<UsbInterface>) {
            for (claimed in interfaces) {
                conn.releaseInterface(claimed)
            }
        }
    }

    fun start(): Boolean {
        // XInput interface: class 0xff (255), subclass 0x5d (93).
        val intf = (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.interfaceClass == 0xFF && it.interfaceSubclass == 0x5D }
            ?: return false

        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null

        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_INT &&
                ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep
            else if (ep.direction == UsbConstants.USB_DIR_OUT) epOut = ep
        }

        val inputEndpoint = epIn ?: return false
        val conn = usbManager.openDevice(device) ?: return false

        if (!conn.claimInterface(intf, true)) {
            conn.close()
            return false
        }

        // Claim companion interfaces too so kernel usbhid detaches any dummy input devices
        // that would otherwise claim port 0 ahead of StormBridge Virtual Gamepad.
        val claimedInterfaces = mutableListOf(intf)
        for (i in 0 until device.interfaceCount) {
            val other = device.getInterface(i)
            if (other.id != intf.id && conn.claimInterface(other, true)) {
                claimedInterfaces.add(other)
                Log.i("XInputReader",
                    "Detached kernel driver by claiming extra interface ${other.id} (class=${other.interfaceClass})")
            }
        }

        val inputRequest = UsbRequest()
        if (!inputRequest.initialize(conn, inputEndpoint)) {
            inputRequest.close()
            releaseInterfaces(conn, claimedInterfaces)
            conn.close()
            return false
        }
        val outputRequest = epOut?.let { endpoint ->
            UsbRequest().let { request ->
                if (request.initialize(conn, endpoint)) request
                else {
                    request.close()
                    null
                }
            }
        }
        val active = Session(conn, claimedInterfaces, inputRequest, outputRequest)
        session = active
        Log.i("XInputReader", "Opened interface ${intf.id}, IN=${inputEndpoint.address}, type=${inputEndpoint.type}")

        thread(start = true, name = "XInputPoller") {
            // Interrupt endpoints require UsbRequest, including the optional LED command.
            val byteBuf = ByteBuffer.allocateDirect(inputEndpoint.maxPacketSize)
                .order(ByteOrder.LITTLE_ENDIAN)
            val ledBuffer = ByteBuffer.allocateDirect(3).apply {
                put(byteArrayOf(0x01, 0x03, 0x02))
                flip()
            }
            var rawPackets = 0L
            var statePackets = 0L
            var lastStatusAt = SystemClock.elapsedRealtime()
            try {
                // Some third-party XInput receivers wait for the host's capability query.
                // Apply this startup quirk only to the tested Storm receiver.
                if (device.vendorId == 0xE2B7 && device.productId == 0x122C) {
                    val capabilities = ByteArray(20)
                    val result = conn.controlTransfer(
                        0xC1, 0x01, 0x0100, intf.id,
                        capabilities, capabilities.size, 250
                    )
                    Log.i("XInputReader", "XInput capability query returned $result bytes")
                }
                if (outputRequest != null && !outputRequest.queue(ledBuffer)) {
                    Log.w("XInputReader", "LED request could not be queued")
                }
                check(inputRequest.queue(byteBuf)) { "USB input request could not be queued" }
                while (active.running) {
                    val completed = try {
                        conn.requestWait(1000L)
                    } catch (_: TimeoutException) {
                        // The existing request stays queued; do not queue it again on timeout.
                        if (SystemClock.elapsedRealtime() - lastStatusAt >= 5000L) {
                            Log.i("XInputReader", "Waiting for input: raw=$rawPackets, states=$statePackets")
                            lastStatusAt = SystemClock.elapsedRealtime()
                        }
                        continue
                    }
                    if (!active.running) break
                    check(completed != null) { "USB request failed or device disconnected" }
                    if (completed === outputRequest) {
                        Log.i("XInputReader", "LED request completed: ${ledBuffer.position()} bytes")
                        continue
                    }
                    if (completed !== inputRequest) continue
                    val bytesRead = byteBuf.position()
                    val buffer = ByteArray(bytesRead)
                    byteBuf.flip()
                    byteBuf.get(buffer)
                    rawPackets++
                    if (rawPackets <= 5L) {
                        Log.d("XInputReader", "IN $bytesRead bytes: " +
                            buffer.joinToString(" ") { "%02x".format(it.toInt() and 0xff) })
                    }
                    // Standard XInput state reports start with 0x00, 0x14.
                    if (bytesRead >= 14 && buffer[0] == 0x00.toByte() && buffer[1] == 0x14.toByte()) {
                        val btnLow = buffer[2].toInt() and 0xFF
                        val btnHigh = buffer[3].toInt() and 0xFF
                        val buttons = btnLow or (btnHigh shl 8)

                        val lt = (buffer[4].toInt() and 0xFF) / 255f
                        val rt = (buffer[5].toInt() and 0xFF) / 255f

                        val lx = normalizeAxis(byteBuf.getShort(6))
                        // Android uses negative Y values for up.
                        val ly = -normalizeAxis(byteBuf.getShort(8))
                        val rx = normalizeAxis(byteBuf.getShort(10))
                        val ry = -normalizeAxis(byteBuf.getShort(12))

                        onStateUpdate(GamepadState(buttons, lt, rt, lx, ly, rx, ry))
                        statePackets++
                    }
                    byteBuf.clear()
                    if (active.running) {
                        check(inputRequest.queue(byteBuf)) { "USB input request could not be requeued" }
                    }
                }
            } catch (e: Exception) {
                if (active.running) Log.e("XInputReader", "USB reader stopped", e)
            } finally {
                active.close()
                inputRequest.close()
                outputRequest?.close()
                onStateUpdate(GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f))
            }
        }
        return true
    }

    private fun normalizeAxis(raw: Short): Float {
        return (raw.toInt() / 32768f).coerceIn(-1f, 1f)
    }

    fun stop() {
        session?.close()
        session = null
    }
}
