package app.fayaz.otgmaster.btrfs

/**
 * One folder or regular file on a Btrfs volume: inode [ino] of subvolume [tree], which is all
 * the reader needs to find it again. Times are milliseconds since the epoch.
 */
class BtrfsNode(
    val tree: Long,
    val ino: Long,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val createdAt: Long,
    val lastModified: Long,
    val lastAccessed: Long,
)
