package io.github.sy220284.codexandroid

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.InputStream

/** Bind a portable export entry to its approved regular file object before
 * opening the destination. A path/length check alone permits same-size
 * replacements between planning and opening. Verify the actual opened FD. */
internal data class BackupExportSource private constructor(
    private val device: Long, private val inode: Long, val size: Long,
    private val modified: Long, private val changed: Long
) {
    private fun matches(stat: StructStat): Boolean =
        OsConstants.S_ISREG(stat.st_mode) && stat.st_dev == device && stat.st_ino == inode &&
            stat.st_size == size && stat.st_mtime == modified && stat.st_ctime == changed

    fun <T> read(file: File, consume: (InputStream) -> T): T {
        require(matches(Os.lstat(file.absolutePath))) { "备份文件在导出前发生变化：" + file.name }
        // Reject final-component links and never block opening a replaced FIFO.
        // fstat binds the approved inode even if an ancestor changed during open.
        val fd = Os.open(file.absolutePath,
            OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            require(matches(Os.fstat(fd))) { "备份文件身份已变化：" + file.name }
            val result = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd))
                .buffered().use(consume)
            require(matches(Os.fstat(fd)) && matches(Os.lstat(file.absolutePath))) {
                "备份文件在读取期间发生变化：" + file.name
            }
            return result
        } finally {
            Os.close(fd)
        }
    }

    companion object {
        fun capture(file: File): BackupExportSource {
            val stat = Os.lstat(file.absolutePath)
            require(OsConstants.S_ISREG(stat.st_mode) && stat.st_size >= 0) {
                "备份包含不可移植的文件：" + file.name
            }
            return BackupExportSource(stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime)
        }
    }
}
