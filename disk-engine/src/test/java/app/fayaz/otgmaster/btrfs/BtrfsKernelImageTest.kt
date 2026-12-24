package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.block.RawBlockDevice
import me.jahnen.libaums.core.fs.UsbFile
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * BtrfsFileSystem against a volume Linux itself wrote, not mkfs.btrfs: compressed by the kernel,
 * overwritten in place, preallocated, snapshotted. Set BTRFS_IMAGE to the image and BTRFS_SHA256
 * to `sha256sum` output Linux took of every regular file on it ("<hash>  ./path", one per line,
 * as the `find . -type f | sort | ... sha256sum` line in TEST_DATA.md writes, outside the volume). Every file must read back to its hash, and
 * the reader must list exactly those files. Skipped otherwise: the image is not in the
 * repository. `docs/TEST_DATA.md` §1.3 says how one was made.
 */
class BtrfsKernelImageTest {

    private class ImageDevice(file: File) : RawBlockDevice {
        private val raf = RandomAccessFile(file, "r")
        override val blockSize = 512
        override val blockCount = file.length() / blockSize
        override fun readBlocks(startBlock: Long, blockCount: Int): ByteArray =
            ByteArray(blockCount * blockSize).also { raf.seek(startBlock * blockSize); raf.readFully(it) }
        override fun writeBlocks(startBlock: Long, data: ByteArray) = throw IOException("read-only")
        override fun close() = raf.close()
    }

    private fun sha(f: UsbFile): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(1 shl 20)
        var off = 0L
        while (true) {
            buf.clear(); f.read(off, buf)
            if (buf.position() == 0) break
            md.update(buf.array(), 0, buf.position()); off += buf.position()
        }
        assertEquals("${f.absolutePath} read to its length", f.length, off)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun files(dir: UsbFile, out: MutableMap<String, UsbFile>) {
        for (f in dir.listFiles()) if (f.isDirectory) files(f, out) else out["." + f.absolutePath] = f
    }

    @Test
    fun `every file Linux wrote reads back to the hash Linux took`() {
        val image = System.getenv("BTRFS_IMAGE")
        val manifest = System.getenv("BTRFS_SHA256")
        assumeTrue("BTRFS_IMAGE and BTRFS_SHA256 not set", image != null && manifest != null)
        // Linux compresses with zstd too, which the app decodes natively.
        assumeTrue("no host toolchain for the zstd decoder", BtrfsCompressedFixtureTest.hostLibrary())
        val want = File(manifest!!).readLines().filter { it.isNotBlank() }
            .associate { line -> line.substring(66) to line.substring(0, 64) }
        ImageDevice(File(image!!)).use { dev ->
            val fs = BtrfsFileSystem.mount(dev)
            try {
                val have = HashMap<String, UsbFile>().also { files(fs.rootDirectory, it) }
                assertEquals(want.keys.sorted(), have.keys.sorted())
                for ((path, hash) in want) assertEquals(path, hash, sha(have.getValue(path)))
            } finally {
                fs.unmount()
            }
        }
    }
}
