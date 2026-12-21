package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.block.RawBlockDevice
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * The three committed images `scripts/make_btrfs_fixtures.sh` made with `mkfs.btrfs --compress`,
 * one each for zlib, LZO and zstd, read back to the SHA-256 of the files they were made from.
 * [BtrfsImageTest] covers the same ground with images it builds, but only where mkfs.btrfs is
 * new enough to compress; these run everywhere, so CI always reads compressed extents.
 */
class BtrfsCompressedFixtureTest {

    private class MemoryDevice(private val data: ByteArray) : RawBlockDevice {
        override val blockSize = 512
        override val blockCount = (data.size / 512).toLong()
        override fun readBlocks(startBlock: Long, blockCount: Int): ByteArray =
            data.copyOfRange((startBlock * 512).toInt(), ((startBlock + blockCount) * 512).toInt())
        override fun writeBlocks(startBlock: Long, data: ByteArray) = throw IOException("read-only")
        override fun close() {}
    }

    private fun check(algorithm: String) {
        val image = GZIPInputStream(javaClass.classLoader!!.getResourceAsStream("btrfs/$algorithm.img.gz")!!).use { it.readBytes() }
        val fs = BtrfsFileSystem.mount(MemoryDevice(image))
        try {
            assertEquals("fixture", fs.volumeLabel)
            assertEquals(listOf("inline.txt", "text.txt"), fs.rootDirectory.list().sorted())
            for ((name, size, sha) in FILES) {
                val f = fs.rootDirectory.search(name)!!
                assertEquals("$algorithm $name size", size, f.length)
                val buf = ByteBuffer.allocate(f.length.toInt() + 100)
                // Two reads that split an extent, then one past the end of the file.
                buf.limit(minOf(70_001, buf.capacity())); f.read(0, buf)
                buf.limit(buf.capacity()); f.read(buf.position().toLong(), buf)
                assertEquals("$algorithm $name read", size, buf.position().toLong())
                val digest = MessageDigest.getInstance("SHA-256").digest(buf.array().copyOf(size.toInt()))
                assertEquals("$algorithm $name", sha, digest.joinToString("") { "%02x".format(it) })
            }
        } finally {
            fs.unmount()
        }
    }

    @Test fun zlib() = check("zlib")

    @Test fun lzo() = check("lzo")

    @Test fun zstd() {
        assumeTrue("no host toolchain for the zstd decoder", hostLibrary())
        check("zstd")
    }

    companion object {
        private val FILES = listOf(
            Triple("text.txt", 244_893L, "4d903ca9e2aab4670c76823c0cfc6d64548fab93a3d33d115274da0ec0404c23"),
            Triple("inline.txt", 2_700L, "98bceb1e583eb2f5cbdf65eb40f4e4a872d66dd04764d8c96e26a8669ce78658"),
        )

        private val repo = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "scripts/build_host_native.sh").exists() }

        /** The desktop build of the app's native code, which holds the zstd decoder. */
        internal fun hostLibrary(): Boolean {
            if (System.getProperty("otg.native.hostlib") != null) return true
            fun missing(tool: String) = ProcessBuilder("sh", "-c", "command -v $tool").start().waitFor() != 0
            if (missing("gcc") || missing("g++")) return false
            val lib = File(repo, "disk-engine/build/host-native/libotg-host.so")
            val p = ProcessBuilder(File(repo, "scripts/build_host_native.sh").path, lib.path).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            if (p.waitFor() != 0) throw AssertionError("host build of the native code failed:\n$out")
            System.setProperty("otg.native.hostlib", lib.absolutePath)
            return true
        }
    }
}
