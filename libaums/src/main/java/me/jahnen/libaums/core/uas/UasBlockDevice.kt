package me.jahnen.libaums.core.uas

import android.util.Log
import me.jahnen.libaums.core.driver.BlockDeviceDriver
import me.jahnen.libaums.core.driver.scsi.TransportGaveUp
import me.jahnen.libaums.core.driver.scsi.commands.CommandBlockWrapper
import me.jahnen.libaums.core.driver.scsi.commands.ScsiInquiry
import me.jahnen.libaums.core.driver.scsi.commands.ScsiInquiryResponse
import me.jahnen.libaums.core.driver.scsi.commands.ScsiRead10
import me.jahnen.libaums.core.driver.scsi.commands.ScsiReadCapacity
import me.jahnen.libaums.core.driver.scsi.commands.ScsiReadCapacity16
import me.jahnen.libaums.core.driver.scsi.commands.ScsiReadCapacity16Response
import me.jahnen.libaums.core.driver.scsi.commands.ScsiReadCapacityResponse
import me.jahnen.libaums.core.driver.scsi.commands.ScsiReadWrite16
import me.jahnen.libaums.core.driver.scsi.commands.ScsiReportLuns
import me.jahnen.libaums.core.driver.scsi.commands.ScsiTestUnitReady
import me.jahnen.libaums.core.driver.scsi.commands.ScsiWrite10
import me.jahnen.libaums.core.driver.scsi.commands.sense.InitRequired
import me.jahnen.libaums.core.driver.scsi.commands.sense.NotReadyTryAgain
import me.jahnen.libaums.core.driver.scsi.commands.sense.ScsiRequestSenseResponse
import me.jahnen.libaums.core.driver.scsi.commands.sense.UnitAttention
import me.jahnen.libaums.core.usb.UsbDiagnostics
import java.io.IOException
import java.nio.ByteBuffer

/**
 * LOCAL PATCH (docs/VENDOR_FIXES.md V32): a SCSI block device over USB Attached SCSI.
 *
 * Issue #304: a Kingston XS1000 on a Retroid Pocket 6 answers no Bulk-Only command once
 * Android's own uas driver has used it, which Android does at every plug-in, and only a
 * USB reset clears that, after which the uas driver binds again at once. So the drive is
 * opened in the mode Android left it in. The SCSI side (INQUIRY, TEST UNIT READY, READ
 * CAPACITY, READ/WRITE 10 and 16) is the same as ScsiBlockDevice's and reuses its command
 * classes; only the transport differs: a Command IU on the command pipe, the data on the
 * data pipes and a Sense IU on the status pipe, each command on its own stream.
 *
 * Errors: a CHECK CONDITION's sense data goes through ScsiRequestSenseResponse, so it
 * throws the same SenseException types as Bulk-Only. A stall is cleared and the command
 * retried; a timeout is retried with a new tag. After [MAX_ATTEMPTS] the command throws
 * TransportGaveUp with the message ScsiBlockDevice uses, so the app's handling of a drive
 * that stopped answering is the same for both transports.
 *
 * A timeout after [init] resets the drive before the retry (see [resets]): discarding the
 * URBs leaves the command running in the drive, where a WRITE could land after a newer one
 * to the same blocks, or a READ's data arrive on the stream a later command with the same
 * tag waits on. Linux's uas driver does the same: its abort handler only kills the URBs, and
 * the SCSI error handler then resets the device. A reset that fails ends the command with
 * TransportGaveUp at once, as Linux's handler returns FAILED, since the old command may
 * still be running.
 */
class UasBlockDevice(private val transport: UasTransport, private val lun: Int) : BlockDeviceDriver {

    /** [lun] as a peripheral-addressed LUN, as the opener passes a unit number. */
    constructor(transport: UasTransport, lun: Byte) : this(transport, lun.toInt() and 0xFF)

    init {
        require(lun in 0..0xFFFF) { "LUN address $lun" }
    }

    // The CBW's LUN byte, which the command classes take. Over UAS only the CDB of the
    // wrapper is sent (UasIu.command), and the LUN goes in the Command IU's own field.
    private val cbwLun = (lun and 0xFF).toByte()

