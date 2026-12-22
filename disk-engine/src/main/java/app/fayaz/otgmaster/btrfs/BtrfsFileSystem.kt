package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.block.RawBlockDevice
import app.fayaz.otgmaster.core.EngineLog
import me.jahnen.libaums.core.fs.FileSystem
import me.jahnen.libaums.core.fs.UsbFile
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A single-device Btrfs volume, read-only, in Kotlin: what Linux desktops (Fedora, openSUSE) and
 * NAS boxes (Synology, some QNAP) format drives with. Shows the default subvolume, as `mount`
 * without `subvol=` does; subvolumes inside it appear as folders. Reads files stored plainly or
 * compressed with zlib, LZO or zstd, inline or in extents, with holes and preallocated ranges
 * read as zeros.
 *
 * Folders and regular files are listed. Symbolic links, device nodes, FIFOs and sockets are left
 * out: they hold nothing a file picker can open. Every tree node's checksum is checked as it is
 * read; file data checksums are not.
 *
 * Not read: the tree log (what was fsync'd after the last commit, which Linux replays at its next
 * mount), and filesystems spanning several drives.
 */
class BtrfsFileSystem private constructor(private val volume: BtrfsVolume) : FileSystem {

    /** Always set: this reader has no write support. */
    val readOnlyReason: String = READ_ONLY_REASON

    private val lock = ReentrantLock()

    @Volatile
    var isUnmounted = false
        private set

    private val sb get() = volume.superblock

    internal fun <T> locked(body: () -> T): T = lock.withLock {
        if (isUnmounted) throw IOException("Btrfs filesystem is unmounted")
        body()
    }

    internal fun readOnly(): Nothing = throw IOException("Btrfs volume is read-only: $readOnlyReason")

    // ---- Subvolumes ---------------------------------------------------------------------

    private class Root(val tree: BtrfsVolume.Tree, val rootDirId: Long)

    private val roots = HashMap<Long, Root?>()

    /** The tree of subvolume [id], or null when it does not exist or is being deleted. */
    private fun root(id: Long): Root? = roots.getOrPut(id) {
        val item = volume.first(sb.rootTree, id, BtrfsKey.ROOT_ITEM) ?: return@getOrPut null
        if (item.size < ROOT_ITEM_LEVEL + 1) throw BtrfsVolume.damaged("the root item of tree $id is ${item.size} bytes")
        val d = item.leaf
        val o = item.offset
        // A subvolume with no references left is being deleted by the cleaner.
        if (id != BtrfsVolume.FS_TREE_OBJECTID && BtrfsBytes.u32(d, o + ROOT_ITEM_REFS) == 0L) return@getOrPut null
        val tree = BtrfsVolume.Tree(BtrfsBytes.u64(d, o + ROOT_ITEM_BYTENR), BtrfsBytes.u64(d, o + ROOT_ITEM_GENERATION),
            BtrfsBytes.u8(d, o + ROOT_ITEM_LEVEL))
        Root(tree, BtrfsBytes.u64(d, o + ROOT_ITEM_DIRID))
    }

    private fun tree(id: Long): BtrfsVolume.Tree = root(id)?.tree ?: throw BtrfsVolume.damaged("subvolume $id is missing")

    /** The subvolume Linux mounts by default: the root tree's "default" entry, or the top level. */
    internal val defaultSubvolume: Long by lazy {
        locked {
            dirItems(sb.rootTree, sb.rootDirObjectId, "default".toByteArray())
                .firstOrNull { it.location.type == BtrfsKey.ROOT_ITEM }?.location?.objectId
                ?: BtrfsVolume.FS_TREE_OBJECTID
        }
    }

    // ---- Directories --------------------------------------------------------------------

    private class DirEntry(val location: BtrfsKey, val name: ByteArray)

    private fun parseDirItems(item: BtrfsVolume.Item): List<DirEntry> {
        val d = item.leaf
        val out = ArrayList<DirEntry>(1)
        var p = item.offset
        val end = item.offset + item.size
        while (p + DIR_ITEM_HEADER <= end) {
            val dataLen = BtrfsBytes.u16(d, p + 25)
            val nameLen = BtrfsBytes.u16(d, p + 27)
            if (p + DIR_ITEM_HEADER + nameLen + dataLen > end) throw BtrfsVolume.damaged("a directory entry runs past its item")
            out += DirEntry(BtrfsKey.read(d, p), d.copyOfRange(p + DIR_ITEM_HEADER, p + DIR_ITEM_HEADER + nameLen))
            p += DIR_ITEM_HEADER + nameLen + dataLen
        }
        return out
    }

