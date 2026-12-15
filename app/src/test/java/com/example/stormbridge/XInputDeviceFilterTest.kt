package com.example.stormbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class XInputDeviceFilterTest {
    @Test
    fun matchesStandardXInputInterface() {
        val interfaces = listOf(
            UsbInterfaceDescriptor(0, 0xFF, 0x5D, 0x01, hasInputEndpoint = true)
        )
        assertEquals(0, XInputDeviceFilter.selectXInputInterfaceId(interfaces))
    }

    @Test
    fun rejectsInterfacesWithoutInputEndpointOrNonXInputClass() {
        val interfaces = listOf(
            UsbInterfaceDescriptor(0, 0xFF, 0x5D, 0x01, hasInputEndpoint = false),
            UsbInterfaceDescriptor(1, 0x03, 0x00, 0x00, hasInputEndpoint = true),
            UsbInterfaceDescriptor(2, 0x08, 0x06, 0x50, hasInputEndpoint = true),
            UsbInterfaceDescriptor(3, 0xFF, 0x00, 0x01, hasInputEndpoint = true)
        )
        assertNull(XInputDeviceFilter.selectXInputInterfaceId(interfaces))
    }

    @Test
    fun prefersProtocol01GamepadOverOtherXInputInterfaces() {
        val interfaces = listOf(
            UsbInterfaceDescriptor(1, 0xFF, 0x5D, 0x02, hasInputEndpoint = true),
            UsbInterfaceDescriptor(0, 0xFF, 0x5D, 0x01, hasInputEndpoint = true)
        )
        assertEquals(0, XInputDeviceFilter.selectXInputInterfaceId(interfaces))
    }

    @Test
    fun fallsBackToOtherXInputProtocolWhenProtocol01Missing() {
        val interfaces = listOf(
            UsbInterfaceDescriptor(2, 0xFF, 0x5D, 0x02, hasInputEndpoint = true)
        )
        assertEquals(2, XInputDeviceFilter.selectXInputInterfaceId(interfaces))
    }

    @Test
    fun detectsStormReceiverOnlyFor0xE2B7_0x122C() {
        assertTrue(XInputDeviceFilter.isStormReceiver(0xE2B7, 0x122C))
        assertFalse(XInputDeviceFilter.isStormReceiver(0x045E, 0x028E))
        assertFalse(XInputDeviceFilter.isStormReceiver(0xE2B7, 0x0001))
    }

    @Test
    fun formatsUsbVendorAndProductIdsInUppercaseHex() {
        assertEquals("0xE2B7:0x122C", XInputDeviceFilter.formatUsbId(0xE2B7, 0x122C))
        assertEquals("0x045E:0x028E", XInputDeviceFilter.formatUsbId(0x045E, 0x028E))
    }
}