    override var blockSize: Int = 0
        private set
    override var blocks: Long = 0
        private set

    /**
     * Attempts per command while [init] runs, or null for [MAX_ATTEMPTS]. The opener lowers
     * it when UAS is tried before Bulk-Only, so a failure reaches Bulk-Only in about 10 s.
     */
    @Volatile
    var initTransferAttempts: Int? = null
    private var initializing = false

    private val status = ByteArray(STATUS_BUFFER)
    // Read at each command: a reset allocates the streams again, and may get fewer.
    private val maxTag get() = transport.streams.coerceIn(1, MAX_TAGS)

    /**
     * Device resets this driver made after a timeout. LibaumsRawBlockDevice writes its
     * recent writes again when this moves, as it does after a Bulk-Only reset.
     */
    @Volatile
    var resets = 0L
        private set

    private val read10 = ScsiRead10(lun = cbwLun)
    private val write10 = ScsiWrite10(lun = cbwLun)
    private val read16 = ScsiReadWrite16(write = false, lun = cbwLun)
    private val write16 = ScsiReadWrite16(write = true, lun = cbwLun)

    @Synchronized
    @Throws(IOException::class)
    override fun init() {
        initializing = true
        try {
            initWithRetries()
        } finally {
            initializing = false
        }
    }

    private fun initWithRetries() {
        var last: Exception? = null
        for (i in 0 until MAX_ATTEMPTS) {
            try {
                initAttempt()
                return
            } catch (e: NotReadyTryAgain) {
                last = e
            } catch (e: InitRequired) {
                last = e
            } catch (e: UnitAttention) {
                // The first command after a claim, a reset or a new medium reports a unit
                // attention once (as in ScsiBlockDevice, V10). Here it is expected after
                // Android's uas driver let go of the drive, so any of them is retried.
                last = e
            }
            Log.i(TAG, "init: ${last?.message}, retrying")
            Thread.sleep(100)
        }
        throw IOException("UAS: the drive did not become ready", last)
    }

    private fun initAttempt() {
        val inquiry = ByteBuffer.allocate(36)
        transferCommand(ScsiInquiry(36, cbwLun), inquiry)
        inquiry.clear()
        val response = ScsiInquiryResponse.read(inquiry)
        if (response.peripheralQualifier.toInt() != 0 || response.peripheralDeviceType.toInt() != 0) {
            throw IOException("unsupported PeripheralQualifier or PeripheralDeviceType")
        }
        transferCommand(ScsiTestUnitReady(cbwLun), ByteBuffer.allocate(0))

        val capacity = ByteBuffer.allocate(8)
        transferCommand(ScsiReadCapacity(cbwLun), capacity)
        capacity.clear()
        val c10 = ScsiReadCapacityResponse.read(capacity)
        if ((c10.logicalBlockAddress.toLong() and 0xffff_ffffL) == 0xffff_ffffL) {
            val buffer16 = ByteBuffer.allocate(ScsiReadCapacity16.RESPONSE_LENGTH)
            transferCommand(ScsiReadCapacity16(cbwLun), buffer16)
            buffer16.clear()
            val c16 = ScsiReadCapacity16Response.read(buffer16)
            blockSize = c16.blockLength
            blocks = c16.blockCount
        } else {
            blockSize = c10.blockLength
            blocks = c10.blockCount
        }
        Log.i(TAG, "UAS: $blocks blocks of $blockSize B")
    }

    @Synchronized
    @Throws(IOException::class)
    override fun read(deviceOffset: Long, buffer: ByteBuffer) {
        require(buffer.remaining() % blockSize == 0) { "buffer.remaining() must be multiple of blockSize!" }
        val command = if (needs16(deviceOffset, buffer.remaining())) {
            read16.apply { init(deviceOffset, buffer.remaining(), blockSize) }
        } else {
            read10.apply { init(deviceOffset.toInt(), buffer.remaining(), blockSize) }
        }
        transferCommand(command, buffer, fullLength = true)
        buffer.position(buffer.limit())
    }

