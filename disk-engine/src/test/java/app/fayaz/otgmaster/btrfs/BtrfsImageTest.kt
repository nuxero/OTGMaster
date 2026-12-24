package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.block.RawBlockDevice
import app.fayaz.otgmaster.disk.DiskMounter
import app.fayaz.otgmaster.fs.DetectedFilesystem
import app.fayaz.otgmaster.fs.FilesystemDetector
import app.fayaz.otgmaster.partition.DiskImageLayout
import me.jahnen.libaums.core.fs.UsbFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Reads Btrfs images that `mkfs.btrfs --rootdir` built from a folder, and checks every folder
 * listing, size and SHA-256 against that folder: across the four metadata checksums, node sizes
 * from 4 KiB (deep trees) to 64 KiB, zlib, LZO and zstd, subvolumes and a default subvolume,
 * and DUP data. Each case needs a mkfs.btrfs that has the option, and is skipped otherwise.
 */
class BtrfsImageTest {

    /** An image file as 512-byte sectors; it counts writes, which a read-only mount must not make. */
    private class ImageDevice(file: File) : RawBlockDevice {
        private val raf = RandomAccessFile(file, "r")
        var writes = 0
        override val blockSize = 512
        override val blockCount = file.length() / 512
        override fun readBlocks(startBlock: Long, blockCount: Int): ByteArray {
            val out = ByteArray(blockCount * blockSize)
            raf.seek(startBlock * blockSize)
            raf.readFully(out)
            return out
        }
        override fun writeBlocks(startBlock: Long, data: ByteArray) { writes++; throw IOException("read-only image") }
        override fun close() = raf.close()
    }

    @Test
    fun `a plain image reads back exactly, and is found and mounted by the engine`() {
        val img = image("plain")
        ImageDevice(img).use { dev ->
            val detected = FilesystemDetector.detect(dev)
            assertTrue(detected is DetectedFilesystem.Supported && detected.displayName == "Btrfs")
            assertTrue(DiskImageLayout.looksLikeDiskImage(dev.readBlocks(0, DiskImageLayout.HEAD_BYTES / 512)))
            assertEquals("Btrfs", DiskImageLayout.read(dev)!!.slices.single().fileSystem)

            // Mounted writable on request, it is still read-only.
            val fs = DiskMounter.mount(dev, readOnly = false) as BtrfsFileSystem
            assertEquals("otg-btrfs", fs.volumeLabel)
            assertEquals(dev.blockCount * 512, fs.capacity)
            assertTreeMatches(source, fs.rootDirectory)
            assertThrows(IOException::class.java) { fs.rootDirectory.createFile("new") }
            assertThrows(IOException::class.java) { fs.rootDirectory.search("hello.txt")!!.delete() }
            assertEquals(0, dev.writes)
            fs.unmount()
            assertThrows(IOException::class.java) { fs.rootDirectory.listFiles() }
        }
    }

    @Test
    fun `paths are found by name, case-sensitively, including non-ASCII names`() {
        mount(image("plain")) { fs ->
            val root = fs.rootDirectory
            assertEquals(5L, root.search("hello.txt")!!.length)
            assertNull(root.search("HELLO.TXT"))
            assertNotNull(root.search("Grüße/日本語.txt"))
            assertNotNull(root.search("/many/f2999"))
            assertNull(root.search("many/f3000"))
            assertNull(root.search("link"))          // symbolic links are left out
            assertNull(root.search("hello.txt/x"))
            assertEquals("/Grüße/日本語.txt", root.search("Grüße/日本語.txt")!!.absolutePath)
        }
    }

    @Test
    fun `small nodes make deep trees, which read the same`() {
        mount(image("node4k", "--nodesize", "4096")) { assertTreeMatches(source, it.rootDirectory) }
    }

    @Test
    fun `the largest node size reads the same`() {
        mount(image("node64k", "--nodesize", "65536")) { assertTreeMatches(source, it.rootDirectory) }
    }

    @Test
    fun `every metadata checksum is verified`() {
        for (csum in listOf("xxhash", "sha256", "blake2")) {
            mount(image("csum-$csum", "--csum", csum)) { assertTreeMatches(source, it.rootDirectory) }
        }
    }

    @Test
    fun `DUP data reads from its first copy`() {
        mount(image("dup", "--data", "dup", "--metadata", "dup")) { assertTreeMatches(source, it.rootDirectory) }
    }

    @Test
    fun `RAID0 data on one drive reads through its stripe map`() {
        val img = runCatching { image("raid0", "--data", "raid0", "--metadata", "single") }.getOrNull()
        assumeTrue("this mkfs.btrfs refuses RAID0 on one device", img != null)
        mount(img!!) { assertTreeMatches(source, it.rootDirectory) }
    }

    @Test
    fun `a filesystem across two drives is refused, saying why`() {
        val a = File(work, "two-a.img")
        val b = File(work, "two-b.img")
        for (f in listOf(a, b)) RandomAccessFile(f, "rw").use { it.setLength(300L shl 20) }
        val (rc, out) = run("mkfs.btrfs", "-q", "-f", "-d", "raid1", "-m", "raid1", a.path, b.path)
        assertEquals(out, 0, rc)
        ImageDevice(a).use { dev ->
            val e = assertThrows(IOException::class.java) { BtrfsFileSystem.mount(dev) }
            assertTrue(e.message, e.message!!.contains("spans 2 drives"))
        }
    }

