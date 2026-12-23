package app.fayaz.otgmaster.usb

import me.jahnen.libaums.core.driver.scsi.TransportGaveUp
import me.jahnen.libaums.core.driver.scsi.commands.ScsiInquiry
import me.jahnen.libaums.core.driver.scsi.commands.ScsiTestUnitReady
import me.jahnen.libaums.core.driver.scsi.commands.sense.MediaNotInserted
import me.jahnen.libaums.core.driver.scsi.commands.sense.MediumError
import me.jahnen.libaums.core.uas.UasBlockDevice
import me.jahnen.libaums.core.uas.UasDescriptors
import me.jahnen.libaums.core.uas.UasIu
import me.jahnen.libaums.core.uas.UasStall
import me.jahnen.libaums.core.uas.UasTimeout
import me.jahnen.libaums.core.uas.UasTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * USB Attached SCSI (libaums V32), for issue #304: a Kingston XS1000 that Android's uas
 * driver leaves in UAS mode, where it answers no Bulk-Only command.
 */
class UasTest {

    // ── Descriptors ──────────────────────────────────────────────────────────────

    private fun iface(number: Int, alt: Int, endpoints: Int, protocol: Int) =
        byteArrayOf(9, 4, number.toByte(), alt.toByte(), endpoints.toByte(), 8, 6, protocol.toByte(), 0)
    private fun ep(address: Int) = byteArrayOf(7, 5, address.toByte(), 2, 0, 4, 0)
    private fun companion(streamsLog2: Int) = byteArrayOf(6, 0x30, 15, streamsLog2.toByte(), 0, 0)
    private fun pipe(id: Int) = byteArrayOf(4, 0x24, id.toByte(), 0)

    /**
     * The XS1000's layout from `lsusb -v` on Linux: interface 0, setting 0 Bulk-Only on
     * 0x01/0x82, setting 1 UAS on 0x01/0x82/0x03/0x84. The pipe IDs are illustrative:
     * lsusb did not print them, and the device log will.
     */
    private fun xs1000(streamsLog2: Int = 5): ByteArray {
        val device = ByteArray(18).also { it[0] = 18; it[1] = 1 }
        val config = byteArrayOf(9, 2, 0, 0, 1, 1, 0, 0x80.toByte(), 112)
        val parts = listOf(
            device, config,
            iface(0, 0, 2, 0x50), ep(0x01), companion(0), ep(0x82), companion(0),
            iface(0, 1, 4, 0x62),
            ep(0x01), companion(0), pipe(1),
            ep(0x82), companion(streamsLog2), pipe(2),
            ep(0x03), companion(streamsLog2), pipe(4),
            ep(0x84), companion(streamsLog2), pipe(3),
        )
        return parts.fold(ByteArray(0)) { a, b -> a + b }
    }

    @Test
    fun `the UAS pipes and streams are read from the XS1000's descriptors`() {
        val p = UasDescriptors.parse(xs1000(), 0)!!
        assertEquals(1, p.alternateSetting)
        assertEquals(0x01, p.command)
        assertEquals(0x82, p.status)
        assertEquals(0x84, p.dataIn)
        assertEquals(0x03, p.dataOut)
        assertEquals(32, p.maxStreams)
    }

    @Test
    fun `below SuperSpeed there are no companion descriptors, so no streams`() {
        val withoutCompanions = xs1000().let { raw ->
            // Drop every SuperSpeed companion descriptor, as a High-Speed link reports.
            val out = mutableListOf<Byte>()
            var i = 0
            while (i < raw.size) {
                val len = raw[i].toInt(); val type = raw[i + 1].toInt() and 0xFF
                if (type != 0x30) out += raw.copyOfRange(i, i + len).toList()
                i += len
            }
            out.toByteArray()
        }
        assertEquals(0, UasDescriptors.parse(withoutCompanions, 0)!!.maxStreams)
    }

