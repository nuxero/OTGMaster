package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.backup.restic.ZstdNative
import java.io.IOException
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * The three ways Btrfs compresses a file's extents (`compress=zlib|lzo|zstd`), decoded into
 * exactly the extent's uncompressed size. Btrfs writes compressed extents whole, padded with
 * zeros to the next sector, so each decoder stops at the end of its own stream and ignores the
 * padding. Output the stream does not cover (Btrfs rounds an extent up to a sector) reads as zeros.
 */
internal object BtrfsCompression {

    const val NONE = 0
    const val ZLIB = 1
    const val LZO = 2
    const val ZSTD = 3

    fun name(type: Int): String = when (type) {
        ZLIB -> "zlib"; LZO -> "LZO"; ZSTD -> "zstd"; else -> "compression type $type"
    }

    /**
     * [length] bytes of [src] from [offset], compressed with [type], as [size] plain bytes.
     * [sectorSize] places the padding in LZO's stream.
     */
    fun decompress(type: Int, src: ByteArray, offset: Int, length: Int, size: Int, sectorSize: Int): ByteArray =
        when (type) {
            ZLIB -> zlib(src, offset, length, size)
            LZO -> lzo(src, offset, length, size, sectorSize)
            ZSTD -> zstd(src, offset, length, size)
            else -> throw IOException("Btrfs extent uses ${name(type)}, which OTG Master cannot read")
        }

    private fun zlib(src: ByteArray, offset: Int, length: Int, size: Int): ByteArray {
        val out = ByteArray(size)
        val inflater = Inflater()
        try {
            inflater.setInput(src, offset, length)
            var n = 0
            while (n < size && !inflater.finished()) {
                val got = inflater.inflate(out, n, size - n)
                if (got == 0 && (inflater.needsInput() || inflater.needsDictionary()))
                    throw IOException("Btrfs zlib extent ends before its stream does")
                n += got
            }
        } catch (e: DataFormatException) {
            throw IOException("Btrfs zlib extent is damaged: ${e.message}", e)
        } finally {
            inflater.end()
        }
        return out
    }

    /**
     * zstd through the app's own decoder. Its input must be the frame alone: the padding after it
     * would be read as the start of another frame and rejected.
     */
    private fun zstd(src: ByteArray, offset: Int, length: Int, size: Int): ByteArray {
        val frame = zstdFrameLength(src, offset, length)
        // At most [size]: the decoder would otherwise allocate whatever the frame states.
        // Shorter is accepted and zero-filled, as Linux does.
        val plain = ZstdNative.decompressAtMost(src, offset, frame, size)
        if (plain.size > size) throw IOException("Btrfs zstd extent holds ${plain.size} bytes, more than its $size")
        return if (plain.size == size) plain else plain.copyOf(size)
    }

    /** The length of the zstd frame at [offset], from its header and block headers (RFC 8878). */
    internal fun zstdFrameLength(b: ByteArray, offset: Int, length: Int): Int {
        fun fail(): Nothing = throw IOException("Btrfs zstd extent is not a zstd frame")
        val end = offset + length
        if (length < 6 || BtrfsBytes.u32(b, offset) != 0xFD2FB528L) fail()
        val fhd = b[offset + 4].toInt() and 0xFF
        val singleSegment = fhd and 0x20 != 0
        val checksum = fhd and 0x04 != 0
        val dictBytes = intArrayOf(0, 1, 2, 4)[fhd and 3]
        val fcsBytes = when (fhd ushr 6) { 0 -> if (singleSegment) 1 else 0; 1 -> 2; 2 -> 4; else -> 8 }
        var p = offset + 5 + (if (singleSegment) 0 else 1) + dictBytes + fcsBytes
        while (true) {
            if (p + 3 > end) fail()
            val h = (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or ((b[p + 2].toInt() and 0xFF) shl 16)
            val last = h and 1 != 0
            val blockSize = h ushr 3
            p += 3 + when ((h ushr 1) and 3) { 0, 2 -> blockSize; 1 -> 1; else -> fail() }
            if (p > end) fail()
            if (last) break
        }
        if (checksum) p += 4
        if (p > end) fail()
        return p - offset
    }

    /**
     * Btrfs's LZO layout: a 32-bit total length, then segments, each a 32-bit length and one
     * LZO1X stream of up to a sector of output. A segment's length never straddles a sector:
     * when fewer than 4 bytes are left in one, the next length starts at the next sector.
     */
    private fun lzo(src: ByteArray, offset: Int, length: Int, size: Int, sectorSize: Int): ByteArray {
        fun damaged(why: String): Nothing = throw IOException("Btrfs LZO extent is damaged: $why")
        if (length < 4) damaged("too short")
        val total = BtrfsBytes.u32(src, offset)
        if (total < 4 || total > length) damaged("its length says $total of $length bytes")
        val end = offset + total.toInt()
        val out = ByteArray(size)
        var p = offset + 4
        var n = 0
        while (p < end && n < size) {
            val inSector = sectorSize - ((p - offset) % sectorSize)
            if (inSector < 4) { p += inSector; if (p >= end) break }
            if (p + 4 > end) damaged("a segment header runs past the end")
            val seg = BtrfsBytes.u32(src, p)
            p += 4
            if (seg <= 0 || p + seg > end) damaged("a segment of $seg bytes runs past the end")
            n += Lzo1x.decompress(src, p, seg.toInt(), out, n)
            p += seg.toInt()
        }
        return out
    }
}

/**
 * LZO1X decompression, written from the format as Linux documents it
 * (Documentation/staging/lzo.rst). Every read and copy is bounds-checked: a damaged stream
 * throws rather than reading or writing outside its arrays.
 */
internal object Lzo1x {

