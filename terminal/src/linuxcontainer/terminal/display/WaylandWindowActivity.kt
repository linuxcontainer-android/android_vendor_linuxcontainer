// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal.display

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher
import kotlin.math.roundToInt
import linuxcontainer.terminal.R
import linuxcontainer.terminal.TerminalSettings

/**
 * The Android window of a Wayland toplevel: its surfaces are layers of the
 * SurfaceView, and the input of the view goes to the program.
 */
class WaylandWindowActivity : Activity() {
    private var toplevelId = 0L
    private var toplevel: WaylandCompositor.Toplevel? = null
    private var closedByProgram = false
    private var density = 1f
    private lateinit var view: WaylandView
    private var frameColor = 0
    private lateinit var root: FrameLayout
    /* The key the programs get as Meta (an Android key code), or KEYCODE_UNKNOWN */
    private var metaKey = KeyEvent.KEYCODE_UNKNOWN

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        toplevelId = intent.getLongExtra(EXTRA_ID, 0)
        val t = WaylandCompositor.toplevel(toplevelId)
        if (t == null || t.activity != null) {
            closedByProgram = true
            finishAndRemoveTask()
            return
        }
        toplevel = t
        t.activity = this
        /* The settings, as the app (another process) last wrote them */
        @Suppress("DEPRECATION")
        val prefs = getSharedPreferences(packageName + "_preferences", Context.MODE_MULTI_PROCESS)
        metaKey = prefs.getInt(TerminalSettings.META_KEY, TerminalSettings.META_KEY_DEVICE).let {
            if (it == TerminalSettings.META_KEY_DEVICE) TerminalSettings.deviceMetaKey() else it
        }
        /* A desktop is in pixels: it scales itself (its own settings) */
        density = if (t.desktop) 1f else resources.displayMetrics.density
        frameColor = getColor(android.R.color.system_surface_container_high_dark)
        view = WaylandView(this)
        root = FrameLayout(this).apply {
            setBackgroundColor(frameColor)
            addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT))
        }
        val margin = if (t.desktop) 0 else (MARGIN_DP * resources.displayMetrics.density).roundToInt()
        /* Within the bars of the system (full screen), with the margin */
        root.setOnApplyWindowInsetsListener { v, insets ->
            val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(i.left + margin, i.top + margin, i.right + margin, i.bottom + margin)
            WindowInsets.CONSUMED
        }
        setContentView(root)
        /* A desktop has the shortcuts of the keyboard (Meta, Alt+Tab...): all
         * but those the system keeps (Home, Overview); a long Esc lets them go */
        if (t.desktop) {
            window.attributes = window.attributes.apply { setKeyboardCaptureEnabled(true) }
        }
        view.requestFocus()
        updateTitle()
        /* Back is Esc for the program (the gesture, or the key) */
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            val now = SystemClock.uptimeMillis()
            WaylandCompositor.nativeKey(toplevelId, KEY_ESC, true, now)
            WaylandCompositor.nativeKey(toplevelId, KEY_ESC, false, now)
        }
    }

    fun updateTitle() {
        val t = toplevel ?: return
        val title = if (t.desktop) getString(R.string.desktop_title, t.container)
                    else t.title.ifEmpty { t.appId }.ifEmpty { t.container }
        setTitle(title)
        /* The caption takes the color of the frame */
        val description = ActivityManager.TaskDescription.Builder().setLabel(title)
            .setPrimaryColor(frameColor).setBackgroundColor(frameColor)
            .setStatusBarColor(frameColor)
        t.icon?.let { description.setIcon(Icon.createWithBitmap(it)) }
        setTaskDescription(description.build())
    }

    fun setPointerCaptured(capture: Boolean) {
        if (capture) view.requestPointerCapture() else view.releasePointerCapture()
    }

    fun closedByProgram() {
        closedByProgram = true
        finishAndRemoveTask()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        /* The colors of the caption of the system, focused or not */
        val frame = getColor(if (hasFocus) android.R.color.system_surface_container_high_dark
                             else android.R.color.system_surface_dim_dark)
        root.setBackgroundColor(frame)
        WaylandCompositor.nativeSetBackground(toplevelId, frame)
        WaylandCompositor.nativeFocus(toplevelId, hasFocus)
    }

    override fun onDestroy() {
        val t = toplevel
        if (t != null && t.activity === this) {
            t.activity = null
            if (isFinishing && !closedByProgram) WaylandCompositor.windowClosed(t)
        }
        super.onDestroy()
    }

    private inner class WaylandView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
        private var swipeX = 0f
        private var swipeY = 0f
        /* Captured touchpad: where the finger was, and pixels per unit */
        private var padX = Float.NaN
        private var padY = Float.NaN
        private var padScale = 1f

        init {
            holder.addCallback(this)
            isFocusable = true
            isFocusableInTouchMode = true
            defaultFocusHighlightEnabled = false
        }

        override fun surfaceCreated(holder: SurfaceHolder) {}

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            WaylandCompositor.nativeSetWindow(toplevelId, holder.surface, width, height, density)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            WaylandCompositor.nativeSetWindow(toplevelId, null, 0, 0, density)
        }

        private fun isMouse(e: MotionEvent) =
            e.isFromSource(InputDevice.SOURCE_MOUSE) || e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE

        private fun pointer(e: MotionEvent, action: Int) {
            val scroll = e.actionMasked == MotionEvent.ACTION_SCROLL
            val v = if (scroll) e.getAxisValue(MotionEvent.AXIS_VSCROLL) else 0f
            val h = if (scroll) e.getAxisValue(MotionEvent.AXIS_HSCROLL) else 0f
            WaylandCompositor.nativePointer(toplevelId, action, e.x, e.y, e.buttonState, v, h, e.eventTime)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            /* Two fingers on the touchpad: scrolling, not the pointer */
            if (e.classification == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        swipeX = e.x
                        swipeY = e.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        /* The distance of the gesture, or of its finger */
                        var dy = e.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE)
                        var dx = e.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE)
                        if (dx == 0f && dy == 0f) {
                            dy = swipeY - e.y
                            dx = swipeX - e.x
                        }
                        swipeX = e.x
                        swipeY = e.y
                        WaylandCompositor.nativePointer(toplevelId, POINTER_SCROLL, e.x, e.y, 0, dy, dx,
                                e.eventTime)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        WaylandCompositor.nativePointer(toplevelId, POINTER_SCROLL_END, e.x, e.y, 0, 0f, 0f,
                                e.eventTime)
                }
                return true
            }
            if (isMouse(e)) {
                pointer(e, POINTER_MOVE)
                return true
            }
            when (val action = e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    requestFocus()
                    val i = e.actionIndex
                    val down = action == MotionEvent.ACTION_DOWN ||
                        action == MotionEvent.ACTION_POINTER_DOWN
                    WaylandCompositor.nativeTouch(toplevelId, if (down) TOUCH_DOWN else TOUCH_UP,
                            e.getPointerId(i), e.getX(i), e.getY(i), e.eventTime)
                }
                MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                    WaylandCompositor.nativeTouch(toplevelId, TOUCH_MOVE, e.getPointerId(i), e.getX(i),
                            e.getY(i), e.eventTime)
                }
                MotionEvent.ACTION_CANCEL ->
                    WaylandCompositor.nativeTouch(toplevelId, TOUCH_CANCEL, 0, 0f, 0f, e.eventTime)
            }
            return true
        }

        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            if (!isMouse(e) && !e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
                return super.onGenericMotionEvent(e)
            }
            return when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE,
                MotionEvent.ACTION_SCROLL, MotionEvent.ACTION_BUTTON_PRESS,
                MotionEvent.ACTION_BUTTON_RELEASE -> {
                    pointer(e, POINTER_MOVE)
                    true
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    /* The touchpad ends its hover as the finger lifts, the pointer still
                     * in the view: only a pointer out of it leaves (SDL locks the
                     * pointer only for the window it is in) */
                    val inside = e.x >= 0 && e.y >= 0 && e.x < width && e.y < height
                    if (!inside) pointer(e, POINTER_LEAVE)
                    true
                }
                else -> super.onGenericMotionEvent(e)
            }
        }

        override fun onPointerCaptureChange(hasCapture: Boolean) {
            if (!hasCapture) WaylandCompositor.nativeCaptureLost(toplevelId)
            padX = Float.NaN
        }

        /* The pointer captured: its motion as deltas */
        override fun onCapturedPointerEvent(e: MotionEvent): Boolean {
            var dx = 0f
            var dy = 0f
            if (e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
                /* The touchpad gives where the finger is: deltas from there, in
                 * pixels at about 8 per millimeter */
                val range = e.device?.getMotionRange(MotionEvent.AXIS_X)
                if (range != null && range.resolution > 0) padScale = 8f / range.resolution
                val a = e.actionMasked
                if (a == MotionEvent.ACTION_DOWN || padX.isNaN() || e.pointerCount > 1) {
                    padX = e.x
                    padY = e.y
                } else if (a == MotionEvent.ACTION_MOVE) {
                    dx = (e.x - padX) * padScale
                    dy = (e.y - padY) * padScale
                    padX = e.x
                    padY = e.y
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) padX = Float.NaN
            } else {
                for (h in 0 until e.historySize) {
                    dx += e.getHistoricalX(h)
                    dy += e.getHistoricalY(h)
                }
                dx += e.x
                dy += e.y
            }
            WaylandCompositor.nativeRelative(toplevelId, dx, dy, e.buttonState, e.eventTime)
            return true
        }

        override fun dispatchKeyEvent(e: KeyEvent): Boolean {
            val code = e.keyCode
            /* Ctrl+Alt lets the pointer go, as in virtual machines */
            if (hasPointerCapture() && e.action == KeyEvent.ACTION_DOWN && e.isCtrlPressed &&
                    e.isAltPressed) {
                releasePointerCapture()
                return true
            }
            /* The key chosen as Meta */
            if (metaKey != KeyEvent.KEYCODE_UNKNOWN && code == metaKey) {
                if (e.repeatCount == 0 && (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP)) {
                    WaylandCompositor.nativeKey(toplevelId, KEY_LEFTMETA, e.action == KeyEvent.ACTION_DOWN,
                            e.eventTime)
                }
                return true
            }
            /* The keys of the system stay the system's */
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
                    code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_POWER ||
                    (code == KeyEvent.KEYCODE_BACK && e.scanCode == 0)) {
                return super.dispatchKeyEvent(e)
            }
            val scan = e.scanCode
            if (scan <= 0) return super.dispatchKeyEvent(e)
            if (e.repeatCount > 0) return true  // the program repeats by itself
            if (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP) {
                WaylandCompositor.nativeKey(toplevelId, scan, e.action == KeyEvent.ACTION_DOWN, e.eventTime)
            }
            return true
        }
    }

    companion object {
        const val EXTRA_ID = "linuxcontainer.terminal.display.ID"
        /* Around the program: the corners of the window round off nothing of it */
        const val MARGIN_DP = 4

        /* Pointer actions of nativePointer */
        private const val POINTER_MOVE = 0
        private const val POINTER_LEAVE = 4
        private const val POINTER_SCROLL = 5
        private const val POINTER_SCROLL_END = 6
        /* Touch actions of nativeTouch */
        private const val TOUCH_DOWN = 0
        private const val TOUCH_MOVE = 1
        private const val TOUCH_UP = 2
        private const val TOUCH_CANCEL = 3
        private const val KEY_ESC = 1  // evdev
        private const val KEY_LEFTMETA = 125
    }
}
