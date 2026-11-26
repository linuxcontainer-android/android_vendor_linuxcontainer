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

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        addView(row);

        addKey(row, "ESC", KeyEvent.KEYCODE_ESCAPE);
        addKey(row, "TAB", KeyEvent.KEYCODE_TAB);
        mCtrl = addToggle(row, "CTRL", () -> {
            mCtrlOn = !mCtrlOn;
            update();
        });
        mAlt = addToggle(row, "ALT", () -> {
            mAltOn = !mAltOn;
            update();
        });
        addKey(row, "←", KeyEvent.KEYCODE_DPAD_LEFT);
        addKey(row, "↓", KeyEvent.KEYCODE_DPAD_DOWN);
        addKey(row, "↑", KeyEvent.KEYCODE_DPAD_UP);
        addKey(row, "→", KeyEvent.KEYCODE_DPAD_RIGHT);
        addKey(row, "HOME", KeyEvent.KEYCODE_MOVE_HOME);
        addKey(row, "END", KeyEvent.KEYCODE_MOVE_END);
        addKey(row, "PGUP", KeyEvent.KEYCODE_PAGE_UP);
        addKey(row, "PGDN", KeyEvent.KEYCODE_PAGE_DOWN);
        for (String s : new String[] {"-", "/", "|", "~", "*", "&", "$"}) {
            addText(row, s);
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
        mCtrl.setTextColor(mCtrlOn ? mActiveColor : mTextColor);
        mAlt.setTextColor(mAltOn ? mActiveColor : mTextColor);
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
