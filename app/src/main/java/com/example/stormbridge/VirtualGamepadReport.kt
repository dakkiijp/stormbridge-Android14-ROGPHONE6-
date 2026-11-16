package com.example.stormbridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** USB HID layout matched to Android's built-in Xbox 360 key layout. */
object VirtualGamepadReport {
    const val DEVICE_NAME = "StormBridge Virtual Gamepad"
    const val VENDOR_ID = 0x045E
    const val PRODUCT_ID = 0x028E
    const val REPORT_SIZE = 14

    private val buttonMasks = intArrayOf(0x1000, 0x2000, 0, 0x4000, 0x8000, 0, 0x0100,
        0x0200, 0, 0, 0x0020, 0x0010, 0x0400, 0x0040, 0x0080)

    // Report 1: 15 buttons + padding, hat + padding, X/Y/Rx/Ry (signed 16-bit),
    // Z/Rz triggers (unsigned 8-bit).
    val descriptor = intArrayOf(
        0x05, 0x01, 0x09, 0x05, 0xa1, 0x01, 0x85, 0x01, 0x05, 0x09, 0x19, 0x01, 0x29, 0x0f, 0x15, 0x00,
        0x25, 0x01, 0x75, 0x01, 0x95, 0x0f, 0x81, 0x02, 0x75, 0x01, 0x95, 0x01, 0x81, 0x03, 0x05, 0x01,
        0x09, 0x39, 0x15, 0x00, 0x25, 0x07, 0x35, 0x00, 0x46, 0x3b, 0x01, 0x65, 0x14, 0x75, 0x04, 0x95,
        0x01, 0x81, 0x42, 0x65, 0x00, 0x75, 0x04, 0x95, 0x01, 0x81, 0x03, 0x09, 0x30, 0x09, 0x31, 0x09,
        0x33, 0x09, 0x34, 0x16, 0x00, 0x80, 0x26, 0xff, 0x7f, 0x36, 0x00, 0x80, 0x46, 0xff, 0x7f, 0x75,
        0x10, 0x95, 0x04, 0x81, 0x02, 0x09, 0x32, 0x09, 0x35, 0x15, 0x00, 0x26, 0xff, 0x00, 0x35, 0x00,
        0x46, 0xff, 0x00, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02, 0xc0
    )

    fun neutral(): ByteArray = encode(GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f))

    fun encode(state: GamepadState): ByteArray {
        var buttons = 0
        for (bit in buttonMasks.indices) {
            if (buttonMasks[bit] != 0 && state.buttons and buttonMasks[bit] != 0) {
                buttons = buttons or (1 shl bit)
            }
        }
        if (state.lt >= 0.5f) buttons = buttons or (1 shl 8)
        if (state.rt >= 0.5f) buttons = buttons or (1 shl 9)

        val x = (if (state.buttons and 0x0008 != 0) 1 else 0) -
            (if (state.buttons and 0x0004 != 0) 1 else 0)
        val y = (if (state.buttons and 0x0002 != 0) 1 else 0) -
            (if (state.buttons and 0x0001 != 0) 1 else 0)
        val hat = when {
            y < 0 && x == 0 -> 0
            y < 0 && x > 0 -> 1
            y == 0 && x > 0 -> 2
            y > 0 && x > 0 -> 3
            y > 0 && x == 0 -> 4
            y > 0 && x < 0 -> 5
            y == 0 && x < 0 -> 6
            y < 0 && x < 0 -> 7
            else -> 8 // HID null state: no direction pressed.
        }
        return ByteBuffer.allocate(REPORT_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(1.toByte())
            putShort(buttons.toShort())
            put(hat.toByte())
            putShort(axis(state.lx))
            putShort(axis(state.ly))
            putShort(axis(state.rx))
            putShort(axis(state.ry))
            put(trigger(state.lt))
            put(trigger(state.rt))
        }.array()
    }

    private fun axis(value: Float): Short =
        (value.coerceIn(-1f, 1f) * 32768f).roundToInt().coerceIn(-32768, 32767).toShort()

    private fun trigger(value: Float): Byte =
        (value.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
}