    @Test
    fun `zlib, LZO and zstd extents decompress exactly`() {
        assumeTrue("mkfs.btrfs has no --compress", supports("--compress"))
        nativeLibrary()   // zstd goes through the app's own decoder
        for (algorithm in listOf("zlib", "lzo", "zstd")) {
            mount(image("compress-$algorithm", "--compress", algorithm)) { fs ->
                assertTreeMatches(source, fs.rootDirectory)
                // Read across extent boundaries in odd sizes, out of order.
                val f = fs.rootDirectory.search("text.txt")!!
                val want = File(source, "text.txt").readBytes()
                for (at in listOf(want.size - 1L, 0L, 131_071L, 131_072L, 1_000_003L)) {
                    val buf = ByteBuffer.allocate(70_001)
                    f.read(at, buf)
                    val n = buf.position()
                    assertEquals(minOf(70_001L, want.size - at).toInt(), n)
                    assertArrayEquals("$algorithm at $at", want.copyOfRange(at.toInt(), at.toInt() + n), buf.array().copyOf(n))
                }
            }
        }
    }

    @Test
    fun `subvolumes appear as folders, and the default subvolume is what mounts`() {
        assumeTrue("mkfs.btrfs has no --subvol", supports("--subvol"))
        mount(image("subvol", "--subvol", "rw:vol", "--subvol", "ro:vol/inner")) { fs ->
            assertTreeMatches(source, fs.rootDirectory)
            assertEquals(6L, fs.rootDirectory.search("vol/inner/deep.txt")!!.length)
        }
        mount(image("default-subvol", "--subvol", "default:vol")) { fs ->
            // Linux mounts the default subvolume: its contents are the root.
            assertTreeMatches(File(source, "vol"), fs.rootDirectory)
            assertNull(fs.rootDirectory.search("hello.txt"))
        }
    }

    @Test
    fun `a damaged primary superblock falls back to its copy, and no valid copy is an error`() {
        val img = image("plain")
        val damaged = File(img.parentFile, "damaged.img")
        img.copyTo(damaged, overwrite = true)
        RandomAccessFile(damaged, "rw").use { it.seek(0x10000 + 0x100); it.write(0x5A) }
        mount(damaged) { assertTreeMatches(source, it.rootDirectory) }
        RandomAccessFile(damaged, "rw").use { it.seek(0x4000000 + 0x100); it.write(0x5A) }
        ImageDevice(damaged).use { dev -> assertThrows(IOException::class.java) { BtrfsFileSystem.mount(dev) } }
    }

    @Test
    fun `a damaged tree node is read from its other copy, and two damaged copies are an error`() {
        val img = image("plain")
        val damaged = File(img.parentFile, "damaged-node.img")
        img.copyTo(damaged, overwrite = true)
        // The superblock's root tree pointer is a logical address; on a fresh single-device
        // image the system and metadata chunks map it 1:1, so find the node by its own bytenr.
        val root = ImageDevice(damaged).use { BtrfsVolume.open(it).superblock.root }
        fun flip(raf: RandomAccessFile, at: Long) { raf.seek(at + 0x200); val b = raf.read(); raf.seek(at + 0x200); raf.write(b xor 0xFF) }
        // Metadata on one drive is DUP by default: with the first copy damaged, the second is read.
        val first = RandomAccessFile(damaged, "rw").use { raf -> findNode(raf, root).also { flip(raf, it) } }
        val second = RandomAccessFile(damaged, "r").use { raf -> findNode(raf, root, after = first + 1) }
        assertTrue("the image's metadata is not DUP", second > first)
        mount(damaged) { assertTreeMatches(source, it.rootDirectory) }
        RandomAccessFile(damaged, "rw").use { raf -> flip(raf, second) }
        ImageDevice(damaged).use { dev ->
            val e = assertThrows(IOException::class.java) { BtrfsFileSystem.mount(dev) }
            assertTrue(e.message, e.message!!.contains("checksum"))
        }
    }

    // ---- Helpers ------------------------------------------------------------------------

    private fun findNode(raf: RandomAccessFile, bytenr: Long, after: Long = 0): Long {
        val b = ByteArray(8)
        var p = (after + 4095) / 4096 * 4096
        while (p + 0x38 < raf.length()) {
            raf.seek(p + 0x30); raf.readFully(b)
            if (BtrfsBytes.u64(b, 0) == bytenr) return p
            p += 4096
        }
        return -1
    }

    private fun mount(img: File, body: (BtrfsFileSystem) -> Unit) {
        ImageDevice(img).use { dev ->
            val fs = BtrfsFileSystem.mount(dev)
            try { body(fs) } finally { fs.unmount() }
            assertEquals(0, dev.writes)
        }
    }

