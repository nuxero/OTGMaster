package me.jahnen.libaums.core.usb

/**
 * LOCAL PATCH (docs/VENDOR_FIXES.md V33). Android lists each alternate setting of an
 * interface as its own UsbInterface with the same id, so an interface has other settings
 * when its id appears more than once in the device's list.
 */
object AlternateSettings {
    fun hasOthers(interfaceIds: IntArray, id: Int): Boolean = interfaceIds.count { it == id } > 1
}
