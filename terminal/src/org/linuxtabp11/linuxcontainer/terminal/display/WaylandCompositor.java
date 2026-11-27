// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal.display;

import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.WindowManager;

import java.util.HashMap;
import java.util.Map;

/**
 * The Wayland compositor of the containers (liblinuxdisplay_jni): a display
 * for each running container, and an Android window (WaylandWindowActivity)
 * for each of their toplevels. Runs in the :display process.
 */
public final class WaylandCompositor {
    private static final String TAG = "LinuxDisplay";
    /* The caption of desktop windows (the system's) */
    private static final int CAPTION_DP = 48;

    static {
        System.loadLibrary("linuxdisplay_jni");
    }

    /** A toplevel of a container program, and its window if it has one. */
    static final class Toplevel {
        final long id;
        final String container;
        int width, height;  // logical, as first mapped
        String title = "";
        String appId = "";
        android.graphics.Bitmap icon;
        WaylandWindowActivity activity;
        boolean closing;  // the user closed its window: the program may stay

        Toplevel(long id, String container) {
            this.id = id;
            this.container = container;
        }
    }

    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Map<Long, Toplevel> sToplevels = new HashMap<>();
    private static Context sContext;
    private static final AppIcons sIcons = new AppIcons();
    private static final java.util.concurrent.ExecutorService sIconLoader =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private WaylandCompositor() {
    }

    static void init(Context context) {
        sContext = context.getApplicationContext();
    }

    /** The screen of the device, for the programs (wl_output). */
    static final class Screen {
        int width, height, mmWidth, mmHeight, refreshMilliHz;
        float density;
        String make, model;
    }

    static boolean addDisplay(String container, int fd, byte[] keymap, Screen s) {
        return nativeAddDisplay(container, fd, keymap, s.density, s.width, s.height, s.mmWidth,
                s.mmHeight, s.refreshMilliHz, s.make, s.model);
    }

    static void removeDisplay(String container) {
        nativeRemoveDisplay(container);
    }

    static Toplevel toplevel(long id) {
        return sToplevels.get(id);
    }

    /* The window of a toplevel: the size of its first buffer, centered */
    /* The icon of the program (its desktop entry in the container), for its window */
    private static void loadIcon(Toplevel t) {
        if (sContext == null || t.container.isEmpty() || t.appId.isEmpty()) return;
        String container = t.container, appId = t.appId;
        String user = new org.linuxtabp11.linuxcontainer.terminal.TerminalSettings(sContext).user();
        sIconLoader.execute(() -> {
            android.os.IBinder binder = android.os.ServiceManager.checkService("linuxcontainer");
            if (binder == null) return;
            android.graphics.Bitmap icon = sIcons.icon(
                    org.linuxtabp11.linuxcontainer.ILinuxContainerService.Stub.asInterface(binder),
                    container, user, appId);
            if (icon == null) return;
            sMain.post(() -> {
                if (!appId.equals(t.appId)) return;
                t.icon = icon;
                if (t.activity != null) t.activity.updateTitle();
            });
        });
    }

    static void openWindow(Toplevel t) {
        if (sContext == null) return;
        DisplayMetrics m = sContext.getResources().getDisplayMetrics();
        Rect screen = sContext.getSystemService(WindowManager.class)
                .getMaximumWindowMetrics().getBounds();
        /* The program's size, with the margins and the caption of the window */
        int frame = 2 * Math.round(WaylandWindowActivity.MARGIN_DP * m.density);
        int caption = Math.round(CAPTION_DP * m.density);
        int w = Math.min(Math.round(t.width * m.density) + frame, screen.width());
        int h = Math.min(Math.round(t.height * m.density) + frame + caption, screen.height());
        int left = screen.left + (screen.width() - w) / 2;
        int top = screen.top + Math.max(0, (screen.height() - h) / 2);
        ActivityOptions options = ActivityOptions.makeBasic();
        /* A desktop window (freeform), even when the desk is not open yet */
        options.setLaunchWindowingMode(android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM);
        options.setLaunchBounds(new Rect(left, top, left + w, top + h));
        Intent intent = new Intent(sContext, WaylandWindowActivity.class)
                .putExtra(WaylandWindowActivity.EXTRA_ID, t.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                        | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        try {
            sContext.startActivity(intent, options.toBundle());
        } catch (RuntimeException e) {
            Log.e(TAG, "cannot open the window of " + t.id, e);
        }
    }

    /* The user closed the window: ask the program; if it stays (a question), open it again */
    static void windowClosed(Toplevel t) {
        t.activity = null;
        t.closing = true;
        nativeClose(t.id);
        sMain.postDelayed(() -> {
            if (sToplevels.get(t.id) == t && t.activity == null) {
                t.closing = false;
                openWindow(t);
            }
        }, 1500);
    }

    /* From the display threads */

    static void onToplevelMapped(String container, long id, int width, int height) {
        sMain.post(() -> {
            Toplevel t = new Toplevel(id, container);
            t.width = Math.max(width, 64);
            t.height = Math.max(height, 64);
            Toplevel old = sToplevels.put(id, t);
            if (old != null) {
                t.title = old.title;
                t.appId = old.appId;
                t.icon = old.icon;
            }
            Log.i(TAG, container + ": window " + id + " " + width + "x" + height);
            /* The title may come before: the container is known only now */
            if (t.icon == null) loadIcon(t);
            openWindow(t);
        });
    }

    static void onToplevelTitle(long id, String title, String appId) {
        sMain.post(() -> {
            Toplevel t = sToplevels.get(id);
            if (t == null) {
                t = new Toplevel(id, "");
                sToplevels.put(id, t);
            }
            t.title = title;
            boolean newApp = !appId.equals(t.appId);
            t.appId = appId;
            if (t.activity != null) t.activity.updateTitle();
            if (newApp) loadIcon(t);
        });
    }

    /* A program locks the pointer: its window captures it (deltas only) */
    static void onPointerCapture(long id, boolean capture) {
        sMain.post(() -> {
            Toplevel t = sToplevels.get(id);
            if (t != null && t.activity != null) t.activity.setPointerCaptured(capture);
        });
    }

    static void onToplevelUnmapped(long id) {
        sMain.post(() -> {
            Toplevel t = sToplevels.remove(id);
            if (t != null && t.activity != null) t.activity.closedByProgram();
        });
    }

    static native boolean nativeAddDisplay(String container, int fd, byte[] keymap, float density,
            int width, int height, int mmWidth, int mmHeight, int refreshMilliHz, String make,
            String model);

    static native void nativeRemoveDisplay(String container);

    static native void nativeSetWindow(long id, Surface surface, int width, int height,
            float density);

    static native void nativeFocus(long id, boolean focused);

    static native void nativeSetBackground(long id, int argb);

    static native void nativeClose(long id);

    static native void nativePointer(long id, int action, float x, float y, int buttons,
            float vscroll, float hscroll, long time);

    static native void nativeTouch(long id, int action, int pointer, float x, float y, long time);

    static native void nativeKey(long id, int code, boolean down, long time);

    static native void nativeRelative(long id, float dx, float dy, int buttons, long time);

    static native void nativeCaptureLost(long id);
}
