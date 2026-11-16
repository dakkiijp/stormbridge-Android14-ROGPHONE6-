package com.example.stormbridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class VirtualGamepadReportTest {
    private fun state(buttons: Int = 0, lt: Float = 0f, rt: Float = 0f,
        lx: Float = 0f, ly: Float = 0f, rx: Float = 0f, ry: Float = 0f) =
        GamepadState(buttons, lt, rt, lx, ly, rx, ry)

    @Test fun neutralReleasesButtonsAndHat() {
        assertArrayEquals(byteArrayOf(1, 0, 0, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            VirtualGamepadReport.neutral())
    }

    @Test fun signedSticksAndUnsignedTriggersUseTheirFullRanges() {
        // A complete HID frame, including the digital left-trigger button.
        val expected = intArrayOf(1, 0, 1, 8, 0, 128, 255, 127, 0, 64, 0, 192, 255, 64)
            .map(Int::toByte).toByteArray()
        assertArrayEquals(expected, VirtualGamepadReport.encode(
            state(lt = 1f, rt = 0.25f, lx = -1f, ly = 1f, rx = 0.5f, ry = -0.5f)))
    }

    @Test fun faceShoulderAndSystemButtonsKeepAndroidXboxLayout() {
        val expectedUsages = mapOf(0x1000 to 1, 0x2000 to 2, 0x4000 to 4,
            0x8000 to 5, 0x0100 to 7, 0x0200 to 8, 0x0020 to 11, 0x0010 to 12,
            0x0400 to 13, 0x0040 to 14, 0x0080 to 15)
        expectedUsages.forEach { (xinputMask, hidUsage) ->
            val report = VirtualGamepadReport.encode(state(buttons = xinputMask))
            val actual = (report[1].toInt() and 255) or ((report[2].toInt() and 255) shl 8)
            assertEquals("XInput mask $xinputMask", 1 shl (hidUsage - 1), actual)
        }
    }

    @Test fun dpadIncludesAllEightDirectionsAndNeutral() {
        val clockwise = intArrayOf(0x1, 0x9, 0x8, 0xa, 0x2, 0x6, 0x4, 0x5)
        clockwise.forEachIndexed { direction, buttons ->
            assertEquals(direction, VirtualGamepadReport.encode(state(buttons))[3].toInt())
        }
        assertEquals(8, VirtualGamepadReport.encode(state(0))[3].toInt())
        assertEquals(8, VirtualGamepadReport.encode(state(0xf))[3].toInt())
    }

    @Test fun triggerButtonThresholdDoesNotChangeAnalogPrecision() {
        val below = VirtualGamepadReport.encode(state(lt = 0.49f, rt = 0.49f))
        val above = VirtualGamepadReport.encode(state(lt = 0.5f, rt = 0.5f))
        assertEquals(0, below[2].toInt())
        assertEquals(3, above[2].toInt())
        assertEquals(125, below[12].toInt() and 255)
        assertEquals(128, above[12].toInt() and 255)
    }

    @Test fun outOfRangeInputsAreClampedWithoutWrapping() {
        assertArrayEquals(VirtualGamepadReport.encode(state(lt = 0f, rt = 1f, lx = -1f, ly = 1f)),
            VirtualGamepadReport.encode(state(lt = -1f, rt = 2f, lx = -2f, ly = 2f)))
    }
}
