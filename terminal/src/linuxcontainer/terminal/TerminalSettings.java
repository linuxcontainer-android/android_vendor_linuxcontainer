// SPDX-License-Identifier: Apache-2.0

package linuxcontainer.terminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;

import androidx.preference.PreferenceManager;

import com.termux.terminal.TerminalColors;
import com.termux.terminal.TerminalEmulator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/** The settings of the Terminal (SettingsActivity edits them), with their defaults. */
public final class TerminalSettings {
    static final String FONT_SIZE = "font_size";
    static final String FONT = "font";
    static final String THEME = "theme";
    static final String CURSOR_STYLE = "cursor_style";
    static final String CURSOR_BLINK = "cursor_blink";
    static final String EXTRA_KEYS = "extra_keys";
    static final String EXTRA_KEYS_SHOWN = "extra_keys_shown";
    static final String BACK_KEY = "back_key";
    static final String USER = "user";
    static final String SCROLLBACK = "scrollback";
    static final String CLOSE_ENDS_SESSIONS = "close_ends_sessions";
    static final String BELL = "bell";
    static final String KEEP_SCREEN_ON = "keep_screen_on";
    /* The containers on or off: a setting of the container service (SettingsActivity) */
    static final String CONTAINERS_ENABLED = "containers_enabled";

    static final String DEFAULT_EXTRA_KEYS =
            "ESC TAB CTRL ALT LEFT DOWN UP RIGHT HOME END PGUP PGDN - / | ~ * & $";

    /*
     * Color themes: background, foreground, then the 16 ANSI colors (the
     * palettes as their authors publish them)
     */
    private static final String[][] THEMES = {
        {"default", null},
        {"light", "#ffffff #000000 #000000 #cc0000 #4e9a06 #c4a000 #3465a4 #75507b #06989a #d3d7cf "
                + "#555753 #ef2929 #8ae234 #fce94f #729fcf #ad7fa8 #34e2e2 #eeeeec"},
        {"solarized_dark", "#002b36 #839496 #073642 #dc322f #859900 #b58900 #268bd2 #d33682 #2aa198 "
                + "#eee8d5 #002b36 #cb4b16 #586e75 #657b83 #839496 #6c71c4 #93a1a1 #fdf6e3"},
        {"solarized_light", "#fdf6e3 #657b83 #073642 #dc322f #859900 #b58900 #268bd2 #d33682 #2aa198 "
                + "#eee8d5 #002b36 #cb4b16 #586e75 #657b83 #839496 #6c71c4 #93a1a1 #fdf6e3"},
        {"dracula", "#282a36 #f8f8f2 #21222c #ff5555 #50fa7b #f1fa8c #bd93f9 #ff79c6 #8be9fd #f8f8f2 "
                + "#6272a4 #ff6e6e #69ff94 #ffffa5 #d6acff #ff92df #a4ffff #ffffff"},
        {"gruvbox_dark", "#282828 #ebdbb2 #282828 #cc241d #98971a #d79921 #458588 #b16286 #689d6a "
                + "#a89984 #928374 #fb4934 #b8bb26 #fabd2f #83a598 #d3869b #8ec07c #ebdbb2"},
    };

    private final SharedPreferences mPrefs;

    public TerminalSettings(Context context) {
        mPrefs = PreferenceManager.getDefaultSharedPreferences(context);
    }

    SharedPreferences prefs() {
        return mPrefs;
    }

    int fontSizeSp() {
        return mPrefs.getInt(FONT_SIZE, 14);
    }

    Typeface typeface() {
        if ("cutive".equals(mPrefs.getString(FONT, "monospace"))) {
            try {
                return Typeface.createFromFile("/system/fonts/CutiveMono.ttf");
            } catch (RuntimeException e) {
                return Typeface.MONOSPACE;
            }
        }
        return Typeface.MONOSPACE;
    }

    /* The palette of the theme, for every terminal (the scheme is shared), and its background */
    int applyTheme() {
        String id = mPrefs.getString(THEME, "default");
        String palette = null;
        for (String[] t : THEMES) if (t[0].equals(id)) palette = t[1];
        Properties props = new Properties();
        if (palette != null) {
            String[] c = palette.split(" ");
            props.setProperty("background", c[0]);
            props.setProperty("foreground", c[1]);
            for (int i = 0; i < 16; i++) props.setProperty("color" + i, c[2 + i]);
        }
        TerminalColors.COLOR_SCHEME.updateWith(props);
        return palette == null ? 0xff000000 : android.graphics.Color.parseColor(palette.split(" ")[0]);
    }

    int cursorStyle() {
        switch (mPrefs.getString(CURSOR_STYLE, "block")) {
            case "underline":
                return TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE;
            case "bar":
                return TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR;
            default:
                return TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK;
        }
    }

    boolean cursorBlink() {
        return mPrefs.getBoolean(CURSOR_BLINK, false);
    }

    /** The keys of the extra keys bar, as names (ESC, CTRL, LEFT...) or characters. */
    List<String> extraKeys() {
        String s = mPrefs.getString(EXTRA_KEYS, DEFAULT_EXTRA_KEYS).trim();
        if (s.isEmpty()) s = DEFAULT_EXTRA_KEYS;
        return new ArrayList<>(Arrays.asList(s.split("\\s+")));
    }

    /** "keyboard" (with the soft keyboard), "always", "never". */
    String extraKeysShown() {
        return mPrefs.getString(EXTRA_KEYS_SHOWN, "keyboard");
    }

    boolean backIsEscape() {
        return "escape".equals(mPrefs.getString(BACK_KEY, "escape"));
    }

    public String user() {
        String u = mPrefs.getString(USER, "user").trim();
        return u.matches("[a-z_][a-z0-9_.-]{0,31}") ? u : "user";
    }

    int scrollback() {
        try {
            return Integer.parseInt(mPrefs.getString(SCROLLBACK, "2000"));
        } catch (NumberFormatException e) {
            return 2000;
        }
    }

    boolean closeEndsSessions() {
        return mPrefs.getBoolean(CLOSE_ENDS_SESSIONS, false);
    }

    /** "none", "vibrate", "beep". */
    String bell() {
        return mPrefs.getString(BELL, "vibrate");
    }

    boolean keepScreenOn() {
        return mPrefs.getBoolean(KEEP_SCREEN_ON, false);
    }
}
