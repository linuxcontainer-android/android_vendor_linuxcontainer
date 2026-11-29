// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.ServiceSpecificException
import java.io.FileInputStream
import linuxcontainer.ILinuxContainerService

/**
 * The Wayland sessions a container has, as the display managers (GDM, SDDM)
 * find them: the desktop entries of /usr/share/wayland-sessions (freedesktop),
 * installed with each desktop (KDE Plasma, labwc, sway...). The container
 * runs; blocking, off the main thread.
 */
object DesktopSessions {
    /** A session: its name, and the command that starts it. */
    class Session(val file: String, val name: String, val command: String)

    private const val DIR = "/usr/share/wayland-sessions"
    private const val PREFIX = "desktop_sessions."

    /*
     * As last listed (the files of a container are read while it runs): null
     * if never, empty if it has none. Kept with the settings of the app.
     */
    fun cached(context: Context, container: String): List<Session>? {
        val text = TerminalSettings(context).prefs().getString(PREFIX + container, null) ?: return null
        return text.lines().filter { it.isNotEmpty() }.mapNotNull { line ->
            val f = line.split('\t')
            if (f.size == 3) Session(f[0], f[1], f[2]) else null
        }
    }

    /** Lists them (the container runs) and keeps the list for when it does not. */
    fun refresh(context: Context, service: ILinuxContainerService, container: String,
                user: String): List<Session> {
        val sessions = list(service, container, user)
        val text = sessions.joinToString("\n") { listOf(it.file, it.name, it.command)
            .joinToString("\t") { f -> f.replace('\t', ' ').replace('\n', ' ') } }
        TerminalSettings(context).prefs().edit().putString(PREFIX + container, text).apply()
        return sessions
    }

    fun forget(context: Context, container: String) {
        TerminalSettings(context).prefs().edit().remove(PREFIX + container).apply()
    }

    fun list(service: ILinuxContainerService, container: String, user: String): List<Session> {
        val entries = try {
            service.listFiles(container, user, DIR)
        } catch (e: ServiceSpecificException) {
            return emptyList()  // none: no desktop installed
        }
        return entries.filter { !it.directory && it.name.endsWith(".desktop") }
            .sortedBy { it.name }
            .mapNotNull { e ->
                val text = try {
                    read(service.openFile(container, user, "$DIR/${e.name}", "r"))
                } catch (ex: Exception) {
                    return@mapNotNull null
                }
                parse(e.name, text)
            }
    }

    private fun read(pfd: ParcelFileDescriptor): String =
        pfd.use { FileInputStream(it.fileDescriptor).use { s -> String(s.readBytes()) } }

    /* The [Desktop Entry] group: Name, Exec; Hidden and NoDisplay leave it out */
    private fun parse(file: String, text: String): Session? {
        var inEntry = false
        val keys = mutableMapOf<String, String>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.startsWith("[")) {
                inEntry = line == "[Desktop Entry]"
                continue
            }
            if (!inEntry || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            keys.putIfAbsent(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
        }
        if (keys["Hidden"] == "true" || keys["NoDisplay"] == "true") return null
        /* Field codes (%U, %f...) mean nothing to a session */
        val command = keys["Exec"]?.replace(Regex("%[a-zA-Z]"), "")?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        return Session(file, keys["Name"] ?: file.removeSuffix(".desktop"), command)
    }
}