    @Test
    fun `a Bulk-Only drive has no UAS setting`() {
        val raw = ByteArray(18).also { it[0] = 18; it[1] = 1 } + iface(0, 0, 2, 0x50) + ep(0x01) + ep(0x82)
        var why = ""
        assertNull(UasDescriptors.parse(raw, 0) { why = it })
        assertEquals("no UAS setting on interface 0", why)
    }

    @Test
    fun `a UAS setting without all four pipe IDs is refused`() {
        val raw = iface(0, 1, 2, 0x62) + ep(0x01) + pipe(1) + ep(0x82) + pipe(2)
        var why = ""
        assertNull(UasDescriptors.parse(raw, 0) { why = it })
        assertTrue(why, why.contains("not all of 1 to 4"))
    }

    // ── Information units ────────────────────────────────────────────────────────

    @Test
    fun `a Command IU carries the tag, the LUN and the CDB the Bulk-Only wrapper sends`() {
        val iu = UasIu.command(0x1234, 0, ScsiInquiry(36, 0))
        assertEquals(32, iu.size)
        assertEquals(0x01, iu[0].toInt())
        assertEquals(0x12, iu[2].toInt()); assertEquals(0x34, iu[3].toInt())
        assertArrayEquals(byteArrayOf(0x12, 0, 0, 0, 36, 0), iu.copyOfRange(16, 22))
        assertArrayEquals(ByteArray(10), iu.copyOfRange(22, 32))
    }

    @Test
    fun `a Sense IU gives its tag, status and sense data`() {
        val buf = ByteArray(64)
        buf[0] = 3; buf[3] = 7; buf[6] = 2; buf[15] = 18
        buf[16] = 0x70; buf[18] = 3; buf[28] = 0x11
        val st = UasIu.status(buf, 34)
        assertEquals(7, st.tag)
        assertEquals(2, st.scsiStatus)
        assertEquals(18, st.sense.size)
        assertEquals(0x11, st.sense[12].toInt())
    }

