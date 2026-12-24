package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.block.RawBlockDevice
import java.io.IOException
import java.util.TreeMap

/**
 * The structure of a single-device Btrfs volume, read-only: the superblock, the map from the
 * logical addresses every tree uses to bytes on the device (the chunk tree), and walks over any
 * tree's items in key order. Every tree node's checksum, address, filesystem ID, and the
 * generation and level its parent names, are checked as it is read, so a wrong mapping, a
 * damaged node or one left from an earlier transaction is an error rather than wrong data;
 * a walk that meets a node twice is refused.
 *
 * Not thread-safe: [BtrfsFileSystem] serialises every call.
 */
internal class BtrfsVolume private constructor(
    private val device: RawBlockDevice,
    val superblock: Superblock,
) {
    private val chunks = TreeMap<Long, Chunk>()

    /** Recently read nodes by logical address, about 8 MiB of them. */
    private val nodes = object : LinkedHashMap<Long, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>) =
            size > maxOf(16, NODE_CACHE_BYTES / superblock.nodeSize)
    }

    /** One item a walk visits: its key, and [size] bytes of [leaf] at [offset]. */
    class Item(val key: BtrfsKey, val leaf: ByteArray, val offset: Int, val size: Int)

    /**
     * A tree's root node at [bytenr], with the [generation] and [level] whatever points to it
     * (the superblock, or a root item) says it has. A node is only accepted at the generation
     * its parent names, as Linux's parent transid check does: a copy left from an earlier
     * transaction can still pass its checksum, address and filesystem ID.
     */
    class Tree(val bytenr: Long, val generation: Long, val level: Int)

    // ---- Addresses ----------------------------------------------------------------------

    private class Stripe(val devId: Long, val offset: Long)

    private class Chunk(val start: Long, val length: Long, val type: Long, val stripeLength: Long,
                        val subStripes: Int, val stripes: List<Stripe>)

    private fun addChunk(start: Long, b: ByteArray, i: Int, limit: Int): Int {
        if (i + CHUNK_ITEM_SIZE > limit) throw damaged("a chunk item is cut short")
        val count = BtrfsBytes.u16(b, i + 44)
        val size = CHUNK_ITEM_SIZE + STRIPE_SIZE * count
        if (count == 0 || i + size > limit) throw damaged("a chunk item has $count stripes")
        val stripes = (0 until count).map { s ->
            val o = i + CHUNK_ITEM_SIZE + STRIPE_SIZE * s
            Stripe(BtrfsBytes.u64(b, o), BtrfsBytes.u64(b, o + 8))
        }
        val type = BtrfsBytes.u64(b, i + 24)
        if (type and (RAID5 or RAID6) != 0L) throw IOException("Btrfs RAID5 and RAID6 are not supported")
        chunks[start] = Chunk(start, BtrfsBytes.u64(b, i), type, BtrfsBytes.u64(b, i + 16),
            BtrfsBytes.u16(b, i + 46), stripes)
        return size
    }

    /** Where [logical] is on the device, and how many of the next [length] bytes follow it there. */
    private fun map(logical: Long, length: Long): Pair<Long, Long> {
        val c = chunks.floorEntry(logical)?.value
        if (c == null || logical - c.start >= c.length) throw damaged("no chunk holds logical address $logical")
        val off = logical - c.start
        val inChunk = minOf(length, c.length - off)
        val mine = superblock.devId
        if (c.type and (RAID0 or RAID10) == 0L) {
            // Single, DUP and the RAID1 family: every stripe holds the whole chunk.
            val s = c.stripes.firstOrNull { it.devId == mine } ?: throw notHere(c)
            return (s.offset + off) to inChunk
        }
        if (c.stripeLength <= 0) throw damaged("a striped chunk has stripe length ${c.stripeLength}")
        val stripeNr = off / c.stripeLength
        val stripeOff = off % c.stripeLength
        val run = minOf(inChunk, c.stripeLength - stripeOff)
        val n = c.stripes.size
        val (first, copies, row) = if (c.type and RAID10 != 0L) {
            val sub = c.subStripes.coerceAtLeast(1)
            val factor = (n / sub).coerceAtLeast(1)
            Triple(((stripeNr % factor) * sub).toInt(), sub, stripeNr / factor)
        } else {
            Triple((stripeNr % n).toInt(), 1, stripeNr / n)
        }
        val s = (first until minOf(n, first + copies)).map { c.stripes[it] }.firstOrNull { it.devId == mine }
            ?: throw notHere(c)
        return (s.offset + row * c.stripeLength + stripeOff) to run
    }

    /**
     * Every copy of the [length] bytes at [logical] on this device, when one run holds them all:
     * two for DUP (a single drive's metadata, by default), one otherwise.
     */
    private fun copies(logical: Long, length: Int): List<Long> {
        val c = chunks.floorEntry(logical)?.value
        if (c != null && c.type and (RAID0 or RAID10) == 0L && logical - c.start + length <= c.length) {
            val mine = c.stripes.filter { it.devId == superblock.devId }
            if (mine.size > 1) return mine.map { it.offset + (logical - c.start) }
        }
        return listOf(-1L)   // read through [map]
    }

    private fun notHere(c: Chunk) =
        IOException("Btrfs chunk at ${c.start} is on another device of this filesystem")

    /** [length] bytes at [logical] into [dst] from [dstOffset]. */
    fun read(logical: Long, dst: ByteArray, dstOffset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val (physical, run) = map(logical + done, (length - done).toLong())
            readPhysical(physical, dst, dstOffset + done, run.toInt())
            done += run.toInt()
        }
    }

    fun read(logical: Long, length: Int): ByteArray = ByteArray(length).also { read(logical, it, 0, length) }

    private fun readPhysical(pos: Long, dst: ByteArray, dstOffset: Int, length: Int) =
        readDevice(device, pos, dst, dstOffset, length)

    // ---- Trees --------------------------------------------------------------------------

    /**
     * The node at [logical], checked, which its parent says is from [generation] and at [level]
     * (-1: any); from its second copy, as Linux does, when the first fails a check or cannot be
     * read. The level is one of those checks, as in Linux's btrfs_tree_parent_check, so a DUP
     * copy at the wrong level is passed over for the other; a cached node is held to it too.
     */
    fun node(logical: Long, generation: Long, level: Int = -1): ByteArray {
        nodes[logical]?.let {
            if (BtrfsBytes.u64(it, GENERATION) == generation && (level < 0 || BtrfsBytes.u8(it, LEVEL) == level)) return it
        }
        val size = superblock.nodeSize
        var problem = ""
        var readError: IOException? = null
        for (physical in copies(logical, size)) {
            val n = if (physical < 0) read(logical, size) else try {
                ByteArray(size).also { readPhysical(physical, it, 0, size) }
            } catch (e: IOException) {
                readError = e   // a bad sector under one DUP copy: the other may still read
                continue
            }
            problem = when {
                !superblock.checksum.matches(n) -> "the tree node at $logical fails its checksum"
                BtrfsBytes.u64(n, 0x30) != logical -> "the tree node at $logical says it is at ${BtrfsBytes.u64(n, 0x30)}"
                !n.copyOfRange(0x20, 0x30).contentEquals(superblock.metadataUuid) -> "the tree node at $logical belongs to another filesystem"
                BtrfsBytes.u64(n, GENERATION) != generation ->
                    "the tree node at $logical is from generation ${BtrfsBytes.u64(n, GENERATION)}, not $generation"
                level >= 0 && BtrfsBytes.u8(n, LEVEL) != level ->
                    "the tree node at $logical is level ${BtrfsBytes.u8(n, LEVEL)}, not $level"
                else -> { nodes[logical] = n; return n }
            }
        }
        // No copy read: the device's own error. Some copy read but failed a check: damage.
        if (problem.isEmpty()) throw readError ?: damaged("the tree node at $logical has no copy")
        throw IOException("Btrfs volume is damaged: $problem", readError)
    }

    /**
     * [at] has not been met before in this walk, checked before its node is read. In one tree
     * every node has one parent; a node met twice is a loop or a crafted image whose repeated
     * pointers would make a walk take exponential time. The node's level is checked by [node],
     * with the other replica checks.
     */
    private fun firstVisit(at: Long, seen: MutableSet<Long>) {
        if (!seen.add(at)) throw damaged("the tree node at $at is referenced twice in one tree")
    }

    /**
     * Visits the items of the tree rooted at [root] from the first whose key is at least [from],
     * in key order, while [visit] returns true.
     */
    fun walk(root: Tree, from: BtrfsKey, visit: (Item) -> Boolean) {
        walkNode(root.bytenr, root.generation, root.level, from, visit, 0, HashSet())
    }

    private fun walkNode(at: Long, generation: Long, expectedLevel: Int, from: BtrfsKey, visit: (Item) -> Boolean,
                         depth: Int, seen: MutableSet<Long>): Boolean {
        if (depth > MAX_LEVEL) throw damaged("a tree is deeper than $MAX_LEVEL levels")
        firstVisit(at, seen)
        val n = node(at, generation, expectedLevel)
        val count = BtrfsBytes.u32(n, 0x60).toInt()
        val level = BtrfsBytes.u8(n, LEVEL)
        if (level == 0) {
            if (count < 0 || HEADER_SIZE + count.toLong() * LEAF_ITEM_SIZE > n.size) throw damaged("a leaf at $at claims $count items")
            var i = firstAtLeast(count, from) { BtrfsKey.read(n, HEADER_SIZE + it * LEAF_ITEM_SIZE) }
            while (i < count) {
                if (!visit(leafItem(n, at, i))) return false
                i++
            }
            return true
        }
        if (count <= 0 || HEADER_SIZE + count.toLong() * KEY_PTR_SIZE > n.size) throw damaged("a node at $at claims $count children")
        // The last child whose first key is at or before [from]; the first child if none is.
        val firstAfter = firstAtLeast(count, from) { BtrfsKey.read(n, HEADER_SIZE + it * KEY_PTR_SIZE) }
        var i = if (firstAfter < count && BtrfsKey.read(n, HEADER_SIZE + firstAfter * KEY_PTR_SIZE) == from) firstAfter
            else (firstAfter - 1).coerceAtLeast(0)
        while (i < count) {
            val p = HEADER_SIZE + i * KEY_PTR_SIZE + BtrfsKey.SIZE
            if (!walkNode(BtrfsBytes.u64(n, p), BtrfsBytes.u64(n, p + 8), level - 1, from, visit, depth + 1, seen)) return false
            i++
        }
        return true
    }

    /** The first of [count] sorted keys at or after [from], or [count]. */
    private inline fun firstAtLeast(count: Int, from: BtrfsKey, key: (Int) -> BtrfsKey): Int {
        var lo = 0
        var hi = count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (key(mid) < from) lo = mid + 1 else hi = mid
        }
        return lo
    }

    /** The item with exactly [key] in the tree at [root], or null. */
    fun find(root: Tree, key: BtrfsKey): Item? {
        var found: Item? = null
        walk(root, key) { if (it.key == key) found = it; false }
        return found
    }

    /** The first item in the tree at [root] with [objectId] and [type], whatever its offset. */
    fun first(root: Tree, objectId: Long, type: Int): Item? {
        var found: Item? = null
        walk(root, BtrfsKey(objectId, type, 0)) {
            if (it.key.objectId == objectId && it.key.type == type) found = it
            false
        }
        return found
    }

    /** The last item at or before [key] in the tree at [root], or null; one descent of the tree. */
    fun floor(root: Tree, key: BtrfsKey): Item? = floorNode(root.bytenr, root.generation, root.level, key, 0, HashSet())

    private fun floorNode(at: Long, generation: Long, expectedLevel: Int, key: BtrfsKey, depth: Int,
                          seen: MutableSet<Long>): Item? {
        if (depth > MAX_LEVEL) throw damaged("a tree is deeper than $MAX_LEVEL levels")
        firstVisit(at, seen)
        val n = node(at, generation, expectedLevel)
        val count = BtrfsBytes.u32(n, 0x60).toInt()
        val level = BtrfsBytes.u8(n, LEVEL)
        val leaf = level == 0
        val stride = if (leaf) LEAF_ITEM_SIZE else KEY_PTR_SIZE
        if (count < 0 || HEADER_SIZE + count.toLong() * stride > n.size) throw damaged("a tree node at $at claims $count entries")
        val i = firstAtLeast(count, key) { BtrfsKey.read(n, HEADER_SIZE + it * stride) }
        val last = if (i < count && BtrfsKey.read(n, HEADER_SIZE + i * stride) == key) i else i - 1
        if (last < 0) return null
        if (leaf) return leafItem(n, at, last)
        // A child's first key is its pointer's key, so the answer is in child [last]; the
        // children before it are a guard against a pointer key above its child's first item.
        for (j in last downTo 0) {
            val p = HEADER_SIZE + j * KEY_PTR_SIZE + BtrfsKey.SIZE
            floorNode(BtrfsBytes.u64(n, p), BtrfsBytes.u64(n, p + 8), level - 1, key, depth + 1, seen)?.let { return it }
        }
        return null
    }

    private fun leafItem(n: ByteArray, at: Long, i: Int): Item {
        val o = HEADER_SIZE + i * LEAF_ITEM_SIZE
        val dataOffset = BtrfsBytes.u32(n, o + 17)
        val size = BtrfsBytes.u32(n, o + 21)
        if (HEADER_SIZE + dataOffset + size > n.size) throw damaged("an item in the leaf at $at runs past it")
        return Item(BtrfsKey.read(n, o), n, (HEADER_SIZE + dataOffset).toInt(), size.toInt())
    }

    private fun loadChunkTree() {
        val sb = superblock
        var i = 0
        val array = sb.sysChunkArray
        while (i < array.size) {
            if (i + BtrfsKey.SIZE > array.size) throw damaged("the superblock's chunk array is cut short")
            val key = BtrfsKey.read(array, i)
            if (key.type != BtrfsKey.CHUNK_ITEM) throw damaged("the superblock's chunk array holds item type ${key.type}")
            i += BtrfsKey.SIZE
            i += addChunk(key.offset, array, i, array.size)
        }
        walk(sb.chunkTree, BtrfsKey(FIRST_CHUNK_TREE_OBJECTID, BtrfsKey.CHUNK_ITEM, 0)) {
            if (it.key.type == BtrfsKey.CHUNK_ITEM) addChunk(it.key.offset, it.leaf, it.offset, it.offset + it.size)
            true
        }
    }

    /** The numbers this reader takes from the superblock. */
    class Superblock(
        val generation: Long,
        val root: Long,
        val chunkRoot: Long,
        val chunkRootGeneration: Long,
        val rootLevel: Int,
        val chunkRootLevel: Int,
        val logRoot: Long,
        val totalBytes: Long,
        val bytesUsed: Long,
        val rootDirObjectId: Long,
        val numDevices: Long,
        val sectorSize: Int,
        val nodeSize: Int,
        val incompat: Long,
        val checksum: BtrfsChecksum,
        val devId: Long,
        val label: String,
        /** What every tree node's header names: the fsid, or the metadata UUID when set apart from it. */
        val metadataUuid: ByteArray,
        val sysChunkArray: ByteArray,
    ) {
        /** The root tree, which holds every other tree's root item. */
        val rootTree get() = Tree(root, generation, rootLevel)

        /** The chunk tree, which maps logical addresses to the device. */
        val chunkTree get() = Tree(chunkRoot, chunkRootGeneration, chunkRootLevel)
    }

    companion object {
        /** Where the primary superblock is, and its two copies on a large enough device. */
        val SUPERBLOCK_OFFSETS = longArrayOf(0x10000L, 0x4000000L, 0x4000000000L)
        const val SUPERBLOCK_SIZE = 4096
        const val MAGIC_OFFSET = 0x40
        val MAGIC = "_BHRfS_M".toByteArray(Charsets.US_ASCII)

        const val FS_TREE_OBJECTID = 5L
        const val FIRST_FREE_OBJECTID = 256L
        private const val FIRST_CHUNK_TREE_OBJECTID = 256L

        private const val HEADER_SIZE = 0x65
        private const val GENERATION = 0x50   // in a node's header
        private const val LEVEL = 0x64
        private const val LEAF_ITEM_SIZE = 25
        private const val KEY_PTR_SIZE = 33
        private const val CHUNK_ITEM_SIZE = 48
        private const val STRIPE_SIZE = 32
        private const val MAX_LEVEL = 8
        private const val NODE_CACHE_BYTES = 8 shl 20

        private const val RAID0 = 1L shl 3
        private const val RAID10 = 1L shl 6
        private const val RAID5 = 1L shl 7
        private const val RAID6 = 1L shl 8

        // Incompatible features (include/uapi/linux/btrfs_tree.h). Each one this reader
        // understands, or that changes nothing it reads; any other refuses the mount.
        private const val INCOMPAT_METADATA_UUID = 1L shl 10
        private const val INCOMPAT_ZONED = 1L shl 12
        private const val INCOMPAT_EXTENT_TREE_V2 = 1L shl 13
        private const val INCOMPAT_RAID_STRIPE_TREE = 1L shl 14
        private const val INCOMPAT_READABLE =
            (1L shl 0) or   // MIXED_BACKREF
            (1L shl 1) or   // DEFAULT_SUBVOL
            (1L shl 2) or   // MIXED_GROUPS
            (1L shl 3) or   // COMPRESS_LZO
            (1L shl 4) or   // COMPRESS_ZSTD
            (1L shl 5) or   // BIG_METADATA
            (1L shl 6) or   // EXTENDED_IREF
            (1L shl 7) or   // RAID56: such chunks are refused when met
            (1L shl 8) or   // SKINNY_METADATA
            (1L shl 9) or   // NO_HOLES
            INCOMPAT_METADATA_UUID or
            (1L shl 11) or  // RAID1C34
            (1L shl 16)     // SIMPLE_QUOTA

        fun damaged(what: String) = IOException("Btrfs volume is damaged: $what")

        /** Whether [head], a volume's first bytes, holds the primary superblock's magic. */
        fun hasMagic(head: ByteArray): Boolean {
            val at = (SUPERBLOCK_OFFSETS[0] + MAGIC_OFFSET).toInt()
            if (head.size < at + MAGIC.size) return false
            for (i in MAGIC.indices) if (head[at + i] != MAGIC[i]) return false
            return true
        }

        /**
         * The superblock at [offset], or null when there is none or its checksum is wrong.
         * @throws IOException when it is valid but names something this reader cannot open
         */
        private fun superblockAt(device: RawBlockDevice, offset: Long): Superblock? {
            if (offset + SUPERBLOCK_SIZE > device.blockCount * device.blockSize) return null
            val b = ByteArray(SUPERBLOCK_SIZE)
            try {
                readDevice(device, offset, b, 0, SUPERBLOCK_SIZE)
            } catch (e: IOException) {
                throw BtrfsReadError(e)   // open() tries the other copies
            }
            for (i in MAGIC.indices) if (b[MAGIC_OFFSET + i] != MAGIC[i]) return null
            if (BtrfsBytes.u64(b, 0x30) != offset) return null
            val csumType = BtrfsBytes.u16(b, 0xC4)
            val checksum = BtrfsChecksum.of(csumType)
                ?: throw IOException("Btrfs checksum type $csumType is not supported")
            if (!checksum.matches(b)) return null

            val incompat = BtrfsBytes.u64(b, 0xBC)
            val unknown = incompat and INCOMPAT_READABLE.inv()
            if (unknown != 0L) throw IOException(when {
                unknown and INCOMPAT_ZONED != 0L -> "Zoned Btrfs is not supported"
                unknown and INCOMPAT_EXTENT_TREE_V2 != 0L -> "Btrfs extent tree v2 is not supported"
                unknown and INCOMPAT_RAID_STRIPE_TREE != 0L -> "Btrfs with a RAID stripe tree is not supported"
                else -> "Btrfs feature flags 0x${unknown.toString(16)} are not supported"
            })
            val sectorSize = BtrfsBytes.u32(b, 0x90).toInt()
            val nodeSize = BtrfsBytes.u32(b, 0x94).toInt()
            fun pow2(v: Int, lo: Int, hi: Int) = v in lo..hi && v and (v - 1) == 0
            if (!pow2(sectorSize, 4096, 65536) || !pow2(nodeSize, sectorSize, 65536))
                throw damaged("sector size $sectorSize, node size $nodeSize")
            val arraySize = BtrfsBytes.u32(b, 0xA0).toInt()
            if (arraySize !in 0..2048) throw damaged("its chunk array is $arraySize bytes")
            val labelEnd = (0x12B until 0x12B + 256).firstOrNull { b[it] == 0.toByte() } ?: (0x12B + 256)
            val fsid = b.copyOfRange(0x20, 0x30)
            return Superblock(
                generation = BtrfsBytes.u64(b, 0x48),
                root = BtrfsBytes.u64(b, 0x50),
                chunkRoot = BtrfsBytes.u64(b, 0x58),
                chunkRootGeneration = BtrfsBytes.u64(b, 0xA4),
                rootLevel = BtrfsBytes.u8(b, 0xC6),
                chunkRootLevel = BtrfsBytes.u8(b, 0xC7),
                logRoot = BtrfsBytes.u64(b, 0x60),
                totalBytes = BtrfsBytes.u64(b, 0x70),
                bytesUsed = BtrfsBytes.u64(b, 0x78),
                rootDirObjectId = BtrfsBytes.u64(b, 0x80),
                numDevices = BtrfsBytes.u64(b, 0x88),
                sectorSize = sectorSize,
                nodeSize = nodeSize,
                incompat = incompat,
                checksum = checksum,
                devId = BtrfsBytes.u64(b, 0xC9),
                label = String(b, 0x12B, labelEnd - 0x12B, Charsets.UTF_8),
                metadataUuid = if (incompat and INCOMPAT_METADATA_UUID != 0L) b.copyOfRange(0x23B, 0x24B) else fsid,
                sysChunkArray = b.copyOfRange(0x32B, 0x32B + arraySize),
            )
        }

        /**
         * Opens the Btrfs volume on [device]: its primary superblock, as Linux does, or the newest
         * copy whose checksum holds if the primary's does not; then its chunk tree.
         *
         * @throws IOException if there is no readable superblock, the filesystem spans several
         *   devices, or it uses a feature this reader does not have
         */
        fun open(device: RawBlockDevice): BtrfsVolume {
            // A copy that cannot be read is passed over like one that fails its checksum, so a
            // bad sector under the primary still opens from a backup; with none, its error is
            // the cause. A valid copy naming a feature this reader lacks still fails at once.
            var readError: IOException? = null
            fun at(offset: Long): Superblock? = try {
                superblockAt(device, offset)
            } catch (e: BtrfsReadError) {
                readError = readError ?: e.io
                null
            }
            val sb = at(SUPERBLOCK_OFFSETS[0])
                ?: SUPERBLOCK_OFFSETS.drop(1).mapNotNull { at(it) }.maxByOrNull { it.generation }
                ?: throw IOException("not a Btrfs volume: no superblock with a valid checksum", readError)
            if (sb.numDevices != 1L)
                throw IOException("This Btrfs filesystem spans ${sb.numDevices} drives; OTG Master opens single-drive Btrfs only")
            return BtrfsVolume(device, sb).also { it.loadChunkTree() }
        }

        /** [length] bytes from byte [pos] of [device], whatever its block size. */
        internal fun readDevice(device: RawBlockDevice, pos: Long, dst: ByteArray, dstOffset: Int, length: Int) {
            val bs = device.blockSize
            var done = 0
            while (done < length) {
                val at = pos + done
                val first = at / bs
                val skip = (at - first * bs).toInt()
                val want = minOf(length - done, MAX_DEVICE_READ - skip)
                val blocks = ((skip + want + bs - 1) / bs)
                if (first + blocks > device.blockCount) throw damaged("a read at byte $at runs past the end of the device")
                val data = device.readBlocks(first, blocks)
                System.arraycopy(data, skip, dst, dstOffset + done, want)
                done += want
            }
        }

        private const val MAX_DEVICE_READ = 1 shl 20

        /** A superblock copy the device could not read, apart from one this reader refuses. */
        private class BtrfsReadError(val io: IOException) : Exception(io)
    }
}
