// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale

/**
 * The distributions of the images of linuxcontainers.org: the names people
 * know them by and a color each (for the avatars of the containers), and
 * which one each container was created from.
 */
object Distributions {
    private const val PREFS = "distributions"
    private const val OTHER_COLOR = 0xFF546E7A.toInt()

    private class Known(val name: String, val color: Int)

    /* The main color of each distribution's own identity */
    private val KNOWN = mapOf(
        "almalinux" to Known("AlmaLinux", 0xFF0F4266.toInt()),
        "alpine" to Known("Alpine Linux", 0xFF0D597F.toInt()),
        "alt" to Known("ALT Linux", 0xFFF7C600.toInt()),
        "archlinux" to Known("Arch Linux", 0xFF1793D1.toInt()),
        "busybox" to Known("BusyBox", 0xFF5D4037.toInt()),
        "centos" to Known("CentOS Stream", 0xFF262577.toInt()),
        "debian" to Known("Debian", 0xFFA80030.toInt()),
        "devuan" to Known("Devuan", 0xFF4B4B4B.toInt()),
        "fedora" to Known("Fedora", 0xFF51A2DA.toInt()),
        "kali" to Known("Kali Linux", 0xFF367BF0.toInt()),
        "nixos" to Known("NixOS", 0xFF5277C3.toInt()),
        "openeuler" to Known("openEuler", 0xFF002FA7.toInt()),
        "opensuse" to Known("openSUSE", 0xFF73BA25.toInt()),
        "openwrt" to Known("OpenWrt", 0xFF00B5E2.toInt()),
        "oracle" to Known("Oracle Linux", 0xFFC74634.toInt()),
        "rockylinux" to Known("Rocky Linux", 0xFF10B981.toInt()),
        "ubuntu" to Known("Ubuntu", 0xFFE95420.toInt()))

    /** The name of a distribution, as people know it. */
    fun name(id: String): String =
        KNOWN[id]?.name ?: id.replaceFirstChar { it.titlecase(Locale.ROOT) }

    fun color(id: String?): Int = id?.let { KNOWN[it]?.color } ?: OTHER_COLOR

    /** The distribution of a container: as it was created, or as its name says, or null. */
    fun of(context: Context, container: String): String? =
        prefs(context).getString(container, null)
            ?: KNOWN.keys.firstOrNull { container == it || container.startsWith("$it-") }

    fun remember(context: Context, container: String, id: String) {
        prefs(context).edit().putString(container, id).apply()
    }

    fun forget(context: Context, container: String) {
        prefs(context).edit().remove(container).apply()
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