    @Test
    fun `a Response IU on the status pipe is an error`() {
        val buf = byteArrayOf(4, 0, 0, 1, 0, 0, 0x05, 0)
        try { UasIu.status(buf, 8); fail() } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("Response IU"))
        }
    }

    // ── The block device, against a fake UAS drive ──────────────────────────────

    /**
     * A 1,953,525,168-block drive like the XS1000; sectors read back their LBA. [units] LUNs,
     * those in [empty] without a medium; [version] is INQUIRY's ANSI version, and
     * [reportLuns] whether it answers REPORT LUNS. [flat]: its units past 0 are addressed
     * only by flat LUNs (0x40nn), as REPORT LUNS lists them; a peripheral LUN 1 is no unit.
     * [reportLunsHangs]: REPORT LUNS times out, as on Seagate 0bc2:331a.
     */
    private class FakeUasDrive(
        override var streams: Int = 16,
        val units: Int = 1,
        val empty: Set<Int> = emptySet(),
        val version: Int = 0,
        val reportLuns: Boolean = false,
        val flat: Boolean = false,
        val reportLunsHangs: Boolean = false,
    ) : UasTransport {
        override var lastTag = 0
        /** The next reset throws, as a failed USBDEVFS_RESET does. */
        var resetFails = false
        val opcodes = mutableListOf<Int>()
        val luns = mutableListOf<Int>()
        val tags = mutableListOf<Int>()
        var resets = 0
        /** Streams a reset gets; null for as many as before. */
        var streamsAfterReset: Int? = null
        /** Queued failures, consumed one per exchange before the drive answers normally. */
        val faults = ArrayDeque<String>()
        val cleared = mutableListOf<Int>()
        val written = HashMap<Long, ByteArray>()
        var unitAttentionOnce = true

        override fun exchange(
            tag: Int, commandIu: ByteArray, data: ByteArray?, dataOffset: Int, dataLength: Int,
            dataIn: Boolean, status: ByteArray, timeoutMs: Int,
        ): UasTransport.Result {
            val cdb = commandIu.copyOfRange(16, 32)
            val op = cdb[0].toInt() and 0xFF
            val address = ((commandIu[8].toInt() and 0xFF) shl 8) or (commandIu[9].toInt() and 0xFF)
            opcodes += op; tags += tag; luns += address
            // LUN 0 is all zeros in either form. Past it, only the form the drive lists names a unit.
            val lun = when {
                address == 0 -> 0
                flat && address ushr 14 == 1 -> address and 0x3FFF
                !flat && address < 0x100 -> address
                else -> Int.MAX_VALUE
            }
            assertTrue("tag $tag outside $streams streams", tag in 1..streams)
            assertEquals("the IU's tag is the stream", tag, ((commandIu[2].toInt() and 0xFF) shl 8) or (commandIu[3].toInt() and 0xFF))
            when (faults.removeFirstOrNull()) {
                "timeout" -> throw UasTimeout("UAS: no answer in $timeoutMs ms (tag $tag)")
                "stall" -> throw UasStall(0x84, "UAS: data pipe stalled (tag $tag)")
                "medium" -> return sense(status, tag, key = 3, asc = 0x11)
                // What the native exchange reports since it stops at a terminal status: the
                // Sense IU, and the data URB cancelled with nothing moved.
                "recovered-short" -> return sense(status, tag, key = 1, asc = 0x17)
                "recovered-full" -> {
                    val r = answer(op, cdb, data, dataOffset, dataLength, lun)
                    sense(status, tag, key = 1, asc = 0x17)
                    return UasTransport.Result(34, r)
                }
                "busy" -> return sense(status, tag, key = -1, asc = 0, scsiStatus = 0x08)
                "wrongtag" -> return good(status, tag + 1, 0)
            }
            if (op == 0x12) {
                // INQUIRY reports no unit attention. Peripheral qualifier 3 past the last unit.
                java.util.Arrays.fill(data!!, dataOffset, dataOffset + dataLength, 0)
                if (lun >= units) data[dataOffset] = 0x7F
                data[dataOffset + 2] = version.toByte()
                return good(status, tag, dataLength)
            }
            if (op == 0xA0) {
                if (reportLunsHangs) throw UasTimeout("UAS: no answer in $timeoutMs ms (tag $tag)")
                if (!reportLuns) return sense(status, tag, key = 5, asc = 0x20)
                java.util.Arrays.fill(data!!, dataOffset, dataOffset + dataLength, 0)
                ByteBuffer.wrap(data, dataOffset, 4).order(ByteOrder.BIG_ENDIAN).putInt(8 * units)
                for (u in 0 until units) {
                    if (flat && u > 0) data[dataOffset + 8 + u * 8] = 0x40
                    data[dataOffset + 8 + u * 8 + 1] = u.toByte()
                }
                return good(status, tag, 8 + 8 * units)
            }
            if (lun >= units) return sense(status, tag, key = 5, asc = 0x25)  // LUN not supported
            if (unitAttentionOnce) {                                        // power on / reset occurred
                unitAttentionOnce = false
                return sense(status, tag, key = 6, asc = 0x29)
            }
            if (lun in empty && op != 0x12) return sense(status, tag, key = 2, asc = 0x3A)   // no medium
            return when (val moved = answer(op, cdb, data, dataOffset, dataLength, lun)) {
                -1 -> sense(status, tag, key = 5, asc = 0x20)                 // invalid command
                else -> good(status, tag, moved)
            }
        }

        /** The data phase of [op]: bytes moved, or -1 for a command this drive does not know. */
        private fun answer(op: Int, cdb: ByteArray, data: ByteArray?, dataOffset: Int, dataLength: Int, lun: Int): Int =
            when (op) {
                0x00 -> 0
                0x25 -> {
                    ByteBuffer.wrap(data!!, dataOffset, 8).order(ByteOrder.BIG_ENDIAN).putInt(1953525167).putInt(512)
                    8
                }
                0x28, 0x2A -> {
                    val lba = ByteBuffer.wrap(cdb, 2, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffff_ffffL
                    val n = ByteBuffer.wrap(cdb, 7, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF
                    assertEquals(n * 512, dataLength)
                    for (b in 0 until n) {
                        val at = dataOffset + b * 512
                        if (op == 0x2A) {
                            written[lba + b] = data!!.copyOfRange(at, at + 512)
                        } else {
                            val sector = written[lba + b] ?: ByteArray(512).also {
                                ByteBuffer.wrap(it).putLong(lba + b)
                            }
                            System.arraycopy(sector, 0, data!!, at, 512)
                        }
                    }
                    dataLength
                }
                else -> -1
            }

        private fun good(status: ByteArray, tag: Int, moved: Int): UasTransport.Result {
            java.util.Arrays.fill(status, 0)
            status[0] = 3; status[2] = (tag shr 8).toByte(); status[3] = tag.toByte()
            return UasTransport.Result(16, moved)
        }

        private fun sense(status: ByteArray, tag: Int, key: Int, asc: Int, scsiStatus: Int = 2): UasTransport.Result {
            good(status, tag, 0)
            status[6] = scsiStatus.toByte()
            if (key < 0) return UasTransport.Result(16, 0)
            status[15] = 18
            status[16] = 0x70; status[18] = key.toByte(); status[23] = 10; status[28] = asc.toByte()
            return UasTransport.Result(34, 0)
        }

        override fun clearHalt(endpointAddress: Int) { cleared += endpointAddress }

        override fun resetDevice() {
            if (resetFails) throw IOException("UAS: USBDEVFS_RESET failed, errno 19")
            resets++
            streamsAfterReset?.let { streams = it }
            unitAttentionOnce = true
        }
    }

    private fun opened(drive: FakeUasDrive = FakeUasDrive()) = UasBlockDevice(drive, 0).also { it.init() }

    @Test
    fun `init reads the size after the unit attention a new claim reports`() {
        val drive = FakeUasDrive()
        val dev = opened(drive)
        assertEquals(1953525168L, dev.blocks)
        assertEquals(512, dev.blockSize)
        assertEquals("INQUIRY, TUR (reset occurred, asked again), READ CAPACITY",
            listOf(0x12, 0x00, 0x00, 0x25), drive.opcodes)
    }

    @Test
    fun `reads and writes go through the data pipes and come back`() {
        val dev = opened()
        val buf = ByteBuffer.allocate(4 * 512)
        dev.read(1000, buf)
        assertEquals(1000L, ByteBuffer.wrap(buf.array(), 0, 8).long)
        assertEquals(1003L, ByteBuffer.wrap(buf.array(), 3 * 512, 8).long)

        val out = ByteArray(1024) { (it % 251).toByte() }
        dev.write(5, ByteBuffer.wrap(out))
        val back = ByteBuffer.allocate(1024)
        dev.read(5, back)
        assertArrayEquals(out, back.array())
    }

    @Test
    fun `a read into a slice of a larger array lands at the slice's offset`() {
        // LibaumsRawBlockDevice reads into views of its own buffers.
        val dev = opened()
        val big = ByteArray(3 * 512)
        dev.read(7, ByteBuffer.wrap(big, 512, 512).slice())
        assertEquals(0L, ByteBuffer.wrap(big, 0, 8).long)
        assertEquals(7L, ByteBuffer.wrap(big, 512, 8).long)
    }

    @Test
    fun `tags rotate within the streams allocated`() {
        val drive = FakeUasDrive(streams = 3)
        val dev = opened(drive)
        repeat(5) { dev.read(0, ByteBuffer.allocate(512)) }
        assertTrue(drive.tags.toString(), drive.tags.all { it in 1..3 })
        assertEquals(listOf(1, 2, 3, 1, 2), drive.tags.take(5))
    }

    @Test
    fun `a timeout and a stall are retried, the stall after clearing its halt`() {
        val drive = FakeUasDrive()
        val dev = opened(drive)
        drive.faults += listOf("timeout", "stall")
        val buf = ByteBuffer.allocate(512)
        dev.read(42, buf)
        assertEquals(42L, ByteBuffer.wrap(buf.array(), 0, 8).long)
        assertEquals(listOf(0x84), drive.cleared)
    }

    @Test
    fun `a timeout after init resets the drive before the retry, and counts it`() {
        // The timed-out command is still in the drive; only a reset ends it.
        val drive = FakeUasDrive()
        val dev = opened(drive)
        drive.faults += "timeout"
        val out = ByteArray(512) { 7 }
        dev.write(9, ByteBuffer.wrap(out))
        assertEquals(1, drive.resets)
        assertEquals(1L, dev.resets)
        assertArrayEquals(out, drive.written[9L])
    }

    @Test
    fun `a failed reset after a timeout gives up instead of sending the command again`() {
        // The timed-out WRITE may still be in the drive; a retry on a new tag could let it
        // land after the retried one.
        val drive = FakeUasDrive()
        val dev = opened(drive)
        drive.faults += "timeout"
        drive.resetFails = true
        val before = drive.opcodes.size
        try { dev.write(9, ByteBuffer.wrap(ByteArray(512) { 7 })); fail() } catch (e: TransportGaveUp) {
            assertTrue(e.message!!, e.message!!.contains("device reset after a timeout failed"))
        }
        assertEquals("only the WRITE that timed out was sent", 1, drive.opcodes.size - before)
        assertEquals(0L, dev.resets)
        assertNull(drive.written[9L])
    }

    @Test
    fun `a timeout during init does not reset`() {
        val drive = FakeUasDrive()
        drive.faults += "timeout"
        val dev = opened(drive)
        assertEquals(0, drive.resets)
        assertEquals(0L, dev.resets)
    }

    @Test
    fun `tags stay within the streams a reset leaves`() {
        val drive = FakeUasDrive(streams = 16)
        val dev = opened(drive)
        drive.streamsAfterReset = 2
        drive.faults += "timeout"
        repeat(4) { dev.read(0, ByteBuffer.allocate(512)) }   // the fake asserts every tag
        assertTrue(drive.tags.takeLast(4).toString(), drive.tags.takeLast(4).all { it in 1..2 })
    }

    @Test
    fun `a terminal status with no data is the drive's error at once, not a retry`() {
        // uas.c now ends the exchange when the Sense IU says CHECK CONDITION, instead of
        // waiting for data that never comes and reporting a timeout.
        val drive = FakeUasDrive()
        val dev = opened(drive)
        val before = drive.opcodes.size
        drive.faults += "medium"
        try { dev.read(0, ByteBuffer.allocate(512)); fail() } catch (e: MediumError) { }
        assertEquals(1, drive.opcodes.size - before)
    }

    @Test
    fun `a recovered error is accepted only with all its data`() {
        val drive = FakeUasDrive()
        val dev = opened(drive)
        drive.faults += "recovered-short"
        val buf = ByteBuffer.allocate(512)
        dev.read(77, buf)
        assertEquals(77L, ByteBuffer.wrap(buf.array(), 0, 8).long)
        assertEquals("the short answer was asked again", listOf(0x28, 0x28), drive.opcodes.takeLast(2))

        drive.faults += "recovered-full"
        val again = ByteBuffer.allocate(512)
        val count = drive.opcodes.size
        dev.read(78, again)
        assertEquals(78L, ByteBuffer.wrap(again.array(), 0, 8).long)
        assertEquals(count + 1, drive.opcodes.size)
    }

    // ── Logical units ───────────────────────────────────────────────────────────

    @Test
    fun `a SCSI-3 drive's units come from REPORT LUNS`() {
        val drive = FakeUasDrive(units = 2, version = 6, reportLuns = true)
        assertEquals(listOf(0, 1), UasBlockDevice.discoverLuns(drive))
        assertTrue(drive.opcodes.contains(0xA0))
    }

    @Test
    fun `without REPORT LUNS the units are asked one by one, as Linux does`() {
        val refuses = FakeUasDrive(units = 2, version = 6, reportLuns = false)
        assertEquals(listOf(0, 1), UasBlockDevice.discoverLuns(refuses))
        val scsi2 = FakeUasDrive(units = 2, version = 2, reportLuns = true)
        assertEquals(listOf(0, 1), UasBlockDevice.discoverLuns(scsi2))
        assertTrue("REPORT LUNS sent to a SCSI-2 drive", !scsi2.opcodes.contains(0xA0))
    }

    @Test
    fun `a single drive is one unit, and a drive that does not answer is LUN 0`() {
        assertEquals(listOf(0), UasBlockDevice.discoverLuns(FakeUasDrive()))
        val silent = FakeUasDrive()
        silent.faults += "timeout"
        assertEquals(listOf(0), UasBlockDevice.discoverLuns(silent))
        assertEquals("a reset would hand the drive back to Android's uas driver (#304)", 0, silent.resets)
    }

    @Test
    fun `a REPORT LUNS that times out ends discovery, without a reset, and the next command takes a new tag`() {
        val drive = FakeUasDrive(units = 2, version = 6, reportLunsHangs = true)
        val log = mutableListOf<String>()
        assertEquals(listOf(0), UasBlockDevice.discoverLuns(drive, log = { log += it }))
        assertEquals("INQUIRY of LUN 0, REPORT LUNS, and no INQUIRY of LUN 1 after the timeout",
            listOf(0x12, 0xA0), drive.opcodes)
        assertEquals(0, drive.resets)
        assertTrue(log.toString(), log.any { it.startsWith("UAS: LUN discovery stopped: the REPORT LUNS timed out (tag 2)") })
        // The unit then opened continues the connection's tags: its first command is not on
        // the timed-out command's stream, where that command's late answer would arrive.
        UasBlockDevice(drive, 0).init()
        assertEquals(listOf(1, 2, 3), drive.tags.take(3))
    }

    @Test
    fun `with one stream a timed-out discovery command is ended by a reset`() {
        // One stream: every command uses tag 1, so only a reset keeps a late answer apart.
        val drive = FakeUasDrive(streams = 1, units = 2, version = 6, reportLunsHangs = true)
        val log = mutableListOf<String>()
        assertEquals(listOf(0), UasBlockDevice.discoverLuns(drive, log = { log += it }))
        assertEquals(1, drive.resets)
        assertTrue(log.toString(), log.any { it.contains("resetting the drive") })
    }

    @Test
    fun `a unit REPORT LUNS lists by flat address is addressed that way`() {
        val drive = FakeUasDrive(units = 2, version = 6, reportLuns = true, flat = true)
        val luns = UasBlockDevice.discoverLuns(drive)
        assertEquals(listOf(0, 0x4001), luns)
        val dev = UasBlockDevice(drive, luns[1]).also { it.init() }
        assertEquals(1953525168L, dev.blocks)
        assertEquals("the Command IU carries 40 01, not 00 01", 0x4001, drive.luns.last())
        try { UasBlockDevice(drive, 1).init(); fail("a peripheral LUN 1 is another unit on this drive") } catch (e: IOException) { }
    }

    @Test
    fun `discovery logs what LUN 0 says and what REPORT LUNS lists`() {
        val log = mutableListOf<String>()
        UasBlockDevice.discoverLuns(FakeUasDrive(units = 2, version = 6, reportLuns = true, flat = true), log = { log += it })
        assertEquals(listOf(
            "UAS: LUN discovery: LUN 0's INQUIRY says ANSI version 6; asking REPORT LUNS",
            "UAS: REPORT LUNS lists 0, 1 (flat)"), log)
    }

    @Test
    fun `REPORT LUNS keeps the addressing method`() {
        val r = ByteArray(8 + 3 * 8)
        r[3] = 24
        r[8 + 8 + 1] = 2                         // peripheral 2
        r[8 + 16] = 0x40; r[8 + 16 + 1] = 1      // flat 1
        assertEquals(listOf(0, 0x4001, 2), me.jahnen.libaums.core.driver.scsi.commands.ScsiReportLuns.parse(r, r.size))
        assertEquals(1, me.jahnen.libaums.core.driver.scsi.commands.ScsiReportLuns.unit(0x4001))
    }

    @Test
    fun `a Command IU carries a flat LUN in its first two bytes`() {
        val iu = UasIu.command(1, 0x4003, ScsiInquiry(36, 3))
        assertEquals(0x40, iu[8].toInt()); assertEquals(0x03, iu[9].toInt())
    }

    @Test
    fun `a card reader with an empty first slot opens its second`() {
        val drive = FakeUasDrive(units = 2, empty = setOf(0), version = 6, reportLuns = true)
        val luns = UasBlockDevice.discoverLuns(drive)
        val dev = pickLun(luns.size, open = { i -> UasBlockDevice(drive, luns[i].toByte()).also { it.init() } },
            reads = { true }, log = {})
        assertEquals(1953525168L, dev.blocks)
        assertEquals(1, drive.luns.last())
        try { UasBlockDevice(drive, 0).init(); fail() } catch (e: MediaNotInserted) { }
    }

    @Test
    fun `a UAS setting is usable only with all four pipes and streams`() {
        assertTrue(UasDescriptors.usable(xs1000(), 0))
        assertTrue(!UasDescriptors.usable(null, 0))
        assertTrue(!UasDescriptors.usable(xs1000(streamsLog2 = 0), 0))
        assertTrue(!UasDescriptors.usable(iface(0, 1, 2, 0x62) + ep(0x01) + pipe(1) + ep(0x82) + pipe(2), 0))
    }

    @Test
    fun `a busy drive is asked again`() {
        val drive = FakeUasDrive()
        val dev = opened(drive)
        drive.faults += "busy"
        dev.read(1, ByteBuffer.allocate(512))
    }

    @Test
    fun `a drive that never answers gives up with the Bulk-Only message`() {
        val drive = FakeUasDrive()
        val dev = opened(drive)
        repeat(UasBlockDevice.MAX_ATTEMPTS) { drive.faults += "timeout" }
        try {
            dev.read(0, ByteBuffer.allocate(512))
            fail()
        } catch (e: TransportGaveUp) {
            assertTrue(e.message!!.startsWith("MAX_RECOVERY_ATTEMPTS Exceeded while trying to transfer command"))
            assertTrue(e.cause is UasTimeout)
        }
    }

    @Test
    fun `a medium error throws the same sense exception as Bulk-Only`() {
        val drive = FakeUasDrive()
        val dev = opened(drive)
        drive.faults += "medium"
        try { dev.read(0, ByteBuffer.allocate(512)); fail() } catch (e: MediumError) { }
    }

    @Test
    fun `a status for another tag is an error, not someone else's answer`() {
        val drive = FakeUasDrive()
        val dev = opened(drive)
        drive.faults += "wrongtag"
        try { dev.read(0, ByteBuffer.allocate(512)); fail() } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.contains("status for tag"))
        }
    }

    @Test
    fun `NO SENSE and RECOVERED ERROR do not throw, other keys do`() {
        fun fixed(key: Int) = ByteArray(18).also { it[0] = 0x70; it[2] = key.toByte() }
        UasBlockDevice.checkSense(fixed(0))
        UasBlockDevice.checkSense(fixed(1))
        try { UasBlockDevice.checkSense(fixed(3)); fail() } catch (e: MediumError) { }
        // Descriptor format: key 3 in byte 1.
        try { UasBlockDevice.checkSense(byteArrayOf(0x72, 3, 0x11, 0)); fail() } catch (e: MediumError) { }
    }

    @Test
    fun `a command without a data phase sends none`() {
        val drive = FakeUasDrive()
        drive.unitAttentionOnce = false
        val dev = UasBlockDevice(drive, 0)
        dev.init()
        assertEquals(listOf(0x12, 0x00, 0x25), drive.opcodes)
        assertEquals(6, ScsiTestUnitReady(0).bCbwcbLength.toInt())
    }
}
