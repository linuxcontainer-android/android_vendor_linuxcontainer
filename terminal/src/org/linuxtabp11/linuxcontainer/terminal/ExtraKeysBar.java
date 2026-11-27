// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.content.Context;
import android.graphics.Color;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;
import com.termux.view.TerminalView;

/**
 * The keys a soft keyboard lacks, in a row above it (as Termux and the
 * Terminal of AVF do): Esc, Tab, Ctrl, Alt, arrows, Home/End, PgUp/PgDn and a
 * few symbols. Ctrl and Alt apply to the next key, typed here or on the
 * keyboard.
 */
final class ExtraKeysBar extends HorizontalScrollView {

    private final TerminalView mTerminalView;
    private final LinearLayout mRow;
    private TextView mCtrl;
    private TextView mAlt;
    private boolean mCtrlOn;
    private boolean mAltOn;
    private final int mTextColor;
    private final int mActiveColor;

    ExtraKeysBar(Context context, TerminalView terminalView) {
        super(context);
        mTerminalView = terminalView;
        setHorizontalScrollBarEnabled(false);
        /* The colors of the theme: the surface of the tab bar, Ctrl and Alt on in the primary color */
        setBackgroundColor(MaterialColors.getColor(context,
                R.attr.colorSurfaceContainer, Color.DKGRAY));
        mTextColor = MaterialColors.getColor(context,
                R.attr.colorOnSurface, Color.WHITE);
        mActiveColor = MaterialColors.getColor(context,
                R.attr.colorPrimary, Color.CYAN);

        mRow = new LinearLayout(context);
        mRow.setOrientation(LinearLayout.HORIZONTAL);
        addView(mRow);
        setKeys(java.util.Arrays.asList(TerminalSettings.DEFAULT_EXTRA_KEYS.split(" ")));
    }

    /*
     * The keys, by name (ESC, TAB, CTRL, ALT, arrows, HOME, END, PGUP, PGDN,
     * INS, DEL, F1-F12) or as the character they type
     */
    void setKeys(java.util.List<String> keys) {
        mRow.removeAllViews();
        mCtrl = null;
        mAlt = null;
        mCtrlOn = false;
        mAltOn = false;
        for (String k : keys) {
            String key = k.toUpperCase(java.util.Locale.ROOT);
            switch (key) {
                case "CTRL":
                    mCtrl = addToggle(mRow, "CTRL", () -> {
                        mCtrlOn = !mCtrlOn;
                        update();
                    });
                    continue;
                case "ALT":
                    mAlt = addToggle(mRow, "ALT", () -> {
                        mAltOn = !mAltOn;
                        update();
                    });
                    continue;
                default:
                    break;
            }
            int code = keyCode(key);
            if (code != KeyEvent.KEYCODE_UNKNOWN) addKey(mRow, label(key), code);
            else addText(mRow, k);
        }
    }

    private static int keyCode(String key) {
        switch (key) {
            case "ESC": return KeyEvent.KEYCODE_ESCAPE;
            case "TAB": return KeyEvent.KEYCODE_TAB;
            case "LEFT": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "DOWN": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "UP": return KeyEvent.KEYCODE_DPAD_UP;
            case "RIGHT": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "HOME": return KeyEvent.KEYCODE_MOVE_HOME;
            case "END": return KeyEvent.KEYCODE_MOVE_END;
            case "PGUP": return KeyEvent.KEYCODE_PAGE_UP;
            case "PGDN": return KeyEvent.KEYCODE_PAGE_DOWN;
            case "INS": return KeyEvent.KEYCODE_INSERT;
            case "DEL": return KeyEvent.KEYCODE_FORWARD_DEL;
            default:
                if (key.matches("F([1-9]|1[0-2])")) {
                    return KeyEvent.KEYCODE_F1 + Integer.parseInt(key.substring(1)) - 1;
                }
                return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    private static String label(String key) {
        switch (key) {
            case "LEFT": return "←";
            case "DOWN": return "↓";
            case "UP": return "↑";
            case "RIGHT": return "→";
            default: return key;
        }
    }

    /** Reads Ctrl for the terminal view, and releases it (it applies to one key). */
    boolean readCtrl() {
        boolean on = mCtrlOn;
        if (on) {
            mCtrlOn = false;
            update();
        }
        return on;
    }

    /** Reads Alt for the terminal view, and releases it. */
    boolean readAlt() {
        boolean on = mAltOn;
        if (on) {
            mAltOn = false;
            update();
        }
        return on;
    }

    private void update() {
        if (mCtrl != null) mCtrl.setTextColor(mCtrlOn ? mActiveColor : mTextColor);
        if (mAlt != null) mAlt.setTextColor(mAltOn ? mActiveColor : mTextColor);
    }

    private TextView button(LinearLayout row, String label) {
        TextView b = new TextView(getContext());
        b.setText(label);
        b.setTextColor(mTextColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setGravity(Gravity.CENTER);
        b.setMinWidth(dp(56));
        b.setMinHeight(dp(44));
        b.setPadding(dp(8), 0, dp(8), 0);
        TypedValue ripple = new TypedValue();
        getContext().getTheme().resolveAttribute(
                android.R.attr.selectableItemBackground, ripple, true);
        b.setBackgroundResource(ripple.resourceId);
        /* Not focusable: the keyboard stays with the terminal */
        b.setFocusable(false);
        row.addView(b);
        return b;
    }

    private void addKey(LinearLayout row, String label, int keyCode) {
        button(row, label).setOnClickListener(v -> sendKey(keyCode));
    }

    private TextView addToggle(LinearLayout row, String label, Runnable onClick) {
        TextView b = button(row, label);
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private void addText(LinearLayout row, String text) {
        button(row, text).setOnClickListener(v -> {
            /* Through the view, which applies Ctrl and Alt */
            mTerminalView.inputCodePoint(text.codePointAt(0),
                    readCtrl(), readAlt());
        });
    }

    private void sendKey(int keyCode) {
        int meta = 0;
        if (readCtrl()) meta |= KeyEvent.META_CTRL_ON | KeyEvent.META_CTRL_LEFT_ON;
        if (readAlt()) meta |= KeyEvent.META_ALT_ON | KeyEvent.META_ALT_LEFT_ON;
        long now = SystemClock.uptimeMillis();
        mTerminalView.onKeyDown(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta));
        mTerminalView.onKeyUp(keyCode,
                new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta));
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
