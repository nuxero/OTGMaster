package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.ext4.Ext4Crc
import java.security.MessageDigest

/**
 * The four checksums Btrfs can put on its metadata (`mkfs.btrfs --csum`): CRC32C, the default
 * since the start, and xxHash64, SHA-256 and BLAKE2b-256 since Linux 5.5. The first bytes of
 * every superblock and tree node hold the checksum of everything after byte 32.
 */
internal enum class BtrfsChecksum(val code: Int, val size: Int) {
    CRC32C(0, 4), XXHASH(1, 8), SHA256(2, 32), BLAKE2(3, 32);

    /** The checksum of [length] bytes of [data] from [offset], as Btrfs stores it (little-endian). */
    fun compute(data: ByteArray, offset: Int, length: Int): ByteArray = when (this) {
        CRC32C -> le(Ext4Crc.update(Ext4Crc.SEED, data, offset, length).inv().toLong(), 4)
        XXHASH -> le(xxh64(data, offset, length), 8)
        SHA256 -> MessageDigest.getInstance("SHA-256").run { update(data, offset, length); digest() }
        BLAKE2 -> blake2b256(data, offset, length)
    }

    /** Whether [block] starts with the checksum of its bytes from 32 to the end. */
    fun matches(block: ByteArray): Boolean {
        val want = compute(block, CSUM_FIELD, block.size - CSUM_FIELD)
        for (i in 0 until size) if (block[i] != want[i]) return false
        return true
    }

    companion object {
        /** The checksum field at the start of every superblock and node. */
        const val CSUM_FIELD = 32

        fun of(code: Int): BtrfsChecksum? = entries.firstOrNull { it.code == code }

        /** Btrfs's directory name hash: CRC32C seeded with ~1, not inverted at the end. */
        fun nameHash(name: ByteArray): Long = Ext4Crc.update(1.inv(), name).toLong() and 0xFFFFFFFFL

        private fun le(v: Long, n: Int) = ByteArray(n) { (v ushr (8 * it)).toByte() }

        private val P1 = 0x9E3779B185EBCA87UL.toLong()
        private val P2 = 0xC2B2AE3D27D4EB4FUL.toLong()
        private val P3 = 0x165667B19E3779F9L
        private val P4 = 0x85EBCA77C2B2AE63UL.toLong()
        private val P5 = 0x27D4EB2F165667C5L

        private fun u64(b: ByteArray, i: Int): Long {
            var v = 0L
            for (k in 7 downTo 0) v = (v shl 8) or (b[i + k].toLong() and 0xFF)
            return v
        }

        private fun u32(b: ByteArray, i: Int): Long =
            (b[i].toLong() and 0xFF) or ((b[i + 1].toLong() and 0xFF) shl 8) or
                ((b[i + 2].toLong() and 0xFF) shl 16) or ((b[i + 3].toLong() and 0xFF) shl 24)

        private fun round(acc: Long, lane: Long): Long = java.lang.Long.rotateLeft(acc + lane * P2, 31) * P1
        private fun merge(acc: Long, v: Long): Long = (acc xor round(0, v)) * P1 + P4

        /** xxHash64 with seed 0. */
        internal fun xxh64(b: ByteArray, offset: Int, length: Int): Long {
            var p = offset
            val end = offset + length
            var h: Long
            if (length >= 32) {
                var v1 = P1 + P2
                var v2 = P2
                var v3 = 0L
                var v4 = -P1
                while (p <= end - 32) {
                    v1 = round(v1, u64(b, p)); v2 = round(v2, u64(b, p + 8))
                    v3 = round(v3, u64(b, p + 16)); v4 = round(v4, u64(b, p + 24))
                    p += 32
                }
                h = java.lang.Long.rotateLeft(v1, 1) + java.lang.Long.rotateLeft(v2, 7) +
                    java.lang.Long.rotateLeft(v3, 12) + java.lang.Long.rotateLeft(v4, 18)
                h = merge(merge(merge(merge(h, v1), v2), v3), v4)
            } else {
                h = P5
            }
            h += length.toLong()
            while (p + 8 <= end) {
                h = java.lang.Long.rotateLeft(h xor round(0, u64(b, p)), 27) * P1 + P4
                p += 8
            }
            if (p + 4 <= end) {
                h = java.lang.Long.rotateLeft(h xor (u32(b, p) * P1), 23) * P2 + P3
                p += 4
            }
            while (p < end) {
                h = java.lang.Long.rotateLeft(h xor ((b[p].toLong() and 0xFF) * P5), 11) * P1
                p++
            }
            h = (h xor (h ushr 33)) * P2
            h = (h xor (h ushr 29)) * P3
            return h xor (h ushr 32)
        }

        private val IV = longArrayOf(
            0x6a09e667f3bcc908L, 0xBB67AE8584CAA73BUL.toLong(), 0x3c6ef372fe94f82bL, 0xA54FF53A5F1D36F1UL.toLong(),
            0x510e527fade682d1L, 0x9B05688C2B3E6C1FUL.toLong(), 0x1f83d9abfb41bd6bL, 0x5be0cd19137e2179L,
        )

        private val SIGMA = arrayOf(
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
            intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
            intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
            intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
            intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
            intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
            intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
            intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
            intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
            intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        )

        /** BLAKE2b with a 32-byte digest and no key (RFC 7693). */
        internal fun blake2b256(data: ByteArray, offset: Int, length: Int): ByteArray {
            val h = IV.copyOf()
            h[0] = h[0] xor 0x01010000L xor 32L
            val m = LongArray(16)
            val v = LongArray(16)
            var t = 0L
            var p = offset
            val end = offset + length
            val block = ByteArray(128)
            do {
                val n = minOf(128, end - p)
                val last = p + n >= end
                java.util.Arrays.fill(block, 0)
                System.arraycopy(data, p, block, 0, n)
                p += n
                t += n
                for (i in 0 until 16) m[i] = u64(block, i * 8)
                for (i in 0 until 8) { v[i] = h[i]; v[i + 8] = IV[i] }
                v[12] = v[12] xor t
                if (last) v[14] = v[14].inv()
                for (r in 0 until 12) {
                    val s = SIGMA[r % 10]
                    g(v, 0, 4, 8, 12, m[s[0]], m[s[1]]); g(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
                    g(v, 2, 6, 10, 14, m[s[4]], m[s[5]]); g(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
                    g(v, 0, 5, 10, 15, m[s[8]], m[s[9]]); g(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
                    g(v, 2, 7, 8, 13, m[s[12]], m[s[13]]); g(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
                }
                for (i in 0 until 8) h[i] = h[i] xor v[i] xor v[i + 8]
            } while (!last)
            return ByteArray(32) { (h[it / 8] ushr (8 * (it % 8))).toByte() }
        }

        private fun g(v: LongArray, a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
            v[a] += v[b] + x; v[d] = java.lang.Long.rotateRight(v[d] xor v[a], 32)
            v[c] += v[d]; v[b] = java.lang.Long.rotateRight(v[b] xor v[c], 24)
            v[a] += v[b] + y; v[d] = java.lang.Long.rotateRight(v[d] xor v[a], 16)
            v[c] += v[d]; v[b] = java.lang.Long.rotateRight(v[b] xor v[c], 63)
        }
    }
}
