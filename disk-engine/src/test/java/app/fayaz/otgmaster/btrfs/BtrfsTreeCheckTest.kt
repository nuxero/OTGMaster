package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.block.RawBlockDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.zip.GZIPInputStream

/**
 * What the reader checks of a tree node beyond its checksum, address and filesystem ID, on the
 * committed zlib fixture (so these run everywhere, without mkfs.btrfs): the generation its parent
 * names, its level, that no node is met twice in one walk, and that a copy the device cannot read
 * is passed over like one that fails its checksum. The fixture's metadata is DUP, so the root
 * tree's root node has two copies on the device.
 */
class BtrfsTreeCheckTest {

    /** The fixture in memory; reads touching any byte in [failing] throw. */
    private class MemoryDevice(val data: ByteArray, val failing: List<LongRange> = emptyList()) : RawBlockDevice {
        override val blockSize = 512
        override val blockCount = (data.size / 512).toLong()
        override fun readBlocks(startBlock: Long, blockCount: Int): ByteArray {
            val from = startBlock * 512
            val to = (startBlock + blockCount) * 512 - 1
            if (failing.any { from <= it.last && it.first <= to }) throw IOException("unreadable sector at $from")
            return data.copyOfRange(from.toInt(), (to + 1).toInt())
        }
        override fun writeBlocks(startBlock: Long, data: ByteArray) = throw IOException("read-only")
        override fun close() {}
    }

    private val image = GZIPInputStream(javaClass.classLoader!!.getResourceAsStream("btrfs/zlib.img.gz")!!).use { it.readBytes() }
    private val sb = BtrfsVolume.open(MemoryDevice(image)).superblock
    private val nodeSize = sb.nodeSize

    /** Where the copies of the root tree's root node are on the device: two, as metadata is DUP. */
    private val copies: List<Int> = (0 until image.size - nodeSize step 4096)
        .filter { BtrfsBytes.u64(image, it + 0x30) == sb.root && sb.checksum.matches(image.copyOfRange(it, it + nodeSize)) }
        .also { assertEquals("copies of the root tree's root node", 2, it.size) }

    private fun mountReads(data: ByteArray, failing: List<LongRange> = emptyList()) {
        val fs = BtrfsFileSystem.mount(MemoryDevice(data, failing))
        try {
            assertEquals(listOf("inline.txt", "text.txt"), fs.rootDirectory.list().sorted())
        } finally {
            fs.unmount()
        }
    }

    /** [data] with the node at [at] rewritten by [edit] and its checksum made to hold again. */
    private fun rewrite(data: ByteArray, at: Int, edit: (ByteArray) -> Unit): ByteArray {
        val n = data.copyOfRange(at, at + nodeSize)
        edit(n)
        val sum = sb.checksum.compute(n, CSUM_FIELD, nodeSize - CSUM_FIELD)
        System.arraycopy(sum, 0, n, 0, sum.size)
        return data.copyOf().also { System.arraycopy(n, 0, it, at, nodeSize) }
    }

    private fun putU64(b: ByteArray, at: Int, v: Long) { for (i in 0 until 8) b[at + i] = (v ushr (8 * i)).toByte() }
    private fun putU32(b: ByteArray, at: Int, v: Int) { for (i in 0 until 4) b[at + i] = (v ushr (8 * i)).toByte() }

    /** An older root node: an empty leaf from the previous generation, with a valid checksum. */
    private fun stale(n: ByteArray) {
        putU64(n, GENERATION, sb.generation - 1)
        putU32(n, NRITEMS, 0)
    }

    @Test
    fun aCopyFromAnEarlierGenerationIsPassedOverForTheCurrentOne() {
        // Accepted, the first copy is an empty root tree and the default subvolume is missing.
        mountReads(rewrite(image, copies[0], ::stale))
    }

    @Test
    fun aCopyAtTheWrongLevelIsPassedOverForTheOther() {
        // Checksum, address, filesystem and generation all hold; only the level its parent
        // (here the superblock) names does not. It used to be accepted, cached, and then
        // refused, without the second copy being read.
        mountReads(rewrite(image, copies[0]) { n -> n[LEVEL] = 1 })
    }

