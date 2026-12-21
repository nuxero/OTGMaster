package app.fayaz.otgmaster.usb

import app.fayaz.otgmaster.reasonOf
import me.jahnen.libaums.core.driver.scsi.TransportGaveUp

/**
 * Opens a drive and, if it gives no answer at all, resets its USB port and tries once more.
 *
 * Issue #304 (Retroid Pocket 6, Kingston XS1000 0951:1780): the drive offers Bulk-Only and
 * UAS on interface 0. After it has been used over UAS it ignores Bulk-Only commands until a
 * USB reset. On Linux the same drive, handed from the uas driver to usb-storage without a
 * replug, answered nothing for 22 s, until usb-storage reset the port, and then answered
 * INQUIRY 15 ms later. The app had a port reset only for reads after the drive was open
 * (LibaumsRawBlockDevice.resetPort), so the open failed after libaums' 6 attempts and 6
 * Bulk-Only resets, about 27 s, and never tried one.
 *
 * [quickInit] is the first try, with a short attempt budget. Only [TransportGaveUp] leads to
 * the reset: it means the drive never answered on the bulk pipes. A SCSI error, an empty
 * card slot or an unsupported device means the drive did answer, and a port reset would not
 * change that, so those are thrown as they are. If [resetPort] fails, the original error is
 * thrown, so the report carries the reason the drive did not open. [fullInit] is the second
 * try, with the full budget.
 *
 * Each step leaves one line in the app's log, so a report says whether the reset helped.
 */
internal fun openWithPortReset(
    quickInit: () -> Unit,
    resetPort: () -> Unit,
    fullInit: () -> Unit,
    log: (String) -> Unit,
    nanoTime: () -> Long = System::nanoTime,
) {
    val firstError = try {
        quickInit()
        return
    } catch (e: TransportGaveUp) {
        e
    }
    log("USB: the drive did not answer (${reasonOf(firstError)}); resetting its USB port")
    val t0 = nanoTime()
    try {
        resetPort()
    } catch (e: Exception) {
        log("USB: the port reset failed: ${reasonOf(e)}")
        throw firstError
    } catch (e: LinkageError) {
        // The reset ioctl lives in usb-lib; a missing symbol is an Error (libaums V13).
        log("USB: the port reset is unavailable: ${e.message}")
        throw firstError
    }
    try {
        fullInit()
    } catch (e: Exception) {
        log("USB: still no answer after the port reset: ${reasonOf(e)}")
        e.addSuppressed(firstError)
        throw e
    }
    log("USB: the drive answered after the port reset, in ${(nanoTime() - t0) / 1_000_000} ms")
}
