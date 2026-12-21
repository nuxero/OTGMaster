package app.fayaz.otgmaster.usb

import me.jahnen.libaums.core.usb.AlternateSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the opener sends SET_INTERFACE (libaums V33). Android lists each alternate setting
 * as its own UsbInterface with the same id.
 */
class AlternateSettingsTest {

    @Test
    fun `a drive with Bulk-Only and UAS on interface 0 gets SET_INTERFACE`() {
        // #304's Kingston XS1000 (0951:1780): interface 0, settings 0 (Bulk-Only) and 1 (UAS).
        assertTrue(AlternateSettings.hasOthers(intArrayOf(0, 0), 0))
    }

    @Test
    fun `a drive with one setting does not, since some stall the request`() {
        assertFalse(AlternateSettings.hasOthers(intArrayOf(0), 0))
    }

    @Test
    fun `other interfaces' settings do not count`() {
        // A composite device: mass storage on 0, something with two settings on 1.
        assertFalse(AlternateSettings.hasOthers(intArrayOf(0, 1, 1), 0))
        assertTrue(AlternateSettings.hasOthers(intArrayOf(0, 1, 1), 1))
    }
}
