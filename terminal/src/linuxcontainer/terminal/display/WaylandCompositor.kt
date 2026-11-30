// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal.display

import android.app.ActivityOptions
import android.app.WindowConfiguration
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import linuxcontainer.terminal.ContainerService
import linuxcontainer.terminal.TerminalSettings

/**
 * The Wayland compositor of the containers (liblinuxdisplay_jni): a display
 * for each running container, and an Android window (WaylandWindowActivity)
 * for each of their toplevels. Runs in the :display process. The native code
 * finds its methods by name: static methods of this class (@JvmStatic).
 */
object WaylandCompositor {
    private const val TAG = "LinuxDisplay"
    /* The caption of desktop windows (the system's) */
    private const val CAPTION_DP = 48

    init {
        System.loadLibrary("linuxdisplay_jni")
    }

    /** A toplevel of a container program, and its window if it has one. */
    class Toplevel(val id: Long, val container: String) {
        var width = 0  // logical, as first mapped
        var height = 0
        var title = ""
        var appId = ""
        var icon: Bitmap? = null
        /* The program gave its icon (xdg-toplevel-icon): its desktop entry is not looked at */
        var iconFromProgram = false
        /* The name of that icon, when it gave a name: looked for once the container is known */
        var iconName = ""

        var activity: WaylandWindowActivity? = null
        var closing = false  // the user closed its window: the program may stay
        /* Of the display for desktops: a nested compositor, its whole desktop
         * (sizes in pixels, 1:1 with the screen) */
        var desktop = false
    }

    /** The screen of the device, for the programs (wl_output). */
    class Screen {
        var width = 0
        var height = 0
        var mmWidth = 0
        var mmHeight = 0
        var refreshMilliHz = 0
        var density = 1f
        var make = ""
        var model = ""
    }

    private val main = Handler(Looper.getMainLooper())
    /* Main thread */
    private val toplevels = mutableMapOf<Long, Toplevel>()
    private var context: Context? = null
    private val icons = AppIcons()
    /* The icons load one at a time, on the main thread when they are there */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val iconScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val iconLoader = Dispatchers.IO.limitedParallelism(1)

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    /* DESKTOP: the display for desktops of the container, in pixels (density 1) */
    fun addDisplay(container: String, fd: Int, keymap: ByteArray, s: Screen, desktop: Boolean): Boolean =
        nativeAddDisplay(container, fd, keymap, if (desktop) 1f else s.density, s.width, s.height,
                s.mmWidth, s.mmHeight, s.refreshMilliHz, s.make, s.model, desktop)

    fun removeDisplay(container: String, desktop: Boolean) = nativeRemoveDisplay(container, desktop)

    fun toplevel(id: Long): Toplevel? = toplevels[id]

    /* The icon of the program (its desktop entry in the container), for its window */
    private fun loadIcon(t: Toplevel) {
        val ctx = context ?: return
        if (t.iconFromProgram || t.container.isEmpty() || t.appId.isEmpty()) return
        val appId = t.appId
        val user = TerminalSettings(ctx).user(t.container)
        iconScope.launch {
            val icon = withContext(iconLoader) {
                ContainerService.get()?.let { icons.icon(it, t.container, user, appId) }
            } ?: return@launch
            if (appId != t.appId || t.iconFromProgram) return@launch
            t.icon = icon
            t.activity?.updateTitle()
        }
    }

    /* The window of a toplevel: the size of its first buffer, centered; a desktop takes the screen */
    fun openWindow(t: Toplevel) {
        val ctx = context ?: return
        val m = ctx.resources.displayMetrics
        val screen = ctx.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        if (t.desktop) {
            startWindow(ctx, t, Rect(screen))
            return
        }
        /* The program's size, with the margins and the caption of the window */
        val frame = 2 * (WaylandWindowActivity.MARGIN_DP * m.density).roundToInt()
        val caption = (CAPTION_DP * m.density).roundToInt()
        val w = min((t.width * m.density).roundToInt() + frame, screen.width())
        val h = min((t.height * m.density).roundToInt() + frame + caption, screen.height())
        val left = screen.left + (screen.width() - w) / 2
        val top = screen.top + max(0, (screen.height() - h) / 2)
        startWindow(ctx, t, Rect(left, top, left + w, top + h))
    }

