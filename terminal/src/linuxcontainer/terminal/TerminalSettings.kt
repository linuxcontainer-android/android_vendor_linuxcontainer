// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import androidx.preference.PreferenceManager
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalEmulator
import java.util.Properties

/** The settings of the Terminal (SettingsActivity edits them), with their defaults. */
class TerminalSettings(context: Context) {
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    fun prefs(): SharedPreferences = prefs

    fun fontSizeSp(): Int = prefs.getInt(FONT_SIZE, 14)

    fun typeface(): Typeface =
        if (prefs.getString(FONT, "monospace") == "cutive") {
            try {
                Typeface.createFromFile("/system/fonts/CutiveMono.ttf")
            } catch (e: RuntimeException) {
                Typeface.MONOSPACE
            }
        } else {
            Typeface.MONOSPACE
        }

    /* The palette of the theme, for every terminal (the scheme is shared), and its background */
    fun applyTheme(): Int {
        val palette = THEMES[prefs.getString(THEME, "default")]
        val props = Properties()
        if (palette != null) {
            val c = palette.split(" ")
            props.setProperty("background", c[0])
            props.setProperty("foreground", c[1])
            for (i in 0 until 16) props.setProperty("color$i", c[2 + i])
        }
        TerminalColors.COLOR_SCHEME.updateWith(props)
        return palette?.let { Color.parseColor(it.substringBefore(' ')) } ?: Color.BLACK
    }

    fun cursorStyle(): Int = when (prefs.getString(CURSOR_STYLE, "block")) {
        "underline" -> TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE
        "bar" -> TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR
        else -> TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK
    }

    fun cursorBlink(): Boolean = prefs.getBoolean(CURSOR_BLINK, false)

    /** The keys of the extra keys bar, as names (ESC, CTRL, LEFT...) or characters. */
    fun extraKeys(): List<String> =
        prefs.getString(EXTRA_KEYS, DEFAULT_EXTRA_KEYS).orEmpty().trim()
            .ifEmpty { DEFAULT_EXTRA_KEYS }.split(Regex("\\s+"))

    /** "keyboard" (with the soft keyboard), "always", "never". */
    fun extraKeysShown(): String = prefs.getString(EXTRA_KEYS_SHOWN, "keyboard") ?: "keyboard"

    fun backIsEscape(): Boolean = prefs.getString(BACK_KEY, "escape") == "escape"

    /**
     * The key the Linux programs get as Meta (Super), as a key code of
     * Android: as set, or the device's (ro.linuxcontainer.meta_key, the name
     * of a key code: LANGUAGE_SWITCH); KEYCODE_UNKNOWN for none.
     */
    fun metaKey(): Int {
        val set = prefs.getInt(META_KEY, META_KEY_DEVICE)
        return if (set == META_KEY_DEVICE) deviceMetaKey() else set
    }

    fun metaKeyIsDevice(): Boolean = prefs.getInt(META_KEY, META_KEY_DEVICE) == META_KEY_DEVICE

    fun setMetaKey(keyCode: Int) {
        prefs.edit().putInt(META_KEY, keyCode).apply()
    }

    /** The command of the desktop of a container (empty: the one found in it). */
    fun desktopCommand(container: String): String =
        prefs.getString(DESKTOP_PREFIX + container, "").orEmpty().trim()

    fun setDesktopCommand(container: String, command: String) {
        prefs.edit().putString(DESKTOP_PREFIX + container, command.trim()).apply()
    }

    fun user(): String {
        val u = prefs.getString(USER, "user").orEmpty().trim()
        return if (u.matches(USER_NAME)) u else "user"
    }

    /** The user of the sessions of a container: its own, or that of the Terminal. */
    fun user(container: String): String =
        prefs.getString(CONTAINER_USER_PREFIX + container, null)?.trim()
            ?.takeIf { it.matches(USER_NAME) } ?: user()

    /** Whether the container has a user of its own (or that of the Terminal). */
    fun hasUser(container: String): Boolean = prefs.contains(CONTAINER_USER_PREFIX + container)

    /** The user of a container; null: that of the Terminal. */
    fun setUser(container: String, user: String?) {
        prefs.edit().apply {
            if (user == null) remove(CONTAINER_USER_PREFIX + container)
            else putString(CONTAINER_USER_PREFIX + container, user)
        }.apply()
    }

