package app.fayaz.otgmaster.btrfs

/** Little-endian reads, as everything on a Btrfs volume is stored. */
internal object BtrfsBytes {
    fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

    fun u16(b: ByteArray, i: Int): Int = u8(b, i) or (u8(b, i + 1) shl 8)

    fun u32(b: ByteArray, i: Int): Long =
        (u8(b, i).toLong()) or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)

    fun u64(b: ByteArray, i: Int): Long = u32(b, i) or (u32(b, i + 4) shl 32)
}

/**
 * A Btrfs key: what every item in every tree is sorted by. All three fields compare unsigned,
 * which matters for objectids near 2^64 (the tree log's and the relocation tree's).
 */
internal data class BtrfsKey(val objectId: Long, val type: Int, val offset: Long) : Comparable<BtrfsKey> {
    override fun compareTo(other: BtrfsKey): Int {
        java.lang.Long.compareUnsigned(objectId, other.objectId).let { if (it != 0) return it }
        type.compareTo(other.type).let { if (it != 0) return it }
        return java.lang.Long.compareUnsigned(offset, other.offset)
    }

    companion object {
        const val SIZE = 17

        fun read(b: ByteArray, i: Int) = BtrfsKey(BtrfsBytes.u64(b, i), BtrfsBytes.u8(b, i + 8), BtrfsBytes.u64(b, i + 9))

        // Item types this reader uses (include/uapi/linux/btrfs_tree.h).
        const val INODE_ITEM = 1
        const val DIR_ITEM = 84
        const val DIR_INDEX = 96
        const val EXTENT_DATA = 108
        const val ROOT_ITEM = 132
        const val ROOT_REF = 156
        const val CHUNK_ITEM = 228
    }
}
