// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.color.MaterialColors
import com.termux.view.TerminalView
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The keys a soft keyboard lacks, in a row above it (as Termux and the
 * Terminal of AVF do): Esc, Tab, Ctrl, Alt, arrows, Home/End, PgUp/PgDn and a
 * few symbols. Ctrl and Alt apply to the next key, typed here or on the
 * keyboard.
 */
class ExtraKeysBar(context: Context, private val terminalView: TerminalView) :
        HorizontalScrollView(context) {
    private val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private var ctrl: TextView? = null
    private var alt: TextView? = null
    private var ctrlOn = false
    private var altOn = false
    /* The colors of the theme: the surface of the tab bar, Ctrl and Alt on in the primary color */
    private val textColor = MaterialColors.getColor(context, R.attr.colorOnSurface, Color.WHITE)
    private val activeColor = MaterialColors.getColor(context, R.attr.colorPrimary, Color.CYAN)

    init {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(MaterialColors.getColor(context, R.attr.colorSurfaceContainer,
                Color.DKGRAY))
        addView(row)
        setKeys(TerminalSettings.DEFAULT_EXTRA_KEYS.split(" "))
    }

    /*
     * The keys, by name (ESC, TAB, CTRL, ALT, arrows, HOME, END, PGUP, PGDN,
     * INS, DEL, F1-F12) or as the character they type
     */
    fun setKeys(keys: List<String>) {
        row.removeAllViews()
        ctrl = null
        alt = null
        ctrlOn = false
        altOn = false
        for (k in keys) {
            when (val key = k.uppercase(Locale.ROOT)) {
                "CTRL" -> ctrl = button("CTRL").apply {
                    setOnClickListener { ctrlOn = !ctrlOn; update() }
                }
                "ALT" -> alt = button("ALT").apply {
                    setOnClickListener { altOn = !altOn; update() }
                }
                else -> {
                    val code = keyCode(key)
                    if (code != KeyEvent.KEYCODE_UNKNOWN) {
                        button(LABELS[key] ?: key).setOnClickListener { sendKey(code) }
                    } else {
                        /* Through the view, which applies Ctrl and Alt */
                        button(k).setOnClickListener {
                            terminalView.inputCodePoint(k.codePointAt(0), readCtrl(), readAlt())
                        }
                    }
                }
            }
        }
    }

    /** Reads Ctrl for the terminal view, and releases it (it applies to one key). */
    fun readCtrl(): Boolean {
        val on = ctrlOn
        if (on) {
            ctrlOn = false
            update()
        }
        return on
    }

    /** Reads Alt for the terminal view, and releases it. */
    fun readAlt(): Boolean {
        val on = altOn
        if (on) {
            altOn = false
            update()
        }
        return on
    }

    private fun update() {
        ctrl?.setTextColor(if (ctrlOn) activeColor else textColor)
        alt?.setTextColor(if (altOn) activeColor else textColor)
    }

    private fun button(label: String): TextView {
        val ripple = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            minWidth = dp(56)
            minHeight = dp(44)
            setPadding(dp(8), 0, dp(8), 0)
            setBackgroundResource(ripple.resourceId)
            /* Not focusable: the keyboard stays with the terminal */
            isFocusable = false
            row.addView(this)
        }
    }

    private fun sendKey(keyCode: Int) {
        var meta = 0
        if (readCtrl()) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (readAlt()) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        val now = SystemClock.uptimeMillis()
        terminalView.onKeyDown(keyCode, KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
        terminalView.onKeyUp(keyCode, KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(), resources.displayMetrics).roundToInt()

    private companion object {
        val LABELS = mapOf("LEFT" to "←", "DOWN" to "↓", "UP" to "↑", "RIGHT" to "→")

        fun keyCode(key: String): Int = when (key) {
            "ESC" -> KeyEvent.KEYCODE_ESCAPE
            "TAB" -> KeyEvent.KEYCODE_TAB
            "LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
            "DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
            "UP" -> KeyEvent.KEYCODE_DPAD_UP
            "RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "HOME" -> KeyEvent.KEYCODE_MOVE_HOME
            "END" -> KeyEvent.KEYCODE_MOVE_END
            "PGUP" -> KeyEvent.KEYCODE_PAGE_UP
            "PGDN" -> KeyEvent.KEYCODE_PAGE_DOWN
            "INS" -> KeyEvent.KEYCODE_INSERT
            "DEL" -> KeyEvent.KEYCODE_FORWARD_DEL
            else -> if (key.matches(Regex("F([1-9]|1[0-2])")))
                        KeyEvent.KEYCODE_F1 + key.substring(1).toInt() - 1
                    else KeyEvent.KEYCODE_UNKNOWN
        }
    }
}
