package me.jahnen.libaums.core.usb

import android.hardware.usb.*
import android.util.Log
import me.jahnen.libaums.core.ErrNo
import me.jahnen.libaums.core.usb.UsbCommunication.Companion.TRANSFER_TIMEOUT
import java.io.IOException


internal abstract class AndroidUsbCommunication(
        private val usbManager: UsbManager,
        private val usbDevice: UsbDevice,
        override val usbInterface: UsbInterface,
        override val outEndpoint: UsbEndpoint,
        override val inEndpoint: UsbEndpoint
) : UsbCommunication {

    private var isNativeInited: Boolean = false
    var deviceConnection: UsbDeviceConnection? = null
    protected var isClosed = false

    init {
        initNativeLibrary()
        initUsbConnection()
    }

    private fun initUsbConnection() {
        if (isClosed)
            return

        Log.d(TAG, "setup device")
        deviceConnection = usbManager.openDevice(usbDevice)
                ?: throw IOException("deviceConnection is null!")

        val claim = deviceConnection!!.claimInterface(usbInterface, true)
        if (!claim) {
            throw IOException("could not claim interface!")
        }
        selectBulkOnlySetting("open")
    }

    /**
     * LOCAL PATCH (docs/VENDOR_FIXES.md V33): selects [usbInterface]'s own alternate setting
     * (the Bulk-Only one) with SET_INTERFACE.
     *
     * claimInterface does not change the alternate setting. A drive that offers UAS on
     * another setting of the same interface, and that Android's uas driver had already
     * switched to it, stays in UAS mode: the CBWs go to its UAS command pipe and no CSW
     * ever comes back (issue #304, Kingston XS1000 on a Retroid Pocket 6). A port reset
     * does not help there, because the kernel restores the setting it thinks is current.
     *
     * Only for an interface with more than one alternate setting: some devices with a
     * single setting stall SET_INTERFACE, and for them there is nothing to select. A
     * failure is logged and not thrown, so the open goes on as it did before this patch.
     */
    private fun selectBulkOnlySetting(stage: String) {
        val ids = IntArray(usbDevice.interfaceCount) { usbDevice.getInterface(it).id }
        if (!AlternateSettings.hasOthers(ids, usbInterface.id)) return
        val ok = deviceConnection!!.setInterface(usbInterface)
        UsbDiagnostics.report("libaums: $stage: SET_INTERFACE interface ${usbInterface.id} " +
            "alternate setting ${usbInterface.alternateSetting} (Bulk-Only) " +
            (if (ok) "ok" else "failed, errno ${ErrNo.errno} ${ErrNo.errstr}"))
    }

    private fun initNativeLibrary() {
        try {
            System.loadLibrary("usb-lib")
            isNativeInited = true
        } catch (e: UnsatisfiedLinkError) {
            isNativeInited = false
            Log.e(TAG, "could not load usb-lib", e)
        }
    }

    override fun controlTransfer(requestType: Int, request: Int, value: Int, index: Int, buffer: ByteArray, length: Int): Int {
        require(!isClosed) { "device is closed" }

        return deviceConnection!!.controlTransfer(requestType, request, value, index, buffer, length, TRANSFER_TIMEOUT)
    }

    override fun resetDevice() {
        require(!isClosed) { "device is closed" }

        Log.d(TAG, "Performing native reset")

        // LOCAL PATCH (docs/VENDOR_FIXES.md V22): each step's outcome goes to the
        // app's log as one line, so a report says which step failed.
        val released = deviceConnection!!.releaseInterface(usbInterface)
        val releaseNote = if (released) "ok" else "failed, errno ${ErrNo.errno} ${ErrNo.errstr}"
        if (!released) {
            Log.w(TAG, "Failed to release interface, errno: ${ErrNo.errno} ${ErrNo.errstr}")
        }

        val reset = resetUsbDeviceNative(deviceConnection!!.fileDescriptor)
        val resetNote = if (reset) "ok" else "failed, errno ${ErrNo.errno} ${ErrNo.errstr}"
        if (!reset) {
            Log.w(TAG, "ioctl failed! errno ${ErrNo.errno} ${ErrNo.errstr}")
            Log.w(TAG, "USB device will likely require new discovery and permissions")
        }

        val claimed = deviceConnection!!.claimInterface(usbInterface, true)
        UsbDiagnostics.report("libaums: port reset: release interface $releaseNote; USBDEVFS_RESET $resetNote; " +
            "claim interface " + (if (claimed) "ok" else "failed, errno ${ErrNo.errno} ${ErrNo.errstr}"))
        if (!claimed) {
            throw IOException("Could not claim interface, errno: ${ErrNo.errno} ${ErrNo.errstr}")
        }
        selectBulkOnlySetting("port reset")
    }

    override fun clearFeatureHalt(endpoint: UsbEndpoint) {
        require(!isClosed) { "device is closed" }

        Log.w(TAG, "Clearing halt on endpoint $endpoint (direction ${endpoint.direction})")
        val result = clearHaltNative(deviceConnection!!.fileDescriptor, endpoint.address)
        if (!result) {
            Log.e(TAG, "Clear halt failed: errno ${ErrNo.errno} ${ErrNo.errstr}")
        }
    }

    private fun closeUsbConnection() {
        if (deviceConnection == null)
            return

        val release = deviceConnection!!.releaseInterface(usbInterface)
        if (!release) {
            Log.e(TAG, "could not release interface!")
        }

        deviceConnection!!.close()
    }

    override fun close() {
        require(!isClosed) { "device is already closed" }

        Log.d(TAG, "close device")
        closeUsbConnection()
        isClosed = true
    }

    companion object {
        private val TAG = AndroidUsbCommunication::class.java.simpleName
    }

    private external fun resetUsbDeviceNative(fd: Int): Boolean
    private external fun clearHaltNative(fd: Int, endpoint: Int): Boolean

}