    /** Whether the sessions of a container log in, with the password of their user. */
    fun askLogin(container: String): Boolean = prefs.getBoolean(LOGIN_PREFIX + container, false)

    fun setAskLogin(container: String, ask: Boolean) {
        prefs.edit().putBoolean(LOGIN_PREFIX + container, ask).apply()
    }

    fun scrollback(): Int = prefs.getString(SCROLLBACK, "2000")?.toIntOrNull() ?: 2000

    fun closeEndsSessions(): Boolean = prefs.getBoolean(CLOSE_ENDS_SESSIONS, false)

    /** "none", "vibrate", "beep". */
    fun bell(): String = prefs.getString(BELL, "vibrate") ?: "vibrate"

    fun keepScreenOn(): Boolean = prefs.getBoolean(KEEP_SCREEN_ON, false)

    companion object {
        const val DESKTOP_PREFIX = "desktop_command."
        const val CONTAINER_USER_PREFIX = "user."
        const val LOGIN_PREFIX = "login."
        val USER_NAME = Regex("[a-z_][a-z0-9_.-]{0,31}")
        const val META_KEY = "meta_key"
        /* Not set: the device's */
        const val META_KEY_DEVICE = -1

        /** The Meta key of the device: ro.linuxcontainer.meta_key, or none. */
        fun deviceMetaKey(): Int {
            val name = SystemProps.get("ro.linuxcontainer.meta_key").trim()
            if (name.isEmpty()) return android.view.KeyEvent.KEYCODE_UNKNOWN
            return android.view.KeyEvent.keyCodeFromString(
                    if (name.startsWith("KEYCODE_")) name else "KEYCODE_$name")
        }
        const val FONT_SIZE = "font_size"
        const val FONT = "font"
        const val THEME = "theme"
        const val CURSOR_STYLE = "cursor_style"
        const val CURSOR_BLINK = "cursor_blink"
        const val EXTRA_KEYS = "extra_keys"
        const val EXTRA_KEYS_SHOWN = "extra_keys_shown"
        const val BACK_KEY = "back_key"
        const val USER = "user"
        const val SCROLLBACK = "scrollback"
        const val CLOSE_ENDS_SESSIONS = "close_ends_sessions"
        const val BELL = "bell"
        const val KEEP_SCREEN_ON = "keep_screen_on"
        /* The containers on or off: a setting of the container service (SettingsActivity) */
        const val CONTAINERS_ENABLED = "containers_enabled"

        const val DEFAULT_EXTRA_KEYS =
            "ESC TAB CTRL ALT LEFT DOWN UP RIGHT HOME END PGUP PGDN - / | ~ * & $"

        /*
         * Color themes: background, foreground, then the 16 ANSI colors (the
         * palettes as their authors publish them); the default has none
         */
        private val THEMES = mapOf(
            "light" to "#ffffff #000000 #000000 #cc0000 #4e9a06 #c4a000 #3465a4 #75507b #06989a " +
                "#d3d7cf #555753 #ef2929 #8ae234 #fce94f #729fcf #ad7fa8 #34e2e2 #eeeeec",
            "solarized_dark" to "#002b36 #839496 #073642 #dc322f #859900 #b58900 #268bd2 #d33682 " +
                "#2aa198 #eee8d5 #002b36 #cb4b16 #586e75 #657b83 #839496 #6c71c4 #93a1a1 #fdf6e3",
            "solarized_light" to "#fdf6e3 #657b83 #073642 #dc322f #859900 #b58900 #268bd2 #d33682 " +
                "#2aa198 #eee8d5 #002b36 #cb4b16 #586e75 #657b83 #839496 #6c71c4 #93a1a1 #fdf6e3",
            "dracula" to "#282a36 #f8f8f2 #21222c #ff5555 #50fa7b #f1fa8c #bd93f9 #ff79c6 #8be9fd " +
                "#f8f8f2 #6272a4 #ff6e6e #69ff94 #ffffa5 #d6acff #ff92df #a4ffff #ffffff",
            "gruvbox_dark" to "#282828 #ebdbb2 #282828 #cc241d #98971a #d79921 #458588 #b16286 " +
                "#689d6a #a89984 #928374 #fb4934 #b8bb26 #fabd2f #83a598 #d3869b #8ec07c #ebdbb2")
    }
}