    /** The entries named [name] in directory [dir] of the tree at [root], found by name hash. */
    private fun dirItems(root: BtrfsVolume.Tree, dir: Long, name: ByteArray): List<DirEntry> {
        val item = volume.find(root, BtrfsKey(dir, BtrfsKey.DIR_ITEM, BtrfsChecksum.nameHash(name))) ?: return emptyList()
        return parseDirItems(item).filter { it.name.contentEquals(name) }
    }

    /**
     * What a directory entry in [dir] points to, or null for an entry this reader leaves out: not
     * a folder or a regular file, or a subvolume being deleted.
     */
    private fun resolve(dir: BtrfsNode, entry: DirEntry): BtrfsNode? {
        val name = String(entry.name, Charsets.UTF_8)
        val loc = entry.location
        return when (loc.type) {
            BtrfsKey.INODE_ITEM -> inode(dir.tree, loc.objectId, name)
            BtrfsKey.ROOT_ITEM -> {
                // A subvolume. A snapshot copies its parent's entries for nested subvolumes, but
                // the subvolumes themselves stay where they were: Linux shows such an entry as an
                // empty folder, recognised by having no back reference to this folder.
                val ref = volume.find(sb.rootTree, BtrfsKey(dir.tree, BtrfsKey.ROOT_REF, loc.objectId))
                if (ref == null || ref.size < 8 || BtrfsBytes.u64(ref.leaf, ref.offset) != dir.ino) {
                    BtrfsNode(dir.tree, EMPTY_SUBVOL_DIR, name, true, 0, dir.createdAt, dir.lastModified, dir.lastAccessed)
                } else {
                    val r = root(loc.objectId) ?: return null
                    inode(loc.objectId, r.rootDirId, name)
                }
            }
            else -> null
        }
    }

    /** Inode [ino] of subvolume [tree], named [name]; null unless it is a folder or a regular file. */
    private fun inode(tree: Long, ino: Long, name: String): BtrfsNode? {
        val item = volume.find(tree(tree), BtrfsKey(ino, BtrfsKey.INODE_ITEM, 0))
            ?: throw BtrfsVolume.damaged("inode $ino of subvolume $tree is missing")
        if (item.size < INODE_ITEM_SIZE) throw BtrfsVolume.damaged("inode $ino of subvolume $tree is ${item.size} bytes")
        val d = item.leaf
        val o = item.offset
        val kind = BtrfsBytes.u32(d, o + 52).toInt() and S_IFMT
        if (kind != S_IFDIR && kind != S_IFREG) return null
        fun time(at: Int) = BtrfsBytes.u64(d, o + at) * 1000 + BtrfsBytes.u32(d, o + at + 8) / 1_000_000
        val mtime = time(136)
        return BtrfsNode(tree, ino, name, kind == S_IFDIR,
            size = if (kind == S_IFDIR) 0 else BtrfsBytes.u64(d, o + 16),
            createdAt = time(148).takeIf { it != 0L } ?: mtime,
            lastModified = mtime,
            lastAccessed = time(112))
    }

