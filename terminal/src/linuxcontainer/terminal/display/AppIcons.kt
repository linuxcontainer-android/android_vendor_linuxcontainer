// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal.display

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.FileInputStream
import java.util.Locale
import linuxcontainer.ILinuxContainerService

/**
 * The icons of the container programs, as their desktop entries give them
 * (freedesktop: applications/APP_ID.desktop, Icon= in the hicolor theme or
 * pixmaps), read with the rights of the user. PNG only: Android draws no SVG.
 */
class AppIcons {
    private val cache = mutableMapOf<String, Bitmap?>()

    /** The icon of APP_ID in CONTAINER, or null. Blocking: not on the main thread. */
    @Synchronized
    fun icon(service: ILinuxContainerService, container: String, user: String,
             appId: String): Bitmap? {
        if (appId.isEmpty() || '/' in appId) return null
        val key = "$container/$appId"
        if (key in cache) return cache[key]
        val icon = try {
            /* The name of the program is often the one of its icon */
            find(service, container, user, desktopIcon(service, container, user, appId) ?: appId)
        } catch (e: RuntimeException) {
            Log.w(TAG, "icon of $appId", e)
            null
        }
        cache[key] = icon
        return icon
    }

    /** The icon of the theme named NAME (as a program names it), or null. Blocking. */
    @Synchronized
    fun named(service: ILinuxContainerService, container: String, user: String,
              name: String): Bitmap? {
        if (name.isEmpty() || '/' in name) return null
        val key = "$container/icon:$name"
        if (key in cache) return cache[key]
        val icon = try {
            find(service, container, user, name)
        } catch (e: RuntimeException) {
            Log.w(TAG, "icon $name", e)
            null
        }
        cache[key] = icon
        return icon
    }

    /* Icon= and StartupWMClass= of a desktop entry */
    private class Entry(val icon: String?, val wmClass: String?)

    /*
     * The Icon= of the desktop entry of APP_ID: APP_ID.desktop, else one named
     * *.APP_ID.desktop (org.xfce.mousepad for mousepad), else one whose
     * StartupWMClass is APP_ID; case does not matter for the last two
     */
    private fun desktopIcon(service: ILinuxContainerService, container: String, user: String,
                            appId: String): String? {
        val home = if (user == "root") "/root" else "/home/$user"
        val dirs = listOf("$home/.local/share/applications", "/usr/local/share/applications",
                "/usr/share/applications", "/var/lib/flatpak/exports/share/applications")
        for (dir in dirs) {
            parse(read(service, container, user, "$dir/$appId.desktop"))?.icon?.let { return it }
        }
        val lower = appId.lowercase(Locale.ROOT)
        var byClass: String? = null
        for (dir in dirs) {
            val files = try {
                service.listFiles(container, user, dir)
            } catch (e: Exception) {
                continue
            }
            for (f in files) {
                val name = f.name.lowercase(Locale.ROOT)
                if (f.directory || !name.endsWith(".desktop")) continue
                val byName = name.endsWith(".$lower.desktop")
                if (!byName && byClass != null) continue
                val entry = parse(read(service, container, user, "$dir/${f.name}")) ?: continue
                val icon = entry.icon ?: continue
                if (byName) return icon
                if (entry.wmClass.equals(appId, ignoreCase = true)) byClass = icon
            }
        }
        return byClass
    }

    private fun parse(data: ByteArray?): Entry? {
        data ?: return null
        var inEntry = false
        var icon: String? = null
        var wmClass: String? = null
        for (raw in String(data, Charsets.UTF_8).lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("[") -> inEntry = line == "[Desktop Entry]"
                inEntry && line.startsWith("Icon=") -> icon = line.substring(5).trim()
                inEntry && line.startsWith("StartupWMClass=") -> wmClass = line.substring(15).trim()
            }
        }
        return Entry(icon, wmClass)
    }

    private fun find(service: ILinuxContainerService, container: String, user: String,
                     name: String): Bitmap? {
        if (name.startsWith("/")) return decode(read(service, container, user, name))
        for (size in SIZES) {
            decode(read(service, container, user,
                    "/usr/share/icons/hicolor/$size/apps/$name.png"))?.let { return it }
        }
        return decode(read(service, container, user, "/usr/share/pixmaps/$name.png"))
    }

    private fun decode(data: ByteArray?): Bitmap? =
        data?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }

    private fun read(service: ILinuxContainerService, container: String, user: String,
                     path: String): ByteArray? = try {
        service.openFile(container, user, path, "r").use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readNBytes(MAX_BYTES) }
                .takeIf { it.size < MAX_BYTES }
        }
    } catch (e: Exception) {
        null  // not there
    }

    private companion object {
        const val TAG = "LinuxDisplay"
        val SIZES = listOf("256x256", "192x192", "128x128", "96x96", "72x72", "64x64", "48x48")
        const val MAX_BYTES = 4 shl 20
    }
}
