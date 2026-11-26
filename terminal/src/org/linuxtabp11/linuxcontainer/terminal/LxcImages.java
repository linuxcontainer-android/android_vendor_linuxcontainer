// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * The system container images of linuxcontainers.org (the ones of LXC and
 * Incus): a root filesystem per distribution, release and architecture, with
 * its SHA-256 sums. Blocking calls: off the main thread.
 */
final class LxcImages {
    private static final String SERVER = "https://images.linuxcontainers.org";
    private static final String INDEX = SERVER + "/meta/1.0/index-system";
    private static final String ARCH = "arm64";
    private static final String VARIANT = "default";
    private static final String ROOTFS = "rootfs.tar.xz";

    /** An image: distribution, release, and where its files are. */
    static final class Image {
        final String distribution;
        final String release;
        final String path;

        Image(String distribution, String release, String path) {
            this.distribution = distribution;
            this.release = release;
            this.path = path;
        }

        /** A container name for it: debian-trixie */
        String defaultName() {
            return (distribution + "-" + release).toLowerCase().replaceAll("[^a-z0-9._-]", "-");
        }

        @Override
        public String toString() {
            return distribution + " " + release;
        }
    }

    interface Progress {
        void onProgress(long done, long total);
    }

    private LxcImages() {
    }

    /** The images for this device: arm64, default variant. */
    static List<Image> list() throws IOException {
        List<Image> images = new ArrayList<>();
        for (String line : get(INDEX).split("\n")) {
            String[] f = line.split(";");
            // distribution;release;architecture;variant;timestamp;path
            if (f.length < 6 || !ARCH.equals(f[2]) || !VARIANT.equals(f[3])) continue;
            images.add(new Image(f[0], f[1], f[5]));
        }
        return images;
    }

    /**
     * Downloads the root filesystem (tar.xz) of an image into a file, and
     * checks it against the SHA-256 sums the server gives.
     */
    static void downloadRootfs(Image image, File out, Progress progress)
            throws IOException {
        String base = SERVER + image.path;
        String expected = null;
        for (String line : get(base + "SHA256SUMS").split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length == 2 && ROOTFS.equals(f[1])) expected = f[0];
        }
        if (expected == null) throw new IOException("no checksum for " + ROOTFS);

        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        HttpURLConnection c = open(base + ROOTFS);
        long total = c.getContentLengthLong();
        try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(out)) {
            byte[] buf = new byte[1 << 16];
            long done = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                sha256.update(buf, 0, n);
                done += n;
                progress.onProgress(done, total);
            }
        } finally {
            c.disconnect();
        }
        String actual = HexFormat.of().formatHex(sha256.digest());
        if (!actual.equalsIgnoreCase(expected)) {
            out.delete();
            throw new IOException("checksum mismatch for " + ROOTFS);
        }
    }

    /** The size of the download of an image (its compressed root filesystem), or -1. */
    static long downloadSize(Image image) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(SERVER + image.path + ROOTFS)
                    .openConnection();
            c.setRequestMethod("HEAD");
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(true);
            try {
                return c.getResponseCode() == HttpURLConnection.HTTP_OK
                        ? c.getContentLengthLong() : -1;
            } finally {
                c.disconnect();
            }
        } catch (IOException e) {
            return -1;
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        if (c.getResponseCode() != HttpURLConnection.HTTP_OK) {
            int code = c.getResponseCode();
            c.disconnect();
            throw new IOException(url + ": HTTP " + code);
        }
        return c;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = open(url);
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
        } finally {
            c.disconnect();
        }
        return sb.toString();
    }
}