    /** Every folder of [dir] and [mounted] lists the same names, and every file the same bytes. */
    private fun assertTreeMatches(dir: File, mounted: UsbFile) {
        val want = (dir.listFiles() ?: emptyArray())
            .filter { !Files.isSymbolicLink(it.toPath()) && (it.isDirectory || it.isFile) }
            .associateBy { it.name }
        val have = mounted.listFiles().associateBy { it.name }
        assertEquals("names in ${mounted.absolutePath}", want.keys.sorted(), have.keys.sorted())
        for ((name, f) in want) {
            val m = have.getValue(name)
            assertEquals("${m.absolutePath} is a folder", f.isDirectory, m.isDirectory)
            if (f.isDirectory) { assertTreeMatches(f, m); continue }
            assertEquals("${m.absolutePath} size", f.length(), m.length)
            assertEquals("${m.absolutePath} mtime", f.lastModified() / 1000, m.lastModified() / 1000)
            assertEquals("${m.absolutePath} content", sha256(f.readBytes()), sha256(readAll(m)))
        }
    }

    private fun readAll(f: UsbFile): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var at = 0L
        // An odd piece size, so reads start and end inside sectors and extents.
        val buf = ByteBuffer.allocate(48_271)
        while (true) {
            buf.clear()
            f.read(at, buf)
            if (buf.position() == 0) break
            out.write(buf.array(), 0, buf.position())
            at += buf.position()
        }
        return out.toByteArray()
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    companion object {
        private val repo = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "scripts/build_host_native.sh").exists() }

        private lateinit var work: File
        private lateinit var source: File
        private val images = HashMap<String, File>()
        private var help = ""

        private fun run(vararg cmd: String): Pair<Int, String> {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return p.waitFor() to out
        }

        private fun toolMissing(tool: String) = run("sh", "-c", "command -v $tool").first != 0

        private fun supports(option: String) = help.contains(option)

        private var nativeReady = false

        private fun nativeLibrary() {
            if (nativeReady) return
            assumeTrue("no host toolchain", !toolMissing("gcc") && !toolMissing("g++"))
            val lib = File(repo, "disk-engine/build/host-native/libotg-host.so")
            val (rc, out) = run(File(repo, "scripts/build_host_native.sh").path, lib.path)
            if (rc != 0) throw AssertionError("host build of the native code failed:\n$out")
            System.setProperty("otg.native.hostlib", lib.absolutePath)
            nativeReady = true
        }

        /** The image of [source] made with [options], built once. */
        private fun image(name: String, vararg options: String): File = images.getOrPut(name) {
            val img = File(work, "$name.img")
            val (rc, out) = run("mkfs.btrfs", "-q", "-f", "-L", "otg-btrfs", "--rootdir", source.path, "--shrink",
                *options, img.path)
            if (rc != 0) throw AssertionError("mkfs.btrfs ${options.joinToString(" ")} failed:\n$out")
            img
        }

        @BeforeClass
        @JvmStatic
        fun buildSource() {
            assumeTrue("mkfs.btrfs not available", !toolMissing("mkfs.btrfs"))
            help = run("mkfs.btrfs", "--help").second
            assumeTrue("mkfs.btrfs has no --rootdir", supports("--rootdir"))
            work = Files.createTempDirectory("btrfs").toFile().apply { deleteOnExit() }
            source = File(work, "root").apply { mkdirs() }
            val r = java.util.Random(42)
            fun file(path: String, bytes: ByteArray) = File(source, path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
            fun random(n: Int) = ByteArray(n).also { r.nextBytes(it) }
            file("hello.txt", "hello".toByteArray())
            file("empty", ByteArray(0))
            file("inline.txt", ByteArray(2000) { "inline data "[it % 12].code.toByte() })
            for (n in listOf(4095, 4096, 4097, 65_537)) file("sizes/$n.bin", random(n))
            file("random.bin", random(300_000))
            // Compresses well, with enough variety that LZO and zstd use every kind of match.
            val words = List(400) { String(CharArray(2 + r.nextInt(8)) { 'a' + r.nextInt(26) }) }
            file("text.txt", buildString { while (length < 1_500_000) append(words[r.nextInt(words.size)]).append(' ') }.toByteArray())
            // A sparse file: holes before, between and after its data.
            RandomAccessFile(File(source, "sparse.bin"), "rw").use { f ->
                f.setLength(10L shl 20); f.seek(3L shl 20); f.write(random(10_000)); f.seek(8_000_000); f.write("tail".toByteArray())
            }
            for (i in 0 until 3000) file("many/f$i", "$i\n".toByteArray())
            file("Grüße/日本語.txt", "unicode".toByteArray())
            file("a/b/c/d/deep.txt", "deep".toByteArray())
            file("vol/inside.txt", "nested".toByteArray())
            file("vol/inner/deep.txt", "inner!".toByteArray())
            Files.createSymbolicLink(File(source, "link").toPath(), File("hello.txt").toPath())
            Files.createLink(File(source, "a/hardlink").toPath(), File(source, "hello.txt").toPath())
            run("mkfifo", File(source, "fifo").path)
        }
    }
}
