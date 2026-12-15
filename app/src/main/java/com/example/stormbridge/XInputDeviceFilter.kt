package com.example.stormbridge

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import java.util.Locale

data class UsbInterfaceDescriptor(
    val id: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val hasInputEndpoint: Boolean
)

/** Matches standard USB XInput interfaces (class 0xFF, subclass 0x5D) across controllers. */
object XInputDeviceFilter {
    const val XINPUT_CLASS = 0xFF
    const val XINPUT_SUBCLASS = 0x5D
    const val XINPUT_GAMEPAD_PROTOCOL = 0x01
    const val STORM_VENDOR_ID = 0xE2B7
    const val STORM_PRODUCT_ID = 0x122C

    fun selectXInputInterfaceId(interfaces: List<UsbInterfaceDescriptor>): Int? {
        val candidates = interfaces.filter {
            it.interfaceClass == XINPUT_CLASS &&
                it.interfaceSubclass == XINPUT_SUBCLASS &&
                it.hasInputEndpoint
        }
        return (candidates.firstOrNull { it.interfaceProtocol == XINPUT_GAMEPAD_PROTOCOL }
            ?: candidates.firstOrNull())?.id
    }

    fun isStormReceiver(vendorId: Int, productId: Int): Boolean {
        return vendorId == STORM_VENDOR_ID && productId == STORM_PRODUCT_ID
    }

    fun formatUsbId(vendorId: Int, productId: Int): String {
        return String.format(Locale.US, "0x%04X:0x%04X", vendorId, productId)
    }

    fun findXInputInterface(device: UsbDevice): UsbInterface? {
        val descriptors = (0 until device.interfaceCount).map { index ->
            val intf = device.getInterface(index)
            val hasInputEndpoint = (0 until intf.endpointCount).any { epIndex ->
                val ep = intf.getEndpoint(epIndex)
                ep.direction == UsbConstants.USB_DIR_IN &&
                    (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT ||
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK)
            }
            UsbInterfaceDescriptor(
                id = intf.id,
                interfaceClass = intf.interfaceClass,
                interfaceSubclass = intf.interfaceSubclass,
                interfaceProtocol = intf.interfaceProtocol,
                hasInputEndpoint = hasInputEndpoint
            )
        }
        val selectedId = selectXInputInterfaceId(descriptors) ?: return null
        return (0 until device.interfaceCount)
            .map { device.getInterface(it) }
            .firstOrNull { it.id == selectedId }
    }

    fun isXInputDevice(device: UsbDevice): Boolean = findXInputInterface(device) != null

    fun findTargetDevice(devices: Collection<UsbDevice>): UsbDevice? {
        return devices
            .filter(::isXInputDevice)
            .sortedWith(
                compareByDescending<UsbDevice> { isStormReceiver(it.vendorId, it.productId) }
                    .thenBy { it.deviceId }
            )
            .firstOrNull()
    }
}
