package app.fayaz.otgmaster.backup.restic

import java.io.IOException

/**
 * zstd's own decoder (disk-engine/src/main/cpp/zstd, docs/VENDOR_FIXES.md). Restic compresses by
 * default since format 2, so every repository a desktop made needs it. A pure-Java decoder
 * was used first and passed on the host, but read fields of sun.misc.Unsafe that Android
 * does not have: the first compressed file crashed the app with NoSuchFieldError.
 */
object ZstdNative {
    init {
        // Host unit tests load a desktop build of the same sources instead.
        val hostLib = System.getProperty("otg.native.hostlib")
        if (hostLib != null) System.load(hostLib) else System.loadLibrary("veracrypt-native")
    }

    /**
     * Decompresses [length] bytes of [src] from [offset]. [expected] is the decompressed size
     * when the caller knows it, and anything else in that case is an error; -1 takes it from
     * the frame, or decodes in pieces if the frame does not state it.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun decompress(src: ByteArray, offset: Int, length: Int, expected: Int): ByteArray

    /**
     * As [decompress] with -1, but refuses a frame that would decompress to more than [limit]
     * bytes before allocating for it, whether the frame states its size or not: for a caller
     * that knows only an upper bound. Btrfs's limit on an extent's size does not bind what its
     * zstd frame says, and a frame of a few KiB can state, or expand to, gigabytes.
     *
     * The window the decoder allocates for is capped too, at 128 KiB (Linux's Btrfs window) or
     * the power of two that holds [limit] if larger: a frame that does not state its size is
     * decoded in pieces, with a buffer sized from the window the frame declares, up to 128 MiB,
     * before any output is checked. A frame declaring a larger window is refused.
     */
    @JvmStatic
    @Throws(IOException::class)
    external fun decompressAtMost(src: ByteArray, offset: Int, length: Int, limit: Int): ByteArray
}