    @Synchronized
    @Throws(IOException::class)
    override fun write(deviceOffset: Long, buffer: ByteBuffer) {
        require(buffer.remaining() % blockSize == 0) { "buffer.remaining() must be multiple of blockSize!" }
        val command = if (needs16(deviceOffset, buffer.remaining())) {
            write16.apply { init(deviceOffset, buffer.remaining(), blockSize) }
        } else {
            write10.apply { init(deviceOffset.toInt(), buffer.remaining(), blockSize) }
        }
        transferCommand(command, buffer, fullLength = true)
        buffer.position(buffer.limit())
    }

    private fun needs16(deviceOffset: Long, bytes: Int): Boolean {
        require(deviceOffset >= 0) { "negative block address $deviceOffset" }
        return deviceOffset + bytes / blockSize - 1 > 0xffff_ffffL
    }

    /** INQUIRY of this unit, one attempt and no reset: what [discoverLuns] asks each unit. */
    @Synchronized
    @Throws(IOException::class)
    fun inquireOnce(): ScsiInquiryResponse {
        val b = ByteBuffer.allocate(36)
        transferCommand(ScsiInquiry(36, cbwLun), b, attempts = 1, mayReset = false)
        b.clear()
        return ScsiInquiryResponse.read(b)
    }

    /** REPORT LUNS, one attempt and no reset: the units the drive lists. */
    @Synchronized
    @Throws(IOException::class)
    fun reportLunsOnce(): List<Int> {
        val b = ByteBuffer.allocate(REPORT_LUNS_BYTES)
        val moved = transferCommand(ScsiReportLuns(REPORT_LUNS_BYTES), b, attempts = 1, mayReset = false)
        return ScsiReportLuns.parse(b.array(), moved)
    }

    /**
     * Sends [command] with [buffer]'s remaining bytes as its data phase, retrying stalls,
     * timeouts and a busy drive; returns the bytes the data phase moved. [fullLength]: a short
     * data phase is an error (READ and WRITE); INQUIRY and the like may return less than they
     * were allowed. [attempts] overrides the budget; [mayReset] false keeps a timeout from
     * resetting the drive (LUN discovery, which runs before any data is written).
     */
    private fun transferCommand(
        command: CommandBlockWrapper,
        buffer: ByteBuffer,
        fullLength: Boolean = false,
        attempts: Int? = null,
        mayReset: Boolean = true,
    ): Int {
        val length = command.dCbwDataTransferLength
        val dataIn = command.direction == CommandBlockWrapper.Direction.IN
        require(length <= buffer.remaining()) { "$command needs $length bytes, the buffer has ${buffer.remaining()}" }
        val direct = buffer.hasArray()
        val array = if (length == 0) null else if (direct) buffer.array() else ByteArray(length)
        val offset = if (direct) buffer.arrayOffset() + buffer.position() else 0
        if (array != null && !direct && !dataIn) buffer.duplicate().get(array, 0, length)

        val failures = mutableListOf<String>()
        var last: IOException? = null
        val budget = attempts ?: initTransferAttempts?.takeIf { initializing }?.coerceIn(1, MAX_ATTEMPTS) ?: MAX_ATTEMPTS
        for (attempt in 0 until budget) {
            val tag = transport.lastTag % maxTag + 1
            transport.lastTag = tag
            try {
                val result = transport.exchange(
                    tag, UasIu.command(tag, lun, command),
                    array, offset, length, dataIn, status, TIMEOUT_MS)
                val st = UasIu.status(status, result.statusLength)
                if (st.tag != tag) throw IOException("UAS: status for tag ${st.tag}, expected $tag")
                when (st.scsiStatus) {
                    UasIu.STATUS_GOOD -> {
                        if (fullLength && result.dataLength != length) {
                            throw IOException("UAS: $command moved ${result.dataLength} of $length bytes")
                        }
                        if (array != null && !direct && dataIn) buffer.duplicate().put(array, 0, result.dataLength)
                        if (failures.isNotEmpty()) UsbDiagnostics.report("libaums: UAS $command recovered after ${summary(failures)}")
                        return result.dataLength
                    }
                    UasIu.STATUS_CHECK_CONDITION -> {
                        try {
                            checkSense(st.sense)
                            // NO SENSE or RECOVERED ERROR: the command completed, if all its data
                            // moved. A short one is asked again rather than accepted with the
                            // rest of the buffer unread (or unwritten); Bulk-Only never accepts it.
                            if (fullLength && result.dataLength != length) {
                                failures += "NO SENSE or RECOVERED ERROR with ${result.dataLength} of $length bytes"
                                Thread.sleep(100)
                                continue
                            }
                            if (array != null && !direct && dataIn) buffer.duplicate().put(array, 0, result.dataLength)
                            return result.dataLength
                        } catch (e: NotReadyTryAgain) {
                            failures += "${e.javaClass.simpleName}: ${e.message}"
                            Thread.sleep(100)
                            continue
                        }
                    }
                    UasIu.STATUS_BUSY, UasIu.STATUS_TASK_SET_FULL -> {
                        failures += "SCSI status 0x%02x".format(st.scsiStatus)
                        Thread.sleep(100)
                        continue
                    }
                    else -> throw IOException("UAS: $command returned SCSI status 0x%02x".format(st.scsiStatus))
                }
            } catch (e: UasStall) {
                failures += "${e.message}"
                last = e
                try { transport.clearHalt(e.endpointAddress) } catch (c: IOException) { failures += "clear halt: ${c.message}" }
            } catch (e: UasTimeout) {
                failures += "${e.message}"
                last = e
                // Not while init runs: the opener's short budget handles a drive that does not
                // answer then, and a reset there races Android's uas driver (#304).
                if (mayReset && !initializing && attempt + 1 < budget) {
                    try {
                        transport.resetDevice()
                        resets++
                        failures += "reset"
                    } catch (r: IOException) {
                        // The timed-out command may still be running in the drive; sending
                        // it again on a new tag could let the old WRITE land after a newer
                        // one. Give up and leave the recovery to the caller.
                        failures += "reset failed: ${r.message}"
                        UsbDiagnostics.report("libaums: UAS $command gave up after ${summary(failures)}")
                        throw TransportGaveUp("UAS: the device reset after a timeout failed: ${r.message}", r)
                    }
                }
            }
        }
        UsbDiagnostics.report("libaums: UAS $command gave up after ${summary(failures)}")
        throw TransportGaveUp(
            "MAX_RECOVERY_ATTEMPTS Exceeded while trying to transfer command to device, please reattach device and try again",
            last)
    }

