package app.fayaz.otgmaster.btrfs

import app.fayaz.otgmaster.block.ByteDriverRawView
import app.fayaz.otgmaster.block.RawBlockDevice
import app.fayaz.otgmaster.block.ReadOnlyRawBlockDevice
import app.fayaz.otgmaster.fs.FilesystemDetector
import me.jahnen.libaums.core.driver.BlockDeviceDriver
import me.jahnen.libaums.core.fs.FileSystem
import me.jahnen.libaums.core.fs.FileSystemCreator
import me.jahnen.libaums.core.partition.PartitionTableEntry

/**
 * libaums' hook for Btrfs, and [mount] for DiskMounter's direct route. It accepts a volume with
 * "_BHRfS_M" in its superblock at 64 KiB. Btrfs is always read-only: the device it is handed
 * refuses every write.
 */
class BtrfsFileSystemCreator : FileSystemCreator {

    /** The libaums factory route, over the byte device's blocks. */
    override fun read(entry: PartitionTableEntry, blockDevice: BlockDeviceDriver): FileSystem? =
        mount(ByteDriverRawView(blockDevice))

    companion object {
        /**
         * The Btrfs volume on [device], read-only; null when there is no Btrfs signature.
         * @throws java.io.IOException once the signature matched but the volume cannot be opened,
         *   so the caller can say why
         */
        fun mount(device: RawBlockDevice): BtrfsFileSystem? {
            if (!BtrfsFileSystem.hasSignature(FilesystemDetector.readHead(device, 0))) return null
            return BtrfsFileSystem.mount(ReadOnlyRawBlockDevice(device))
        }
    }
}