    @Test
    fun twoCopiesAtTheWrongLevelAreAnError() {
        val data = copies.fold(image) { d, at -> rewrite(d, at) { n -> n[LEVEL] = 1 } }
        val e = assertThrows(IOException::class.java) { mountReads(data) }
        assertTrue(e.message, e.message!!.contains("is level 1, not 0"))
    }

    @Test
    fun twoCopiesFromAnEarlierGenerationAreAnError() {
        val data = rewrite(rewrite(image, copies[0], ::stale), copies[1], ::stale)
        val e = assertThrows(IOException::class.java) { mountReads(data) }
        assertTrue(e.message, e.message!!.contains("generation"))
    }

    @Test(timeout = 10_000)
    fun aNodeReferencedOverAndOverIsRefusedAtOnce() {
        // The root node becomes an internal node whose 400 children are all itself. Before the
        // check, only the depth limit stopped this; with pointers to a real leaf instead, each
        // level multiplied the visits by 400.
        val data = copies.fold(image) { d, at ->
            rewrite(d, at) { n ->
                n[LEVEL] = 1
                putU32(n, NRITEMS, 400)
                for (i in 0 until 400) {
                    val p = HEADER_SIZE + i * KEY_PTR_SIZE
                    java.util.Arrays.fill(n, p, p + KEY_PTR_SIZE, 0)
                    putU64(n, p, i.toLong())                                 // key objectid, ascending
                    putU64(n, p + BtrfsKey.SIZE, sb.root)                    // block pointer: itself
                    putU64(n, p + BtrfsKey.SIZE + 8, sb.generation)
                }
            }
        }
        // As the root it is level 1 now; the superblock says level 0, which alone is refused.
        val e0 = assertThrows(IOException::class.java) { mountReads(data) }
        assertTrue(e0.message, e0.message!!.contains("is level 1, not 0"))
        // With the superblock agreeing, the walk meets the node again as its own child.
        val e = assertThrows(IOException::class.java) { mountReads(withRootLevel(data, 1)) }
        assertTrue(e.message, e.message!!.contains("referenced twice"))
    }

    /** [data] with the primary superblock's root tree level set to [level], its checksum made to hold. */
    private fun withRootLevel(data: ByteArray, level: Int): ByteArray {
        val at = 0x10000
        val b = data.copyOfRange(at, at + BtrfsVolume.SUPERBLOCK_SIZE)
        b[SB_ROOT_LEVEL] = level.toByte()
        val sum = sb.checksum.compute(b, CSUM_FIELD, b.size - CSUM_FIELD)
        System.arraycopy(sum, 0, b, 0, sum.size)
        return data.copyOf().also { System.arraycopy(b, 0, it, at, b.size) }
    }

    @Test
    fun anUnreadableFirstCopyIsReadFromTheSecond() {
        val first = copies[0].toLong()
        mountReads(image, listOf(first until first + nodeSize))
    }

    @Test
    fun twoUnreadableCopiesAreTheDevicesError() {
        val e = assertThrows(IOException::class.java) {
            mountReads(image, copies.map { it.toLong() until it.toLong() + nodeSize })
        }
        assertTrue(e.message, e.message!!.contains("unreadable sector"))
    }

    @Test
    fun anUnreadablePrimarySuperblockOpensFromItsCopy() {
        // The fixture is 101 MiB, so it has the copy at 64 MiB.
        mountReads(image, listOf(0x10000L until 0x11000L))
    }

    @Test
    fun noReadableSuperblockKeepsTheReadErrorAsItsCause() {
        val e = assertThrows(IOException::class.java) {
            mountReads(image, listOf(0x10000L until 0x11000L, 0x4000000L until 0x4001000L))
        }
        assertNotNull(e.cause)
        assertTrue(e.cause!!.message, e.cause!!.message!!.contains("unreadable sector"))
    }

    companion object {
        private const val CSUM_FIELD = 0x20
        private const val GENERATION = 0x50
        private const val NRITEMS = 0x60
        private const val LEVEL = 0x64
        private const val HEADER_SIZE = 0x65
        private const val KEY_PTR_SIZE = 33
        private const val SB_ROOT_LEVEL = 0xC6
    }
}