    private fun summary(failures: List<String>) = "${failures.size} failed attempt(s): " +
        failures.groupingBy { it }.eachCount().entries.joinToString("; ") { (m, n) -> if (n > 1) "$m (x$n)" else m }

    companion object {
        private const val TAG = "UasBlockDevice"
        const val MAX_ATTEMPTS = 6
        const val TIMEOUT_MS = 5000
        /** At most this many tags (and so streams) in rotation; one command runs at a time. */
        const val MAX_TAGS = 16
        /** One SuperSpeed packet; a Sense IU is at most 16 + 252 bytes. */
        const val STATUS_BUFFER = 1024
        /** Room for 32 LUNs in a REPORT LUNS answer. */
        private const val REPORT_LUNS_BYTES = 8 + 8 * 32
        /** At most this many units: GET MAX LUN, which Bulk-Only uses, allows 16; readers have 1 to 4. */
        const val MAX_LUNS = 8

        /**
         * The units of a UAS drive, as Linux's SCSI scan finds them: REPORT LUNS when LUN 0's
         * INQUIRY says SCSI-3 or later, and otherwise, or when that fails or lists none, an
         * INQUIRY of LUN 1, 2, ... up to [max], stopping at the first that does not answer or
         * says no unit can be attached there. [0] if LUN 0 does not answer either, so a single
         * drive opens as before. The LUNs are as ScsiReportLuns.parse gives them.
         *
         * A command that times out ends the discovery with what was found so far, and the
         * drive is not reset (review of PR #1). Linux resets it here and then goes on asking,
         * but Linux owns the device. On Android a reset hands the drive back to the uas driver,
         * which binds it again during the reset, and claiming it straight back is the race
         * #304 is about; [init] avoids resets for that reason too. The command that timed out
         * may still be in the drive, and its late answer would carry its tag: the tags are
         * the connection's ([UasTransport.lastTag]), so the next command uses another one, and
         * a READ or WRITE accepts only a full-length answer. Linux also stops a sequential
         * scan at the first unit that does not answer. A drive that hangs on REPORT LUNS
         * (Linux's NO_REPORT_LUNS quirk, Seagate 0bc2:331a) therefore opens as one unit.
         *
         * With fewer than two streams the tag cannot change, so then the drive is still reset
         * after a timeout, before any data moves.
         */
        @JvmStatic
        fun discoverLuns(transport: UasTransport, max: Int = MAX_LUNS, log: (String) -> Unit = {}): List<Int> {
            var timedOut: String? = null
            fun <T> once(what: String, body: () -> T): T? = try {
                body()
            } catch (e: IOException) {
                if (e is UasTimeout || e.cause is UasTimeout) timedOut = what
                log("UAS: $what: ${e.message}")
                null
            }
            try {
                val lun0 = once("INQUIRY of LUN 0") { UasBlockDevice(transport, 0).inquireOnce() } ?: return listOf(0)
                // The ANSI version in INQUIRY byte 2; Linux sends REPORT LUNS from 3 (SCSI-3) on.
                val version = lun0.spcVersion.toInt() and 0x0F
                log("UAS: LUN discovery: LUN 0's INQUIRY says ANSI version $version; " +
                    if (version >= 3) "asking REPORT LUNS" else "asking each LUN in turn")
                if (version >= 3) {
                    val listed = once("REPORT LUNS") { UasBlockDevice(transport, 0).reportLunsOnce() }
                    if (timedOut != null) return listOf(0)
                    if (listed != null) log("UAS: REPORT LUNS lists " +
                        (listed.joinToString { ScsiReportLuns.describe(it) }.ifEmpty { "nothing" }))
                    listed?.filter { ScsiReportLuns.unit(it) < max }?.takeIf { it.isNotEmpty() }?.let { return it }
                }
                val found = mutableListOf(0)
                for (lun in 1 until max) {
                    val r = once("INQUIRY of LUN $lun") { UasBlockDevice(transport, lun).inquireOnce() } ?: break
                    // Peripheral qualifier 3: no unit can be attached at this LUN.
                    if ((r.peripheralQualifier.toInt() and 0xFF) ushr 5 == 3) break
                    found += lun
                }
                return found
            } finally {
                timedOut?.let { what ->
                    if (transport.streams < 2) {
                        log("UAS: LUN discovery: the $what timed out with ${transport.streams} stream, so the " +
                            "next command would reuse its tag; resetting the drive")
                        try { transport.resetDevice() } catch (e: IOException) { log("UAS: reset after LUN discovery: ${e.message}") }
                    } else {
                        log("UAS: LUN discovery stopped: the $what timed out (tag ${transport.lastTag}); not resetting, " +
                            "the next command uses tag ${transport.lastTag % minOf(transport.streams, MAX_TAGS) + 1} " +
                            "of ${transport.streams} streams")
                    }
                }
            }
        }

        /**
         * Throws the SenseException [sense] describes, or returns for NO SENSE and
         * RECOVERED ERROR. Descriptor-format sense (0x72/0x73) is turned into the fixed
         * format ScsiRequestSenseResponse reads; the key and codes are what it uses.
         */
        fun checkSense(sense: ByteArray) {
            if (sense.isEmpty()) throw IOException("UAS: CHECK CONDITION without sense data")
            val fixed = ByteArray(18)
            when (sense[0].toInt() and 0x7F) {
                0x72, 0x73 -> {
                    fixed[0] = 0x70
                    if (sense.size > 1) fixed[2] = sense[1]
                    if (sense.size > 2) fixed[12] = sense[2]
                    if (sense.size > 3) fixed[13] = sense[3]
                }
                else -> System.arraycopy(sense, 0, fixed, 0, minOf(sense.size, 18))
            }
            // checkResponseForError ends in a generic throw even for these two keys.
            val key = fixed[2].toInt() and 0x0F
            if (key == ScsiRequestSenseResponse.NO_SENSE || key == ScsiRequestSenseResponse.RECOVERED_ERROR) return
            ScsiRequestSenseResponse.read(ByteBuffer.wrap(fixed)).checkResponseForError()
        }
    }
}
