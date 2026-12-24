package app.fayaz.otgmaster.veracrypt

import app.fayaz.otgmaster.block.RawBlockDevice
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Random

/**
 * `classifyCandidate` used to return VERACRYPT for anything that was not LUKS.
 * A VeraCrypt header is indistinguishable from random data without the password,
 * so that guess is unavoidable for an *unidentifiable* volume — but it was also
 * applied to plain partitions whose first sector says plainly what they are.
 *
 * The visible symptom on drive D: its NTFS partition appeared in the unlock
 * picker tagged VERACRYPT, and the benchmark's auto-mount ran 16,000 PBKDF2
 * iterations against the string "NTFS    " before reporting a failed unlock.
 */
class ContainerClassificationTest {

    /** Reads of any block in [failing] throw, as a bad sector does. */
    private class MemoryDevice(private val data: ByteArray, private val failing: LongRange = LongRange.EMPTY) : RawBlockDevice {
        override val blockSize = 512
        override val blockCount = (data.size / 512).toLong()
        override fun readBlocks(startBlock: Long, blockCount: Int): ByteArray {
            if (startBlock <= failing.last && failing.first < startBlock + blockCount)
                throw java.io.IOException("unreadable sector at $startBlock")
            val off = (startBlock * 512).toInt()
            return data.copyOfRange(off, off + blockCount * 512)
        }
        override fun writeBlocks(startBlock: Long, data: ByteArray) = throw UnsupportedOperationException()
        override fun close() {}
    }

    /** Partition starts, in sectors — one per fixture below. */
    private val ntfsAt = 2048L
    private val ext4At = 4096L
    private val luks1At = 6144L
    private val randomAt = 8192L

    private fun buildDevice(failing: LongRange = LongRange.EMPTY): MemoryDevice {
        val disk = ByteArray(10240 * 512)

        // MBR: four primary entries, 2048 sectors each.
        fun entry(index: Int, type: Int, firstLba: Long) {
            val o = 446 + index * 16
            disk[o + 4] = type.toByte()
            for (b in 0..3) disk[o + 8 + b] = ((firstLba shr (8 * b)) and 0xFF).toByte()
            for (b in 0..3) disk[o + 12 + b] = ((2048L shr (8 * b)) and 0xFF).toByte()
        }
        entry(0, 0x07, ntfsAt)
        entry(1, 0x83, ext4At)
        entry(2, 0x83, luks1At)
        entry(3, 0x83, randomAt)
        disk[510] = 0x55.toByte()
        disk[511] = 0xAA.toByte()

        // NTFS: jump instruction then the OEM name at byte 3, boot signature at 510.
        val n = (ntfsAt * 512).toInt()
        disk[n] = 0xEB.toByte(); disk[n + 1] = 0x52; disk[n + 2] = 0x90.toByte()
        "NTFS    ".toByteArray(Charsets.US_ASCII).copyInto(disk, n + 3)
        disk[n + 510] = 0x55.toByte(); disk[n + 511] = 0xAA.toByte()

        // ext4: superblock magic 0xEF53 at byte 1080, EXTENTS incompat flag at 1120.
        // This is the case that needs four sectors read rather than one.
        val e = (ext4At * 512).toInt()
        disk[e + 1080] = 0x53; disk[e + 1081] = 0xEF.toByte()
        disk[e + 1120] = 0x40

        // LUKS1: "LUKS" 0xBA 0xBE, then the version as a big-endian u16.
        val l = (luks1At * 512).toInt()
        "LUKS".toByteArray(Charsets.US_ASCII).copyInto(disk, l)
        disk[l + 4] = 0xBA.toByte(); disk[l + 5] = 0xBE.toByte()
        disk[l + 6] = 0x00; disk[l + 7] = 0x01

        // Unidentifiable: what a real VeraCrypt header looks like from outside.
        val r = (randomAt * 512).toInt()
        val rnd = ByteArray(2048)
        Random(42).nextBytes(rnd)
        rnd.copyInto(disk, r)

        return MemoryDevice(disk, failing)
    }

    private fun typeAt(startBlock: Long): ContainerType =
        VeraCryptUnlocker().probeCandidates(buildDevice())
            .single { it.startBlock == startBlock }
            .containerType

    @Test
    fun anNtfsPartitionIsNotClassifiedAsVeraCrypt() {
        assertEquals(ContainerType.UNENCRYPTED, typeAt(ntfsAt))
    }

