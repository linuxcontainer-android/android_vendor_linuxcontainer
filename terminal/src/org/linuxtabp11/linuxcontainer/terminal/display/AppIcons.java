// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal.display;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import org.linuxtabp11.linuxcontainer.ILinuxContainerService;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * The icons of the container programs, as their desktop entries give them
 * (freedesktop: applications/APP_ID.desktop, Icon= in the hicolor theme or
 * pixmaps), read with the rights of the user. PNG only: Android draws no SVG.
 */
final class AppIcons {
    private static final String TAG = "LinuxDisplay";
    private static final String[] SIZES = {"256x256", "192x192", "128x128", "96x96", "72x72",
            "64x64", "48x48"};
    private static final int MAX_BYTES = 4 << 20;

    private final Map<String, Bitmap> mCache = new HashMap<>();

    /** The icon of APP_ID in CONTAINER, or null. Blocking: not on the main thread. */
    synchronized Bitmap icon(ILinuxContainerService service, String container, String user,
            String appId) {
        if (appId == null || appId.isEmpty() || appId.contains("/")) return null;
        String key = container + "/" + appId;
        if (mCache.containsKey(key)) return mCache.get(key);
        Bitmap icon = null;
        try {
            String name = desktopIcon(service, container, user, appId);
            if (name == null) name = appId;  // often the same
            icon = find(service, container, user, name);
        } catch (RuntimeException e) {
            Log.w(TAG, "icon of " + appId, e);
        }
        mCache.put(key, icon);
        return icon;
    }

    /*
     * The Icon= of the desktop entry of APP_ID: APP_ID.desktop, else one named
     * *.APP_ID.desktop (org.xfce.mousepad for mousepad), else one whose
     * StartupWMClass is APP_ID; case does not matter for the last two
     */
    private String desktopIcon(ILinuxContainerService service, String container, String user,
            String appId) {
        String home = "root".equals(user) ? "/root" : "/home/" + user;
        String[] dirs = {home + "/.local/share/applications", "/usr/local/share/applications",
                "/usr/share/applications", "/var/lib/flatpak/exports/share/applications"};
        for (String dir : dirs) {
            String[] entry = parse(read(service, container, user, dir + "/" + appId + ".desktop"));
            if (entry != null && entry[0] != null) return entry[0];
        }
        String lower = appId.toLowerCase(java.util.Locale.ROOT);
        String byClass = null;
        for (String dir : dirs) {
            org.linuxtabp11.linuxcontainer.FileEntry[] files;
            try {
                files = service.listFiles(container, user, dir);
            } catch (Exception e) {
                continue;
            }
            for (org.linuxtabp11.linuxcontainer.FileEntry f : files) {
                String name = f.name.toLowerCase(java.util.Locale.ROOT);
                if (f.directory || !name.endsWith(".desktop")) continue;
                boolean byName = name.endsWith("." + lower + ".desktop");
                if (!byName && byClass != null) continue;
                String[] entry = parse(read(service, container, user, dir + "/" + f.name));
                if (entry == null || entry[0] == null) continue;
                if (byName) return entry[0];
                if (entry[1] != null && entry[1].equalsIgnoreCase(appId)) byClass = entry[0];
            }
        }
        return byClass;
    }

    /* Icon= and StartupWMClass= of a desktop entry */
    private static String[] parse(byte[] data) {
        if (data == null) return null;
        String[] out = new String[2];
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new java.io.ByteArrayInputStream(data), StandardCharsets.UTF_8))) {
            boolean entry = false;
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("[")) entry = line.equals("[Desktop Entry]");
                else if (entry && line.startsWith("Icon=")) out[0] = line.substring(5).trim();
                else if (entry && line.startsWith("StartupWMClass="))
                    out[1] = line.substring(15).trim();
            }
        } catch (java.io.IOException e) {
            return null;
        }
        return out;
    }

    private Bitmap find(ILinuxContainerService service, String container, String user,
            String name) {
        if (name.startsWith("/")) return decode(read(service, container, user, name));
        for (String size : SIZES) {
            Bitmap b = decode(read(service, container, user,
                    "/usr/share/icons/hicolor/" + size + "/apps/" + name + ".png"));
            if (b != null) return b;
        }
        return decode(read(service, container, user, "/usr/share/pixmaps/" + name + ".png"));
    }

    private static Bitmap decode(byte[] data) {
        return data == null ? null : BitmapFactory.decodeByteArray(data, 0, data.length);
    }

    private static byte[] read(ILinuxContainerService service, String container, String user,
            String path) {
        try (ParcelFileDescriptor fd = service.openFile(container, user, path, "r");
                InputStream in = new FileInputStream(fd.getFileDescriptor())) {
            byte[] data = in.readNBytes(MAX_BYTES);
            return data.length < MAX_BYTES ? data : null;
        } catch (Exception e) {
            return null;  // not there
        }
    }
}