    /** Decodes the stream of [length] bytes at [src]+[offset] into [out] from [outOffset]; returns the bytes written. */
    fun decompress(src: ByteArray, offset: Int, length: Int, out: ByteArray, outOffset: Int): Int {
        val end = offset + length
        var ip = offset
        var op = outOffset

        fun fail(why: String): Nothing = throw IOException("LZO stream is damaged: $why")
        fun next(): Int { if (ip >= end) fail("it ends early"); return src[ip++].toInt() and 0xFF }
        fun literals(n: Int) {
            if (n > end - ip) fail("literals run past the input")
            if (n > out.size - op) fail("literals run past the output")
            System.arraycopy(src, ip, out, op, n); ip += n; op += n
        }
        fun match(distance: Int, n: Int) {
            val from = op - distance
            if (from < outOffset) fail("a match reaches before the output")
            if (n > out.size - op) fail("a match runs past the output")
            // Byte by byte: a match may overlap the bytes it is producing.
            for (i in 0 until n) out[op + i] = out[from + i]
            op += n
        }
        /** A length's extension: 255 for each zero byte, then the first non-zero one. */
        fun extended(base: Int): Int {
            var n = base
            var b = next()
            while (b == 0) { n += 255; if (n > out.size) fail("a length overflows"); b = next() }
            return n + b
        }

        // How many literals the last instruction copied: 0, 1 to 3, or 4 for a run.
        var state = 0
        if (end - ip > 0 && (src[ip].toInt() and 0xFF) > 17) {
            val t = next() - 17
            literals(t)
            state = if (t < 4) t else 4
        }
        while (true) {
            val inst = next()
            when {
                inst >= 64 -> {
                    // 01LDDDSS or 1LLDDDSS: 3-8 bytes within 2 KiB.
                    val len = if (inst >= 128) 5 + ((inst ushr 5) and 3) else 3 + ((inst ushr 5) and 1)
                    val distance = (next() shl 3) + ((inst ushr 2) and 7) + 1
                    match(distance, len)
                    state = inst and 3
                }
                inst >= 32 -> {
                    // 001LLLLL: a match within 16 KiB.
                    val len = 2 + (if (inst and 31 != 0) inst and 31 else extended(31))
                    val d = next() or (next() shl 8)
                    match((d ushr 2) + 1, len)
                    state = d and 3
                }
                inst >= 16 -> {
                    // 0001HLLL: a match within 16-48 KiB, or the end of the stream.
                    val len = 2 + (if (inst and 7 != 0) inst and 7 else extended(7))
                    val d = next() or (next() shl 8)
                    val distance = 16384 + ((inst and 8) shl 11) + (d ushr 2)
                    if (distance == 16384) {
                        if (ip != end) fail("bytes follow its end marker")
                        return op - outOffset
                    }
                    match(distance, len)
                    state = d and 3
                }
                state == 0 -> {
                    // 0000LLLL after no literals: a run of 4 or more literals.
                    literals(3 + (if (inst != 0) inst else extended(15)))
                    state = 4
                    continue
                }
                state < 4 -> {
                    // 0000DDSS after 1-3 literals: 2 bytes within 1 KiB.
                    match((next() shl 2) + (inst ushr 2) + 1, 2)
                    state = inst and 3
                }
                else -> {
                    // 0000DDSS after a run: 3 bytes 2-3 KiB back.
                    match((next() shl 2) + (inst ushr 2) + 2049, 3)
                    state = inst and 3
                }
            }
            literals(state)
        }
    }
}
