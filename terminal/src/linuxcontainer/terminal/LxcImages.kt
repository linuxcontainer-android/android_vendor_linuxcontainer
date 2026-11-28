// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale

/**
 * The system container images of linuxcontainers.org (the ones of LXC and
 * Incus): a root filesystem per distribution, release and architecture, with
 * its SHA-256 sums. Blocking calls: off the main thread.
 */
object LxcImages {
    private const val SERVER = "https://images.linuxcontainers.org"
    private const val INDEX = "$SERVER/meta/1.0/index-system"
    private const val ARCH = "arm64"
    private const val VARIANT = "default"
    private const val ROOTFS = "rootfs.tar.xz"

    /** An image: distribution, release, and where its files are. */
    class Image(val distribution: String, val release: String, val path: String) {
        /** A container name for it: debian-trixie */
        fun defaultName(): String =
            "$distribution-$release".lowercase(Locale.ROOT).replace(Regex("[^a-z0-9._-]"), "-")

        override fun toString() = "$distribution $release"
    }

    /** The images for this device: arm64, default variant. */
    fun list(): List<Image> =
        get(INDEX).lineSequence()
            .map { it.split(";") }
            // distribution;release;architecture;variant;timestamp;path
            .filter { it.size >= 6 && it[2] == ARCH && it[3] == VARIANT }
            .map { Image(it[0], it[1], it[5]) }
            .toList()

    /**
     * Downloads the root filesystem (tar.xz) of an image into a file, and
     * checks it against the SHA-256 sums the server gives.
     */
    fun downloadRootfs(image: Image, out: File, progress: (done: Long, total: Long) -> Unit) {
        val base = SERVER + image.path
        val expected = get(base + "SHA256SUMS").lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .lastOrNull { it.size == 2 && it[1] == ROOTFS }?.get(0)
            ?: throw IOException("no checksum for $ROOTFS")

        val sha256 = MessageDigest.getInstance("SHA-256")
        val c = open(base + ROOTFS)
        val total = c.contentLengthLong
        try {
            c.inputStream.use { input ->
                out.outputStream().use { os ->
                    val buf = ByteArray(1 shl 16)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                        sha256.update(buf, 0, n)
                        done += n
                        progress(done, total)
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        if (!HexFormat.of().formatHex(sha256.digest()).equals(expected, ignoreCase = true)) {
            out.delete()
            throw IOException("checksum mismatch for $ROOTFS")
        }
    }

    /** The size of the download of an image (its compressed root filesystem), or -1. */
    fun downloadSize(image: Image): Long = try {
        val c = URL(SERVER + image.path + ROOTFS).openConnection() as HttpURLConnection
        c.requestMethod = "HEAD"
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.instanceFollowRedirects = true
        try {
            if (c.responseCode == HttpURLConnection.HTTP_OK) c.contentLengthLong else -1
        } finally {
            c.disconnect()
        }
    } catch (e: IOException) {
        -1
    }

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        val code = c.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            c.disconnect()
            throw IOException("$url: HTTP $code")
        }
        return c
    }

    private fun get(url: String): String {
        val c = open(url)
        try {
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            c.disconnect()
        }
    }
}
