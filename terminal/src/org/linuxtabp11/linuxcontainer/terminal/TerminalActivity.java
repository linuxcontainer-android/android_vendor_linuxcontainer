// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.graphics.drawable.GradientDrawable;
import android.widget.ImageView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.terminal.TerminalSession;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A window of terminals on the containers of the Linux Container Framework:
 * one tab per login session (linuxcontainerd opens it, the Termux view shows
 * it). The sessions live in {@link SessionService}, and survive the window;
 * more windows can be opened, each with its own tabs.
 */
public class TerminalActivity extends AppCompatActivity
        implements TerminalViewClient, SessionService.Listener {
    private static final String TAG = "LinuxTerminal";
    static final String EXTRA_WINDOW = "org.linuxtabp11.linuxcontainer.terminal.WINDOW";
    /* From the quick actions of the launcher: a new session on a container, or the containers */
    static final String EXTRA_CONTAINER = "org.linuxtabp11.linuxcontainer.terminal.CONTAINER";
    static final String EXTRA_SHOW_CONTAINERS =
            "org.linuxtabp11.linuxcontainer.terminal.SHOW_CONTAINERS";
    private static final int MIN_FONT_SP = 6;
    private static final int MAX_FONT_SP = 40;
    /* The tab in view is part of the terminal: the same black */
    private int mTerminalColor = Color.BLACK;
    private FrameLayout mScreen;
    private boolean mImeVisible;
    private TerminalSettings mSettings;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener mSettingsListener =
            (prefs, key) -> applySettings();

    private TerminalView mTerminalView;
    private TextView mMessage;
    private ExtraKeysBar mExtraKeys;
    private LinearLayout mTabs;
    private float mFontSp = 14;

    private int mWindow;
    private SessionService mService;
    private TerminalSession mCurrent;
    /* The containers, the first tab (it cannot be closed) */
    private ContainersPanel mPanel;
    private boolean mShowingContainers;
    /* A session asked for (quick action) before the service was bound */
    private String mPendingContainer;
    private boolean mPendingShowContainers;
    /* The sessions this window has shown: a new one (from here or elsewhere) gets the view */
    private final Set<TerminalSession> mKnown = new HashSet<>();

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            mService = ((SessionService.LocalBinder) binder).getService();
            mService.addListener(TerminalActivity.this);
            if (mPendingContainer != null) {
                String container = mPendingContainer;
                mPendingContainer = null;
                if (mService.sessionsOf(mWindow).isEmpty()) showMessage(getString(R.string.starting));
                else onSessionsChanged();
                mService.openSession(mWindow, container, null, null);
            } else if (mPendingShowContainers) {
                mPendingShowContainers = false;
                onSessionsChanged();
                showContainers();
            } else if (!mService.sessionsOf(mWindow).isEmpty()) {
                onSessionsChanged();
            } else if (mService.opening(mWindow)) {
                /* A tab on its way */
                showMessage(getString(R.string.starting));
            } else {
                /* Nothing is opened, nor started, behind the user's back: the containers */
                showContainers();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mService = null;
        }
    };

    private final ServiceConnection mDisplay = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        /* The Wayland displays, while a window of the Terminal is open too */
        bindService(new Intent(this,
                org.linuxtabp11.linuxcontainer.terminal.display.DisplayService.class),
                mDisplay, BIND_AUTO_CREATE | BIND_IMPORTANT);
        mWindow = savedInstanceState != null
                ? savedInstanceState.getInt(EXTRA_WINDOW)
                : getIntent().getIntExtra(EXTRA_WINDOW, SessionService.MAIN_WINDOW);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        /* Behind the system bars, the color of the tab bar; the terminal is black */
        root.setBackgroundColor(color(R.attr.colorSurfaceContainer));

        /*
         * Tabs as tabs (rounded on top, the one in view joined to the
         * terminal), then new tab, new window and the containers
         */
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.BOTTOM);
        bar.setBackgroundColor(color(R.attr.colorSurfaceContainer));
        bar.setPadding(dp(8), dp(8), dp(4), 0);
        HorizontalScrollView tabsScroll = new HorizontalScrollView(this);
        tabsScroll.setHorizontalScrollBarEnabled(false);
        mTabs = new LinearLayout(this);
        mTabs.setOrientation(LinearLayout.HORIZONTAL);
        mTabs.setGravity(Gravity.BOTTOM);
        tabsScroll.addView(mTabs);
        bar.addView(tabsScroll, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        barButton(bar, R.drawable.ic_add, R.string.new_tab, v -> newTab());
        barButton(bar, R.drawable.ic_new_window, R.string.new_window, v -> newWindow());
        barButton(bar, R.drawable.ic_settings, R.string.settings_terminal, v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        root.addView(bar);

        FrameLayout screen = new FrameLayout(this);
        mScreen = screen;
        screen.setBackgroundColor(mTerminalColor);
        root.addView(screen, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        mTerminalView = new TerminalView(this, null);
        mTerminalView.setTerminalViewClient(this);
        mTerminalView.setFocusable(true);
        mTerminalView.setFocusableInTouchMode(true);
        setFontSize();
        screen.addView(mTerminalView);
        mMessage = new TextView(this);
        mMessage.setGravity(Gravity.CENTER);
        mMessage.setTextColor(color(R.attr.colorOnSurface));
        mMessage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mMessage.setVisibility(View.GONE);
        screen.addView(mMessage);
        mPanel = new ContainersPanel(this, new ContainersPanel.Host() {
            @Override
            public SessionService sessions() {
                return mService;
            }

            @Override
            public void openTerminal(String container) {
                if (mService == null) return;
                showMessage(getString(R.string.starting));
                mService.openSession(mWindow, container, null, null);
            }
        });
        mPanel.view().setVisibility(View.GONE);
        screen.addView(mPanel.view());

        /* The keys the soft keyboard lacks: shown with it, not with a hardware keyboard */
        mExtraKeys = new ExtraKeysBar(this, mTerminalView);
        mExtraKeys.setVisibility(View.GONE);
        root.addView(mExtraKeys, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        /* Edge to edge: keep the terminal out of the bars and the keyboard */
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.ime()
                            | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            mImeVisible = insets.isVisible(WindowInsets.Type.ime());
            updateExtraKeys();
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        mSettings = new TerminalSettings(this);
        mSettings.prefs().registerOnSharedPreferenceChangeListener(mSettingsListener);
        applySettings();
        mTerminalView.requestFocus();

        handleIntent(getIntent());
        bindService(new Intent(this, SessionService.class), mConnection,
                Context.BIND_AUTO_CREATE);

        /*
         * Back (key or gesture) is Esc for the programs of the container; the
         * window closes with its own button. Gestures come as this callback,
         * not as a key, to apps of this SDK.
         */
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (mSettings.backIsEscape() && !mShowingContainers && mCurrent != null
                        && mCurrent.isRunning()) {
                    mCurrent.writeCodePoint(false, 27);
                    return;
                }
                /* From the containers: back to a terminal, or, with none, the window closes */
                List<TerminalSession> sessions = mService != null
                        ? mService.sessionsOf(mWindow) : java.util.Collections.emptyList();
                if (mShowingContainers && !sessions.isEmpty()) {
                    select(mCurrent != null && sessions.contains(mCurrent)
                            ? mCurrent : sessions.get(sessions.size() - 1));
                } else {
                    finish();
                }
            }
        });
    }

    /* A quick action reaching a window that is already there */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIntent(intent);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String container = intent.getStringExtra(EXTRA_CONTAINER);
        if (container != null) {
            if (mService != null) mService.openSession(mWindow, container, null, null);
            else mPendingContainer = container;
        } else if (intent.getBooleanExtra(EXTRA_SHOW_CONTAINERS, false)) {
            if (mService != null) showContainers();
            else mPendingShowContainers = true;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(EXTRA_WINDOW, mWindow);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (mShowingContainers) mPanel.refresh();
    }

    /* The settings, as they are now: at start, and whenever they change */
    private void applySettings() {
        mFontSp = mSettings.fontSizeSp();
        setFontSize();
        mTerminalView.setTypeface(mSettings.typeface());
        mTerminalColor = mSettings.applyTheme();
        mScreen.setBackgroundColor(mTerminalColor);
        if (mService != null) {
            for (TerminalSession s : mService.sessionsOf(mWindow)) {
                if (s.getEmulator() == null) continue;
                s.getEmulator().mColors.reset();
                s.getEmulator().setCursorStyle();
            }
        }
        mTerminalView.setTerminalCursorBlinkerRate(mSettings.cursorBlink() ? 600 : 0);
        mTerminalView.setTerminalCursorBlinkerState(mSettings.cursorBlink(), true);
        mExtraKeys.setKeys(mSettings.extraKeys());
        updateExtraKeys();
        if (mSettings.keepScreenOn()) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        mTerminalView.invalidate();
        refreshTabs();
    }

    /* With the soft keyboard, always or never; never on the containers tab */
    private void updateExtraKeys() {
        String shown = mSettings != null ? mSettings.extraKeysShown() : "keyboard";
        boolean visible = !mShowingContainers && ("always".equals(shown)
                || ("keyboard".equals(shown) && mImeVisible));
        mExtraKeys.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    @Override
    protected void onDestroy() {
        mSettings.prefs().unregisterOnSharedPreferenceChangeListener(mSettingsListener);
        mPanel.destroy();
        if (mService != null) {
            mService.removeListener(this);
            /* Closed for good: its tabs go to the main window, or end (a setting) */
            if (isFinishing() && mSettings.closeEndsSessions()) {
                for (TerminalSession s : mService.sessionsOf(mWindow)) mService.closeSession(s);
            } else if (isFinishing()) {
                mService.windowClosed(mWindow);
            }
        }
        unbindService(mConnection);
        unbindService(mDisplay);
        super.onDestroy();
    }

    /* A new tab on the container of the terminal in view, or the containers to choose one */
    private void newTab() {
        if (mService == null) return;
        String container = !mShowingContainers && mCurrent != null
                ? mService.containerOf(mCurrent) : null;
        if (container == null) {
            showContainers();
            return;
        }
        mService.openSession(mWindow, container, null, null);
    }

    /* The containers tab in view: the list instead of the terminal */
    private void showContainers() {
        mShowingContainers = true;
        mMessage.setVisibility(View.GONE);
        mTerminalView.setVisibility(View.GONE);
        updateExtraKeys();
        mPanel.view().setVisibility(View.VISIBLE);
        getSystemService(InputMethodManager.class)
                .hideSoftInputFromWindow(mTerminalView.getWindowToken(), 0);
        setTitle(R.string.containers);
        mPanel.refresh();
        refreshTabs();
    }

    private void newWindow() {
        if (mService == null) return;
        startActivity(new Intent(this, TerminalActivity.class)
                .putExtra(EXTRA_WINDOW, mService.newWindowId())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                        | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
    }

    private void select(TerminalSession session) {
        mCurrent = session;
        mShowingContainers = false;
        mPanel.view().setVisibility(View.GONE);
        mTerminalView.setVisibility(View.VISIBLE);
        updateExtraKeys();
        mMessage.setVisibility(View.GONE);
        mTerminalView.attachSession(session);
        mTerminalView.requestFocus();
        refreshTabs();
    }

    private void refreshTabs() {
        mTabs.removeAllViews();
        mTabs.addView(containersTab());
        if (mService == null) return;
        List<TerminalSession> sessions = mService.sessionsOf(mWindow);
        for (int i = 0; i < sessions.size(); i++) {
            TerminalSession s = sessions.get(i);
            String title = mService.titleOf(s);
            if (title == null) title = s.getTitle();
            if (title == null || title.isEmpty()) title = s.mSessionName + " " + (i + 1);
            mTabs.addView(tab(s, title));
        }
        if (mCurrent != null && !mShowingContainers) {
            String title = mCurrent.getTitle();
            setTitle(title != null && !title.isEmpty() ? title : getString(R.string.app_name));
        }
    }

    /* The first tab: the containers, which cannot be closed */
    private View containersTab() {
        LinearLayout tab = tabShape(mShowingContainers);
        tab.setPadding(dp(12), 0, dp(16), 0);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_list);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(color(mShowingContainers
                ? R.attr.colorOnSurface : R.attr.colorOnSurfaceVariant)));
        tab.addView(icon, new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView label = new TextView(this);
        label.setText(R.string.tab_containers);
        label.setTextColor(color(mShowingContainers ? R.attr.colorOnSurface
                : R.attr.colorOnSurfaceVariant));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        label.setPadding(dp(8), 0, 0, 0);
        tab.addView(label);
        tab.setOnClickListener(v -> showContainers());
        tab.setFocusable(false);
        return tab;
    }

    /* A tab: rounded on top only, it stands on what it shows */
    private LinearLayout tabShape(boolean selected) {
        LinearLayout tab = new LinearLayout(this);
        tab.setOrientation(LinearLayout.HORIZONTAL);
        tab.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable shape = new GradientDrawable();
        float r = dp(12);
        shape.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        shape.setColor(selected ? (mShowingContainers ? color(R.attr.colorSurface) : mTerminalColor)
                : color(R.attr.colorSurfaceContainerHighest));
        tab.setBackground(shape);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        lp.setMarginEnd(dp(4));
        tab.setLayoutParams(lp);
        return tab;
    }

    private View tab(TerminalSession session, String title) {
        boolean selected = session == mCurrent && !mShowingContainers;
        LinearLayout tab = new LinearLayout(this);
        tab.setOrientation(LinearLayout.HORIZONTAL);
        tab.setGravity(Gravity.CENTER_VERTICAL);
        /* Rounded on top only: it stands on the terminal */
        GradientDrawable shape = new GradientDrawable();
        float r = dp(12);
        shape.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        shape.setColor(selected ? mTerminalColor
                : color(R.attr.colorSurfaceContainerHighest));
        tab.setBackground(shape);
        tab.setPadding(dp(16), 0, dp(4), 0);
        TextView label = new TextView(this);
        label.setText(title);
        label.setTextColor(color(selected ? R.attr.colorOnSurface
                : R.attr.colorOnSurfaceVariant));
        label.setSingleLine(true);
        label.setMaxWidth(dp(220));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tab.addView(label);
        ImageView close = new ImageView(this);
        close.setImageResource(R.drawable.ic_close);
        close.setImageTintList(android.content.res.ColorStateList.valueOf(
                color(R.attr.colorOnSurfaceVariant)));
        close.setPadding(dp(8), dp(8), dp(8), dp(8));
        close.setContentDescription(getString(R.string.close_tab));
        close.setOnClickListener(v -> mService.closeSession(session));
        TypedValue ripple = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, ripple, true);
        close.setBackgroundResource(ripple.resourceId);
        tab.addView(close, new LinearLayout.LayoutParams(dp(32), dp(32)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        lp.setMarginEnd(dp(4));
        tab.setLayoutParams(lp);
        tab.setOnClickListener(v -> select(session));
        /* Its menu: long press, or the secondary button of the touchpad */
        tab.setOnLongClickListener(v -> {
            tabMenu(v, session);
            return true;
        });
        tab.setOnContextClickListener(v -> {
            tabMenu(v, session);
            return true;
        });
        tab.setFocusable(false);
        return tab;
    }

    private void tabMenu(View anchor, TerminalSession session) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, R.string.rename_tab);
        menu.getMenu().add(0, 2, 1, R.string.duplicate_tab);
        menu.getMenu().add(0, 3, 2, R.string.move_tab);
        menu.getMenu().add(0, 4, 3, R.string.close_tab);
        menu.setOnMenuItemClickListener(item -> {
            if (mService == null) return true;
            switch (item.getItemId()) {
                case 1:
                    renameTab(session);
                    break;
                case 2:
                    mService.openSession(mWindow, mService.containerOf(session), null, null);
                    break;
                case 3:
                    /* Its own window: the tab goes there, as it is */
                    int window = mService.newWindowId();
                    mService.move(session, window);
                    startActivity(new Intent(this, TerminalActivity.class)
                            .putExtra(EXTRA_WINDOW, window)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
                    break;
                default:
                    mService.closeSession(session);
            }
            return true;
        });
        menu.show();
    }

    private void renameTab(TerminalSession session) {
        com.google.android.material.textfield.TextInputLayout layout =
                new com.google.android.material.textfield.TextInputLayout(this);
        layout.setHint(getString(R.string.tab_name));
        com.google.android.material.textfield.TextInputEditText edit =
                new com.google.android.material.textfield.TextInputEditText(layout.getContext());
        edit.setSingleLine(true);
        String current = mService.titleOf(session);
        edit.setText(current != null ? current : session.getTitle());
        /* Selected: typing replaces it */
        edit.setSelectAllOnFocus(true);
        edit.requestFocus();
        layout.addView(edit);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(layout);
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle(R.string.rename_tab)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.reset_tab_name, (d, w) -> mService.rename(session, null))
                .setPositiveButton(android.R.string.ok, (d, w) ->
                        mService.rename(session, edit.getText().toString().trim()))
                .show();
    }

    private void barButton(LinearLayout bar, int icon, int description,
            View.OnClickListener onClick) {
        MaterialButton b = new MaterialButton(this, null,
                R.attr.materialIconButtonStyle);
        b.setIconResource(icon);
        b.setContentDescription(getString(description));
        b.setTooltipText(getString(description));
        b.setFocusable(false);
        b.setOnClickListener(onClick);
        bar.addView(b);
    }

    private int color(int attr) {
        return MaterialColors.getColor(this, attr, Color.GRAY);
    }

    private void showMessage(String text) {
        mMessage.setText(text);
        mMessage.setVisibility(View.VISIBLE);
    }

    /*
     * Only without a hardware keyboard: with one the IME would show just its
     * navigation bar, taking height from the terminal
     */
    private void showKeyboard() {
        if (hasHardwareKeyboard()) return;
        getSystemService(InputMethodManager.class).showSoftInput(mTerminalView, 0);
    }

    private boolean hasHardwareKeyboard() {
        android.content.res.Configuration c = getResources().getConfiguration();
        return c.keyboard != android.content.res.Configuration.KEYBOARD_NOKEYS
                && c.hardKeyboardHidden != android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES;
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        /* The cover attached: the soft keyboard goes */
        if (hasHardwareKeyboard()) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(
                    mTerminalView.getWindowToken(), 0);
        }
    }

    private void setFontSize() {
        mTerminalView.setTextSize(Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, mFontSp, getResources().getDisplayMetrics())));
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    /* SessionService.Listener */

    @Override
    public void onSessionsChanged() {
        if (mService == null) return;
        List<TerminalSession> sessions = mService.sessionsOf(mWindow);
        if (sessions.isEmpty()) {
            mCurrent = null;
            /* The last tab closed: back to the containers */
            if (!mService.opening(mWindow)) showContainers();
            else refreshTabs();
            return;
        }
        TerminalSession fresh = null;
        for (TerminalSession s : sessions) if (!mKnown.contains(s)) fresh = s;
        mKnown.retainAll(sessions);
        mKnown.addAll(sessions);
        if (fresh != null) {
            /* A new tab, opened here or by the containers screen: show it */
            select(fresh);
            showKeyboard();
            return;
        }
        if (mCurrent == null || !sessions.contains(mCurrent)) {
            if (mShowingContainers) {
                mCurrent = sessions.get(sessions.size() - 1);
                refreshTabs();
            } else {
                select(sessions.get(sessions.size() - 1));
            }
            return;
        }
        refreshTabs();
    }

    @Override
    public void onTextChanged(TerminalSession session) {
        if (session == mCurrent) mTerminalView.onScreenUpdated();
    }

    @Override
    public void onSessionStartFailed(int window, String message) {
        if (window != mWindow) return;
        mMessage.setVisibility(View.GONE);
        com.google.android.material.snackbar.Snackbar.make(mPanel.view(), message,
                com.google.android.material.snackbar.Snackbar.LENGTH_LONG).show();
        if (mCurrent == null) showContainers();
    }

    @Override
    public void onCreationsChanged() {
        mPanel.onCreationsChanged();
    }

    @Override
    public void onCreationFailed(String name, String message) {
        mPanel.onCreationFailed(name, message);
    }

    /* TerminalViewClient */

    @Override
    public float onScale(float scale) {
        if (scale < 0.9f || scale > 1.1f) {
            mFontSp = Math.max(MIN_FONT_SP, Math.min(MAX_FONT_SP, mFontSp * scale));
            setFontSize();
            return 1.0f;
        }
        return scale;
    }

    @Override
    public void onSingleTapUp(MotionEvent e) {
        mTerminalView.requestFocus();
        showKeyboard();
    }

    @Override
    public boolean shouldBackButtonBeMappedToEscape() {
        /* Back is Esc, sent by the back callback (key and gesture alike): not twice */
        return false;
    }

    @Override
    public boolean shouldEnforceCharBasedInput() {
        return false;
    }

    @Override
    public boolean shouldUseCtrlSpaceWorkaround() {
        return false;
    }

    @Override
    public boolean isTerminalViewSelected() {
        return true;
    }

    @Override
    public void copyModeChanged(boolean copyMode) {
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e, TerminalSession session) {
        return false;
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent e) {
        return false;
    }

    @Override
    public boolean onLongPress(MotionEvent event) {
        return false;
    }

    @Override
    public boolean readControlKey() {
        return mExtraKeys.readCtrl();
    }

    @Override
    public boolean readAltKey() {
        return mExtraKeys.readAlt();
    }

    @Override
    public boolean readShiftKey() {
        return false;
    }

    @Override
    public boolean readFnKey() {
        return false;
    }

    @Override
    public boolean onCodePoint(int codePoint, boolean ctrlDown, TerminalSession session) {
        return false;
    }

    @Override
    public void onEmulatorSet() {
    }

    @Override
    public void logError(String tag, String message) {
        Log.e(tag, message);
    }

    @Override
    public void logWarn(String tag, String message) {
        Log.w(tag, message);
    }

    @Override
    public void logInfo(String tag, String message) {
        Log.i(tag, message);
    }

    @Override
    public void logDebug(String tag, String message) {
        Log.d(tag, message);
    }

    @Override
    public void logVerbose(String tag, String message) {
        Log.v(tag, message);
    }

    @Override
    public void logStackTraceWithMessage(String tag, String message, Exception e) {
        Log.e(tag, message, e);
    }

    @Override
    public void logStackTrace(String tag, Exception e) {
        Log.e(tag, "", e);
    }
}