    @Test
    fun anExt4PartitionIsNotClassifiedAsVeraCrypt() {
        // Regression guard for the read length: the ext4 magic is at byte 1080,
        // so a one-sector probe cannot see it and falls through to VERACRYPT.
        assertEquals(ContainerType.UNENCRYPTED, typeAt(ext4At))
    }

    @Test
    fun aLuks1PartitionIsStillDetected() {
        assertEquals(ContainerType.LUKS1, typeAt(luks1At))
    }

    @Test
    fun anUnidentifiablePartitionRemainsTheVeraCryptGuess() {
        // Random data is exactly what an encrypted VeraCrypt header looks like,
        // so VERACRYPT stays the residual answer. Narrowing this to UNKNOWN
        // would make every real VeraCrypt volume unopenable.
        assertEquals(ContainerType.VERACRYPT, typeAt(randomAt))
    }

    /**
     * Btrfs keeps its first 64 KiB empty and its superblock after them. A four-sector probe saw
     * only zeros, so a Btrfs partition was offered for unlocking as VeraCrypt and never mounted.
     */
    @Test
    fun aBtrfsPartitionIsNotClassifiedAsVeraCrypt() {
        val disk = ByteArray(4096 * 512)
        val start = 2048
        val o = 446
        disk[o + 4] = 0x83.toByte()
        for (b in 0..3) disk[o + 8 + b] = ((start shr (8 * b)) and 0xFF).toByte()
        for (b in 0..3) disk[o + 12 + b] = ((2048 shr (8 * b)) and 0xFF).toByte()
        disk[510] = 0x55.toByte(); disk[511] = 0xAA.toByte()
        "_BHRfS_M".toByteArray(Charsets.US_ASCII).copyInto(disk, start * 512 + 0x10040)
        val device = MemoryDevice(disk)
        val c = VeraCryptUnlocker().probeCandidates(device).single()
        assertEquals(ContainerType.UNENCRYPTED, c.containerType)
        assertEquals("Btrfs", app.fayaz.otgmaster.fs.PlainPartitions.detect(device, listOf(c)).single().filesystemName)
    }

    /**
     * The read at 64 KiB for Btrfs is optional. When it fails, what the first four sectors say
     * still decides: a LUKS header is LUKS, and an unidentifiable volume stays the VeraCrypt
     * guess, rather than both becoming UNKNOWN and dropping out of the unlock form.
     */
    @Test
    fun aFailedBtrfsProbeKeepsWhatTheFirstSectorsSay() {
        fun probeOf(start: Long) = start + 0x10000 / 512
        val luks = VeraCryptUnlocker().probeCandidates(buildDevice(probeOf(luks1At)..probeOf(luks1At) + 7))
        assertEquals(ContainerType.LUKS1, luks.single { it.startBlock == luks1At }.containerType)
        val random = VeraCryptUnlocker().probeCandidates(buildDevice(probeOf(randomAt)..probeOf(randomAt) + 7))
        assertEquals(ContainerType.VERACRYPT, random.single { it.startBlock == randomAt }.containerType)
    }

    /**
     * A partition too small to hold a Btrfs superblock: the bytes 64 KiB into it belong to what
     * follows, and a Btrfs signature there must not make it a plain Btrfs partition.
     */
    @Test
    fun theBtrfsProbeStaysInsideASmallPartition() {
        val disk = ByteArray(4096 * 512)
        val start = 2048
        val length = 32   // sectors: 16 KiB, so 64 KiB in is outside it
        val o = 446
        disk[o + 4] = 0x83.toByte()
        for (b in 0..3) disk[o + 8 + b] = ((start shr (8 * b)) and 0xFF).toByte()
        for (b in 0..3) disk[o + 12 + b] = ((length shr (8 * b)) and 0xFF).toByte()
        disk[510] = 0x55.toByte(); disk[511] = 0xAA.toByte()
        "_BHRfS_M".toByteArray(Charsets.US_ASCII).copyInto(disk, start * 512 + 0x10040)
        val device = MemoryDevice(disk)
        val c = VeraCryptUnlocker().probeCandidates(device).single()
        assertEquals(ContainerType.VERACRYPT, c.containerType)
        assertEquals(emptyList<Any>(), app.fayaz.otgmaster.fs.PlainPartitions.detect(device, listOf(c.copy(containerType = ContainerType.UNENCRYPTED))))
    }

    @Test
    fun allFourPartitionsAreStillEnumerated() {
        assertEquals(4, VeraCryptUnlocker().probeCandidates(buildDevice()).size)
    }
}
