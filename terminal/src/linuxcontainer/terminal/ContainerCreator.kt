// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.os.ParcelFileDescriptor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.concurrent.thread
import linuxcontainer.ILinuxContainerService
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.tukaani.xz.XZInputStream

/**
 * Creates a container from an image of linuxcontainers.org: downloads its
 * root filesystem (checked against the SHA-256 sums of the server),
 * decompresses it here (Android has no xz) and streams it to linuxcontainerd
 * as a tar archive in the GNU format. Blocking: off the main thread.
 */
object ContainerCreator {
    /** Where a creation is. */
    interface Progress {
        /** PERCENT: 0-100, or -1 when unknown; MB: what is unpacked so far. */
        fun onDownloading(percent: Int)

        fun onUnpacking(mb: Long)
    }

    fun create(service: ILinuxContainerService, cache: File, image: LxcImages.Image, name: String,
               sizeBytes: Long, progress: Progress) {
        val archive = File(cache, "rootfs-$name.tar.xz")
        try {
            LxcImages.downloadRootfs(image, archive) { done, total ->
                progress.onDownloading(if (total > 0) (done * 100 / total).toInt() else -1)
            }
            progress.onUnpacking(0)
            unpackInto(service, archive, name, sizeBytes, progress)
        } finally {
            archive.delete()
        }
    }

    /*
     * Rewritten on the way in the GNU format: the tar of Android (toybox)
     * knows the long names of pax headers but not their long link targets
     * ("linkpath", Fedora has hard links past 100 characters), which GNU
     * long-link records carry. Extended attributes are dropped: toybox ignores
     * them, and file capabilities cannot be set on Android anyway. The writer
     * is a thread of its own: it runs while the service reads the other end.
     */
    private fun unpackInto(service: ILinuxContainerService, archive: File, name: String,
                           sizeBytes: Long, progress: Progress) {
        val (read, write) = ParcelFileDescriptor.createPipe()
        var failure: IOException? = null
        val writer = thread(name = "LinuxTerminalUnpack") {
            try {
                TarArchiveInputStream(XZInputStream(BufferedInputStream(
                        FileInputStream(archive), 1 shl 16))).use { input ->
                    TarArchiveOutputStream(BufferedOutputStream(
                            ParcelFileDescriptor.AutoCloseOutputStream(write), 1 shl 16)).use { out ->
                        out.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                        out.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_STAR)
                        val buf = ByteArray(1 shl 16)
                        var done = 0L
                        var shown = 0L
                        while (true) {
                            val entry = input.nextTarEntry ?: break
                            val e = copyEntry(entry)
                            out.putArchiveEntry(e)
                            if (e.isFile && !e.isLink) {
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    done += n
                                }
                            }
                            out.closeArchiveEntry()
                            if (done - shown > (16 shl 20)) {
                                shown = done
                                progress.onUnpacking(done shr 20)
                            }
                        }
                        out.finish()
                    }
                }
            } catch (e: IOException) {
                failure = e
            }
        }
        try {
            service.createContainer(name, read, sizeBytes)
        } finally {
            /* A failure on the other side ends the writer (EPIPE) */
            read.close()
            writer.join()
        }
        failure?.let { throw it }
    }

    /* The same entry, without its pax headers: name, link, mode, owner, times, size */
    private fun copyEntry(input: TarArchiveEntry): TarArchiveEntry {
        val type = when {
            input.isLink -> TarConstants.LF_LINK
            input.isSymbolicLink -> TarConstants.LF_SYMLINK
            input.isDirectory -> TarConstants.LF_DIR
            input.isCharacterDevice -> TarConstants.LF_CHR
            input.isBlockDevice -> TarConstants.LF_BLK
            input.isFIFO -> TarConstants.LF_FIFO
            else -> TarConstants.LF_NORMAL
        }
        return TarArchiveEntry(input.name, type).apply {
            if (input.isLink || input.isSymbolicLink) linkName = input.linkName
            mode = input.mode
            setUserId(input.longUserId)
            setGroupId(input.longGroupId)
            modTime = input.modTime
            if (input.isCharacterDevice || input.isBlockDevice) {
                devMajor = input.devMajor
                devMinor = input.devMinor
            }
            if (input.isFile && !input.isLink) size = input.size
        }
    }
}
