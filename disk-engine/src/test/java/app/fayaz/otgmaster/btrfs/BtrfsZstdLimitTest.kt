package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.backup.restic.ZstdNative
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * A Btrfs zstd extent is decoded to at most its stated size, whatever its frame says. The frames
 * are built here from RLE blocks (RFC 8878 3.1.1.2): four bytes each that decode to 128 KiB, so a
 * frame of a few hundred bytes reaches megabytes, which is how a crafted image could make the
 * native decoder allocate gigabytes before the size was compared.
 */
class BtrfsZstdLimitTest {

    @Before
    fun hostLibrary() {
        assumeTrue("no host toolchain for the zstd decoder", BtrfsCompressedFixtureTest.hostLibrary())
    }

    @Test
    fun aFrameStatingMoreThanTheLimitIsRefused() {
        val frame = rleFrame(blocks = 32, statedSize = true)   // 4 MiB
        assertRefused { ZstdNative.decompressAtMost(frame, 0, frame.size, 4096) }
        assertRefused { BtrfsCompression.decompress(BtrfsCompression.ZSTD, frame, 0, frame.size, 4096, 4096) }
    }

    @Test
    fun aFrameStatingNoSizeIsStoppedAtTheLimit() {
        val frame = rleFrame(blocks = 32, statedSize = false)
        assertRefused { ZstdNative.decompressAtMost(frame, 0, frame.size, 4096) }
        assertRefused { BtrfsCompression.decompress(BtrfsCompression.ZSTD, frame, 0, frame.size, 4096, 4096) }
    }

    @Test
    fun aFrameWithinTheLimitDecodes() {
        for (stated in listOf(true, false)) {
            val frame = rleFrame(blocks = 2, statedSize = stated)
            val plain = ZstdNative.decompressAtMost(frame, 0, frame.size, 2 * BLOCK)
            assertEquals(2 * BLOCK, plain.size)
            assertTrue(plain.all { it == FILL })
        }
    }

    @Test
    fun aShorterFrameIsZeroFilledToTheExtentSize() {
        val frame = rleFrame(blocks = 1, statedSize = true, blockSize = 100)
        val plain = BtrfsCompression.decompress(BtrfsCompression.ZSTD, frame, 0, frame.size, 4096, 4096)
        assertArrayEquals(ByteArray(100) { FILL } + ByteArray(4096 - 100), plain)
    }

    @Test
    fun theUnboundedCallResticUsesStillDecodes() {
        val frame = rleFrame(blocks = 2, statedSize = false)
        assertEquals(2 * BLOCK, ZstdNative.decompress(frame, 0, frame.size, -1).size)
    }

    private fun assertRefused(body: () -> Unit) {
        try {
            body()
        } catch (e: IOException) {
            return
        }
        throw AssertionError("decoded past the limit")
    }

    companion object {
        private const val BLOCK = 128 * 1024
        private const val FILL: Byte = 0x61

        /** A zstd frame of [blocks] RLE blocks of [blockSize] bytes each, with or without its size stated. */
        fun rleFrame(blocks: Int, statedSize: Boolean, blockSize: Int = BLOCK): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()))   // magic, little-endian
            // Frame header descriptor: a 4-byte content size or none; not single-segment, so a
            // window descriptor follows: 2^(10 + 7) = 128 KiB.
            out.write(if (statedSize) 0x80 else 0x00)
            out.write(0x38)
            if (statedSize) {
                val total = blocks.toLong() * blockSize
                for (i in 0 until 4) out.write(((total ushr (8 * i)) and 0xFF).toInt())
            }
            for (b in 0 until blocks) {
                val last = if (b == blocks - 1) 1 else 0
                val h = (blockSize shl 3) or (1 shl 1) or last   // RLE block
                out.write(h and 0xFF); out.write((h ushr 8) and 0xFF); out.write((h ushr 16) and 0xFF)
                out.write(FILL.toInt())
            }
            return out.toByteArray()
        }
    }
}
