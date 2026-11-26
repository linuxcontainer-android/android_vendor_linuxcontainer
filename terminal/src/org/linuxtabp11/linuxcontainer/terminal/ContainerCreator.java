// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.os.ParcelFileDescriptor;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.linuxtabp11.linuxcontainer.ILinuxContainerService;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * Creates a container from an image of linuxcontainers.org: downloads its
 * root filesystem (checked against the SHA-256 sums of the server),
 * decompresses it here (Android has no xz) and streams it to linuxcontainerd
 * as a tar archive in the GNU format. Blocking: off the main thread.
 */
final class ContainerCreator {
    /** Where a creation is. */
    interface Progress {
        /** PERCENT: 0-100, or -1 when unknown; MB: what is unpacked so far. */
        void onDownloading(int percent);

        void onUnpacking(long mb);
    }

    private ContainerCreator() {
    }

    static void create(ILinuxContainerService service, File cache, LxcImages.Image image,
            String name, long sizeBytes, Progress progress) throws Exception {
        File archive = new File(cache, "rootfs-" + name + ".tar.xz");
        try {
            LxcImages.downloadRootfs(image, archive, (done, total) ->
                    progress.onDownloading(total > 0 ? (int) (done * 100 / total) : -1));
            progress.onUnpacking(0);
            unpackInto(service, archive, name, sizeBytes, progress);
        } finally {
            archive.delete();
        }
    }

    /*
     * Rewritten on the way in the GNU format: the tar of Android (toybox)
     * knows the long names of pax headers but not their long link targets
     * ("linkpath", Fedora has hard links past 100 characters), which GNU
     * long-link records carry. Extended attributes are dropped: toybox ignores
     * them, and file capabilities cannot be set on Android anyway.
     */
    private static void unpackInto(ILinuxContainerService service, File archive, String name,
            long sizeBytes, Progress progress) throws Exception {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        IOException[] failure = new IOException[1];
        Thread writer = new Thread(() -> {
            try (TarArchiveInputStream in = new TarArchiveInputStream(new XZInputStream(
                         new BufferedInputStream(new FileInputStream(archive), 1 << 16)));
                 TarArchiveOutputStream out = new TarArchiveOutputStream(
                         new BufferedOutputStream(
                                 new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]),
                                 1 << 16))) {
                out.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
                out.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_STAR);
                byte[] buf = new byte[1 << 16];
                long done = 0;
                long shown = 0;
                TarArchiveEntry entry;
                while ((entry = in.getNextTarEntry()) != null) {
                    TarArchiveEntry e = copyEntry(entry);
                    out.putArchiveEntry(e);
                    if (e.isFile() && !e.isLink()) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            done += n;
                        }
                    }
                    out.closeArchiveEntry();
                    if (done - shown > (16 << 20)) {
                        shown = done;
                        progress.onUnpacking(done >> 20);
                    }
                }
                out.finish();
            } catch (IOException e) {
                failure[0] = e;
            }
        }, "LinuxTerminalUnpack");
        writer.start();
        try {
            service.createContainer(name, pipe[0], sizeBytes);
        } finally {
            /* A failure on the other side ends the writer (EPIPE) */
            pipe[0].close();
            writer.join();
        }
        if (failure[0] != null) throw failure[0];
    }

    /* The same entry, without its pax headers: name, link, mode, owner, times, size */
    private static TarArchiveEntry copyEntry(TarArchiveEntry in) {
        byte type = in.isLink() ? TarConstants.LF_LINK
                : in.isSymbolicLink() ? TarConstants.LF_SYMLINK
                : in.isDirectory() ? TarConstants.LF_DIR
                : in.isCharacterDevice() ? TarConstants.LF_CHR
                : in.isBlockDevice() ? TarConstants.LF_BLK
                : in.isFIFO() ? TarConstants.LF_FIFO
                : TarConstants.LF_NORMAL;
        TarArchiveEntry e = new TarArchiveEntry(in.getName(), type);
        if (in.isLink() || in.isSymbolicLink()) e.setLinkName(in.getLinkName());
        e.setMode(in.getMode());
        e.setUserId(in.getLongUserId());
        e.setGroupId(in.getLongGroupId());
        e.setModTime(in.getModTime());
        if (in.isCharacterDevice() || in.isBlockDevice()) {
            e.setDevMajor(in.getDevMajor());
            e.setDevMinor(in.getDevMinor());
        }
        if (in.isFile() && !in.isLink()) e.setSize(in.getSize());
        return e;
    }
}