    /** Folder listings; the volume is read-only, so they never go stale. */
    private val dirCache = object : LinkedHashMap<Pair<Long, Long>, Array<BtrfsNode>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Long, Long>, Array<BtrfsNode>>) = size > 64
    }

    internal fun listDir(dir: BtrfsNode): Array<BtrfsNode> = locked {
        if (dir.ino == EMPTY_SUBVOL_DIR) return@locked emptyArray()
        dirCache[dir.tree to dir.ino]?.let { return@locked it }
        val out = ArrayList<BtrfsNode>()
        volume.walk(tree(dir.tree), BtrfsKey(dir.ino, BtrfsKey.DIR_INDEX, 0)) { item ->
            if (item.key.objectId != dir.ino || item.key.type != BtrfsKey.DIR_INDEX) return@walk false
            for (e in parseDirItems(item)) resolve(dir, e)?.let { out += it }
            true
        }
        out.toTypedArray().also { dirCache[dir.tree to dir.ino] = it }
    }

    /** The entry called [name] in [dir], by name hash; names are case-sensitive bytes, as on Linux. */
    internal fun lookup(dir: BtrfsNode, name: String): BtrfsNode? = locked {
        if (dir.ino == EMPTY_SUBVOL_DIR) return@locked null
        dirCache[dir.tree to dir.ino]?.let { cached -> return@locked cached.firstOrNull { it.name == name } }
        dirItems(tree(dir.tree), dir.ino, name.toByteArray(Charsets.UTF_8)).firstNotNullOfOrNull { resolve(dir, it) }
            // A name that is not valid UTF-8 does not survive the round trip; find it by listing.
            ?: listDir(dir).firstOrNull { it.name == name }
    }

    internal val rootNode: BtrfsNode by lazy {
        locked {
            val id = defaultSubvolume
            val r = root(id) ?: throw BtrfsVolume.damaged("the default subvolume $id is missing")
            inode(id, r.rootDirId, "") ?: throw BtrfsVolume.damaged("the root of subvolume $id is not a folder")
        }
    }

    // ---- File data ----------------------------------------------------------------------

    /** The last compressed extent decoded, by its address: sequential reads come in pieces of one. */
    private var lastExtent: Long = -1
    private var lastPlain: ByteArray = ByteArray(0)

    /**
     * Reads up to [length] bytes of [file] from [position] into [dst] at [dstOffset]; returns the
     * bytes read, fewer only at the end of the file.
     */
    internal fun read(file: BtrfsNode, position: Long, dst: ByteArray, dstOffset: Int, length: Int): Int = locked {
        if (position >= file.size || length <= 0) return@locked 0
        val n = minOf(length.toLong(), file.size - position).toInt()
        // Holes, preallocated ranges and the part of a file past its last extent read as zeros.
        java.util.Arrays.fill(dst, dstOffset, dstOffset + n, 0)
        val root = tree(file.tree)
        val end = position + n
        val from = floorExtent(root, file.ino, position) ?: BtrfsKey(file.ino, BtrfsKey.EXTENT_DATA, 0)
        volume.walk(root, from) { item ->
            if (item.key.objectId != file.ino || item.key.type != BtrfsKey.EXTENT_DATA || item.key.offset >= end) return@walk false
            copyExtent(item, position, end, dst, dstOffset)
            true
        }
        n
    }

    /** The key of the extent item at or before [position] in [ino], found by descending the tree. */
    private fun floorExtent(root: BtrfsVolume.Tree, ino: Long, position: Long): BtrfsKey? =
        volume.floor(root, BtrfsKey(ino, BtrfsKey.EXTENT_DATA, position))?.key
            ?.takeIf { it.objectId == ino && it.type == BtrfsKey.EXTENT_DATA }

    private fun copyExtent(item: BtrfsVolume.Item, position: Long, end: Long, dst: ByteArray, dstOffset: Int) {
        val d = item.leaf
        val o = item.offset
        if (item.size < EXTENT_INLINE_DATA) throw BtrfsVolume.damaged("a file extent item is ${item.size} bytes")
        val fileOffset = item.key.offset
        val ramBytes = BtrfsBytes.u64(d, o + 8)
        val compression = BtrfsBytes.u8(d, o + 16)
        if (BtrfsBytes.u8(d, o + 17) != 0 || BtrfsBytes.u16(d, o + 18) != 0)
            throw IOException("Btrfs file is encrypted or encoded, which OTG Master cannot read")
        val type = BtrfsBytes.u8(d, o + 20)

        if (type == EXTENT_INLINE) {
            val stored = item.size - EXTENT_INLINE_DATA
            val plain: ByteArray
            val plainOffset: Int
            val plainLength: Int
            if (compression == BtrfsCompression.NONE) {
                plain = d; plainOffset = o + EXTENT_INLINE_DATA; plainLength = stored
            } else {
                if (ramBytes !in 0..MAX_EXTENT_BYTES) throw BtrfsVolume.damaged("an inline extent says it holds $ramBytes bytes")
                plain = BtrfsCompression.decompress(compression, d, o + EXTENT_INLINE_DATA, stored, ramBytes.toInt(), sb.sectorSize)
                plainOffset = 0; plainLength = plain.size
            }
            copy(plain, plainOffset, plainLength, fileOffset, position, end, dst, dstOffset)
            return
        }
        if (type != EXTENT_REG && type != EXTENT_PREALLOC) throw BtrfsVolume.damaged("a file extent has type $type")
        if (item.size < EXTENT_ITEM_SIZE) throw BtrfsVolume.damaged("a file extent item is ${item.size} bytes")
        val diskBytenr = BtrfsBytes.u64(d, o + 21)
        val diskBytes = BtrfsBytes.u64(d, o + 29)
        val extentOffset = BtrfsBytes.u64(d, o + 37)
        val numBytes = BtrfsBytes.u64(d, o + 45)
        val a = maxOf(fileOffset, position)
        val b = minOf(fileOffset + numBytes, end)
        if (a >= b || type == EXTENT_PREALLOC || diskBytenr == 0L) return   // zeros, already there
        val into = dstOffset + (a - position).toInt()
        if (compression == BtrfsCompression.NONE) {
            volume.read(diskBytenr + extentOffset + (a - fileOffset), dst, into, (b - a).toInt())
            return
        }
        if (ramBytes !in 0..MAX_EXTENT_BYTES || diskBytes !in 1..MAX_EXTENT_BYTES)
            throw BtrfsVolume.damaged("a compressed extent says $diskBytes bytes hold $ramBytes")
        if (lastExtent != diskBytenr) {
            lastExtent = -1
            val packed = volume.read(diskBytenr, diskBytes.toInt())
            lastPlain = BtrfsCompression.decompress(compression, packed, 0, packed.size, ramBytes.toInt(), sb.sectorSize)
            lastExtent = diskBytenr
        }
        val from = extentOffset + (a - fileOffset)
        if (from + (b - a) > lastPlain.size) throw BtrfsVolume.damaged("a compressed extent is shorter than the file says")
        System.arraycopy(lastPlain, from.toInt(), dst, into, (b - a).toInt())
    }

    /** The part of [length] bytes at [src]+[srcOffset], which hold the file from [fileOffset], inside [position]..[end]. */
    private fun copy(src: ByteArray, srcOffset: Int, length: Int, fileOffset: Long, position: Long, end: Long,
                     dst: ByteArray, dstOffset: Int) {
        val a = maxOf(fileOffset, position)
        val b = minOf(fileOffset + length, end)
        if (a >= b) return
        System.arraycopy(src, srcOffset + (a - fileOffset).toInt(), dst, dstOffset + (a - position).toInt(), (b - a).toInt())
    }

    // ---- FileSystem ---------------------------------------------------------------------

    override val rootDirectory: UsbFile get() = BtrfsFile(this, null, rootNode)

    override val volumeLabel: String get() = sb.label

    override val capacity: Long get() = sb.totalBytes

    override val freeSpace: Long get() = (sb.totalBytes - sb.bytesUsed).coerceAtLeast(0L)

    override val occupiedSpace: Long get() = sb.bytesUsed.coerceAtMost(sb.totalBytes)

    override val chunkSize: Int get() = sb.sectorSize

    override val type: Int get() = 0x83   // the Linux partition type

    fun unmount() {
        lock.withLock {
            if (isUnmounted) return
            isUnmounted = true
            dirCache.clear()
            roots.clear()
            lastPlain = ByteArray(0)
            lastExtent = -1
        }
    }

    companion object {
        const val READ_ONLY_REASON = "OTG Master reads Btrfs but cannot write to it"

        private const val S_IFMT = 0xF000
        private const val S_IFDIR = 0x4000
        private const val S_IFREG = 0x8000

        /** What Linux names the empty folder that stands in for a subvolume a snapshot left behind. */
        internal const val EMPTY_SUBVOL_DIR = 2L

        private const val INODE_ITEM_SIZE = 160
        private const val DIR_ITEM_HEADER = 30
        private const val ROOT_ITEM_GENERATION = 160
        private const val ROOT_ITEM_DIRID = 168
        private const val ROOT_ITEM_BYTENR = 176
        private const val ROOT_ITEM_REFS = 216
        private const val ROOT_ITEM_LEVEL = 238

        private const val EXTENT_INLINE = 0
        private const val EXTENT_REG = 1
        private const val EXTENT_PREALLOC = 2
        private const val EXTENT_INLINE_DATA = 21
        private const val EXTENT_ITEM_SIZE = 53

        /** Btrfs compresses at most 128 KiB into one extent; anything far past that is damage. */
        private const val MAX_EXTENT_BYTES = 1L shl 20

        /** Whether [head], a volume's first 68 KiB, holds a Btrfs superblock. */
        fun hasSignature(head: ByteArray): Boolean = BtrfsVolume.hasMagic(head)

        /**
         * Mounts the Btrfs volume on [device], read-only.
         *
         * @throws IOException if there is no such volume, or it is one this reader cannot open
         */
        fun mount(device: RawBlockDevice): BtrfsFileSystem {
            val fs = BtrfsFileSystem(BtrfsVolume.open(device))
            if (fs.sb.logRoot != 0L) {
                EngineLog.log("Btrfs: this volume has a tree log Linux has not replayed; " +
                    "changes saved just before it was last removed may be missing")
            }
            fs.rootNode   // fails the mount now, not at the first listing
            return fs
        }
    }
}
