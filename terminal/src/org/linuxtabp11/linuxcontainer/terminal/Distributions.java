// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;
import java.util.Map;

/**
 * The distributions of the images of linuxcontainers.org: the names people
 * know them by and a color each (for the avatars of the containers), and
 * which one each container was created from.
 */
final class Distributions {
    private static final String PREFS = "distributions";

    /* id -> name, color (the main color of each distribution's own identity) */
    private static final Map<String, Object[]> KNOWN = Map.ofEntries(
            Map.entry("almalinux", new Object[] {"AlmaLinux", 0xFF0F4266}),
            Map.entry("alpine", new Object[] {"Alpine Linux", 0xFF0D597F}),
            Map.entry("alt", new Object[] {"ALT Linux", 0xFFF7C600}),
            Map.entry("archlinux", new Object[] {"Arch Linux", 0xFF1793D1}),
            Map.entry("busybox", new Object[] {"BusyBox", 0xFF5D4037}),
            Map.entry("centos", new Object[] {"CentOS Stream", 0xFF262577}),
            Map.entry("debian", new Object[] {"Debian", 0xFFA80030}),
            Map.entry("devuan", new Object[] {"Devuan", 0xFF4B4B4B}),
            Map.entry("fedora", new Object[] {"Fedora", 0xFF51A2DA}),
            Map.entry("kali", new Object[] {"Kali Linux", 0xFF367BF0}),
            Map.entry("nixos", new Object[] {"NixOS", 0xFF5277C3}),
            Map.entry("openeuler", new Object[] {"openEuler", 0xFF002FA7}),
            Map.entry("opensuse", new Object[] {"openSUSE", 0xFF73BA25}),
            Map.entry("openwrt", new Object[] {"OpenWrt", 0xFF00B5E2}),
            Map.entry("oracle", new Object[] {"Oracle Linux", 0xFFC74634}),
            Map.entry("rockylinux", new Object[] {"Rocky Linux", 0xFF10B981}),
            Map.entry("ubuntu", new Object[] {"Ubuntu", 0xFFE95420}));

    private static final int OTHER_COLOR = 0xFF546E7A;

    private Distributions() {
    }

    /** The name of a distribution, as people know it. */
    static String name(String id) {
        Object[] d = KNOWN.get(id);
        if (d != null) return (String) d[0];
        return id.isEmpty() ? id : id.substring(0, 1).toUpperCase(Locale.ROOT) + id.substring(1);
    }

    static int color(String id) {
        Object[] d = id != null ? KNOWN.get(id) : null;
        return d != null ? (Integer) d[1] : OTHER_COLOR;
    }

    /** The distribution of a container: as it was created, or as its name says, or null. */
    static String of(Context context, String container) {
        String id = prefs(context).getString(container, null);
        if (id != null) return id;
        for (String known : KNOWN.keySet()) {
            if (container.equals(known) || container.startsWith(known + "-")) return known;
        }
        return null;
    }

    static void remember(Context context, String container, String id) {
        prefs(context).edit().putString(container, id).apply();
    }

    static void forget(Context context, String container) {
        prefs(context).edit().remove(container).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
