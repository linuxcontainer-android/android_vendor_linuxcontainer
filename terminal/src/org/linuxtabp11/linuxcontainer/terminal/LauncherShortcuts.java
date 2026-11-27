// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Icon;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The quick actions of the launcher (long press on the icon): a new session
 * on each container, the most recently used first, with the avatar of its
 * distribution. The static one, the containers, is in res/xml/shortcuts.xml.
 */
final class LauncherShortcuts {
    private static final String TAG = "LinuxTerminal";
    private static final String PREFS = "shortcuts";
    private static final String KNOWN = "known";
    private static final String RECENT = "recent";

    private LauncherShortcuts() {
    }

    /** The containers there are now (the containers tab lists them). */
    static void containersChanged(Context context, List<String> names) {
        prefs(context).edit().putString(KNOWN, String.join("\n", names)).apply();
        publish(context);
    }

    /** A session was opened on a container: it goes first. */
    static void used(Context context, String name) {
        List<String> recent = list(context, RECENT);
        recent.remove(name);
        recent.add(0, name);
        prefs(context).edit().putString(RECENT, String.join("\n", recent)).apply();
        ShortcutManager sm = context.getSystemService(ShortcutManager.class);
        if (sm != null) sm.reportShortcutUsed(id(name));
        publish(context);
    }

    private static void publish(Context context) {
        ShortcutManager sm = context.getSystemService(ShortcutManager.class);
        if (sm == null) return;
        List<String> known = list(context, KNOWN);
        List<String> order = new ArrayList<>();
        for (String r : list(context, RECENT)) if (known.contains(r)) order.add(r);
        for (String k : known) if (!order.contains(k)) order.add(k);
        /* One place goes to the static shortcut (the containers) */
        int max = Math.max(0, sm.getMaxShortcutCountPerActivity() - 1);
        List<ShortcutInfo> shortcuts = new ArrayList<>();
        for (int i = 0; i < order.size() && i < max; i++) {
            String name = order.get(i);
            Intent intent = new Intent(Intent.ACTION_MAIN)
                    .setClass(context, TerminalActivity.class)
                    .putExtra(TerminalActivity.EXTRA_CONTAINER, name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            shortcuts.add(new ShortcutInfo.Builder(context, id(name))
                    .setShortLabel(name)
                    .setLongLabel(context.getString(R.string.shortcut_new_session, name))
                    .setIcon(Icon.createWithAdaptiveBitmap(avatar(context, name)))
                    .setIntent(intent)
                    .setRank(i)
                    .build());
        }
        try {
            sm.setDynamicShortcuts(shortcuts);
        } catch (Exception e) {
            Log.w(TAG, "shortcuts", e);
        }
    }

    /* An adaptive icon: the initial of the distribution in its color */
    private static Bitmap avatar(Context context, String name) {
        int size = 108 * 3;
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        String distribution = Distributions.of(context, name);
        canvas.drawColor(Distributions.color(distribution));
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        paint.setTextSize(size * 0.3f);
        paint.setFakeBoldText(true);
        paint.setTextAlign(Paint.Align.CENTER);
        String letter = (distribution != null ? Distributions.name(distribution) : name)
                .substring(0, 1).toUpperCase(Locale.ROOT);
        float y = size / 2f - (paint.descent() + paint.ascent()) / 2f;
        canvas.drawText(letter, size / 2f, y, paint);
        return bitmap;
    }

    private static String id(String name) {
        return "open:" + name;
    }

    private static List<String> list(Context context, String key) {
        String s = prefs(context).getString(key, "");
        return s.isEmpty() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(s.split("\n")));
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