    private fun startWindow(ctx: Context, t: Toplevel, bounds: Rect) {
        val options = ActivityOptions.makeBasic().apply {
            /* A desktop window (freeform), even when the desk is not open yet */
            launchWindowingMode = WindowConfiguration.WINDOWING_MODE_FREEFORM
            setLaunchBounds(bounds)
        }
        val intent = Intent(ctx, WaylandWindowActivity::class.java)
            .putExtra(WaylandWindowActivity.EXTRA_ID, t.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                    Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        try {
            ctx.startActivity(intent, options.toBundle())
        } catch (e: RuntimeException) {
            Log.e(TAG, "cannot open the window of ${t.id}", e)
        }
    }

    /* The user closed the window: ask the program; if it stays (a question), open it again */
    fun windowClosed(t: Toplevel) {
        t.activity = null
        t.closing = true
        nativeClose(t.id)
        main.postDelayed({
            if (toplevels[t.id] === t && t.activity == null) {
                t.closing = false
                openWindow(t)
            }
        }, 1500)
    }

    /* From the display threads */

    @JvmStatic
    fun onToplevelMapped(container: String, id: Long, width: Int, height: Int, desktop: Boolean) {
        main.post {
            val t = Toplevel(id, container).apply {
                this.width = max(width, 64)
                this.height = max(height, 64)
                this.desktop = desktop
            }
            toplevels.put(id, t)?.let { old ->
                t.title = old.title
                t.appId = old.appId
                t.icon = old.icon
                t.iconFromProgram = old.iconFromProgram
                t.iconName = old.iconName
            }
            Log.i(TAG, "$container: window $id ${width}x$height")
            /* The title and the icon may come before: the container is known only now */
            if (t.icon == null) {
                if (t.iconName.isNotEmpty()) loadNamedIcon(t, t.iconName) else loadIcon(t)
            }
            openWindow(t)
        }
    }

    @JvmStatic
    fun onToplevelTitle(id: Long, title: String, appId: String) {
        main.post {
            val t = toplevels.getOrPut(id) { Toplevel(id, "") }
            t.title = title
            val newApp = appId != t.appId
            t.appId = appId
            t.activity?.updateTitle()
            if (newApp) loadIcon(t)
        }
    }

    /*
     * The icon a program gives its window: pixels (SIZE x SIZE, ARGB), the
     * name of an icon of its theme, or none (its desktop entry again)
     */
    @JvmStatic
    fun onToplevelIcon(id: Long, name: String, size: Int, argb: IntArray) {
        val bitmap = if (size > 0 && argb.size == size * size)
            Bitmap.createBitmap(argb, size, size, Bitmap.Config.ARGB_8888) else null
        main.post {
            val t = toplevels.getOrPut(id) { Toplevel(id, "") }
            when {
                bitmap != null -> {
                    t.iconFromProgram = true
                    t.iconName = ""
                    t.icon = bitmap
                    t.activity?.updateTitle()
                }
                name.isNotEmpty() -> {
                    t.iconFromProgram = true
                    t.iconName = name
                    loadNamedIcon(t, name)
                }
                else -> {
                    t.iconFromProgram = false
                    t.iconName = ""
                    loadIcon(t)
                }
            }
        }
    }

    /* An icon of the theme of the container, by the name the program gives */
    private fun loadNamedIcon(t: Toplevel, name: String) {
        val ctx = context ?: return
        if (t.container.isEmpty()) return
        val user = TerminalSettings(ctx).user(t.container)
        iconScope.launch {
            val icon = withContext(iconLoader) {
                ContainerService.get()?.let { icons.named(it, t.container, user, name) }
            } ?: return@launch
            if (t.iconName != name) return@launch
            t.icon = icon
            t.activity?.updateTitle()
        }
    }

    /* A program locks the pointer: its window captures it (deltas only) */
    @JvmStatic
    fun onPointerCapture(id: Long, capture: Boolean) {
        main.post { toplevels[id]?.activity?.setPointerCaptured(capture) }
    }

    @JvmStatic
    fun onToplevelUnmapped(id: Long) {
        main.post { toplevels.remove(id)?.activity?.closedByProgram() }
    }

    @JvmStatic external fun nativeAddDisplay(container: String, fd: Int, keymap: ByteArray,
            density: Float, width: Int, height: Int, mmWidth: Int, mmHeight: Int,
            refreshMilliHz: Int, make: String, model: String, desktop: Boolean): Boolean

    @JvmStatic external fun nativeRemoveDisplay(container: String, desktop: Boolean)

    @JvmStatic external fun nativeSetWindow(id: Long, surface: Surface?, width: Int, height: Int,
            density: Float)

    @JvmStatic external fun nativeFocus(id: Long, focused: Boolean)

    @JvmStatic external fun nativeSetBackground(id: Long, argb: Int)

    @JvmStatic external fun nativeClose(id: Long)

    @JvmStatic external fun nativePointer(id: Long, action: Int, x: Float, y: Float, buttons: Int,
            vscroll: Float, hscroll: Float, time: Long)

    @JvmStatic external fun nativeTouch(id: Long, action: Int, pointer: Int, x: Float, y: Float,
            time: Long)

    @JvmStatic external fun nativeKey(id: Long, code: Int, down: Boolean, time: Long)

    @JvmStatic external fun nativeRelative(id: Long, dx: Float, dy: Float, buttons: Int, time: Long)

    @JvmStatic external fun nativeCaptureLost(id: Long)
}
