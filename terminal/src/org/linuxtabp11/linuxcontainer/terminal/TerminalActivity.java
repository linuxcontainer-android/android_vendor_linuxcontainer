// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ServiceManager;
import android.os.ServiceSpecificException;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.view.TerminalView;
import com.termux.view.TerminalViewClient;

import org.linuxtabp11.linuxcontainer.ContainerState;
import org.linuxtabp11.linuxcontainer.ILinuxContainerService;

import java.util.Arrays;

/**
 * A terminal on a container of the Linux Container Framework: a login session
 * (linuxcontainerd opens it, and gives the master side of its pseudo-terminal)
 * shown in the terminal view of Termux. Starts the container if it is not
 * running; the session ends with the activity.
 */
public class TerminalActivity extends Activity
        implements TerminalViewClient, TerminalSessionClient {
    private static final String TAG = "LinuxTerminal";
    private static final String SERVICE = "linuxcontainer";
    private static final String DEFAULT_CONTAINER = "debian";
    private static final String USER = "user";
    private static final int TRANSCRIPT_ROWS = 2000;
    private static final int MIN_FONT_SP = 6;
    private static final int MAX_FONT_SP = 40;

    private TerminalView mTerminalView;
    private TextView mMessage;
    private ExtraKeysBar mExtraKeys;
    private TerminalSession mSession;
    private float mFontSp = 14;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        FrameLayout screen = new FrameLayout(this);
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
        mMessage.setTextColor(Color.WHITE);
        mMessage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mMessage.setVisibility(View.GONE);
        screen.addView(mMessage);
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
            mExtraKeys.setVisibility(
                    insets.isVisible(WindowInsets.Type.ime()) ? View.VISIBLE : View.GONE);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        mTerminalView.requestFocus();

        IBinder binder = ServiceManager.checkService(SERVICE);
        if (binder == null) {
            showMessage(getString(R.string.containers_off));
            return;
        }
        ILinuxContainerService service = ILinuxContainerService.Stub.asInterface(binder);
        new Thread(() -> connect(service), "LinuxTerminalConnect").start();
    }

    /* Off the main thread: starting a container takes a moment */
    private void connect(ILinuxContainerService service) {
        try {
            String[] names = service.listContainers();
            if (names.length == 0) {
                showMessage(getString(R.string.no_container));
                return;
            }
            String name = Arrays.asList(names).contains(DEFAULT_CONTAINER)
                    ? DEFAULT_CONTAINER : names[0];
            if (service.getState(name) != ContainerState.RUNNING) {
                showMessage(getString(R.string.starting, name));
                service.start(name);
            }
            org.linuxtabp11.linuxcontainer.TerminalSession ts =
                    service.openTerminal(name, USER, 80, 24);
            runOnUiThread(() -> attach(name, ts));
        } catch (ServiceSpecificException e) {
            Log.e(TAG, "connect", e);
            showMessage(getString(R.string.error, e.getMessage()));
        } catch (Exception e) {
            Log.e(TAG, "connect", e);
            showMessage(getString(R.string.error, e.toString()));
        }
    }

    private void attach(String name, org.linuxtabp11.linuxcontainer.TerminalSession ts) {
        if (isDestroyed()) {
            new ContainerPty(ts.pty).close();
            return;
        }
        mMessage.setVisibility(View.GONE);
        mSession = new TerminalSession(new ContainerPty(ts.pty), TRANSCRIPT_ROWS, this);
        mSession.mSessionName = name;
        mTerminalView.attachSession(mSession);
        mTerminalView.requestFocus();
        showKeyboard();
    }

    private void showMessage(String text) {
        runOnUiThread(() -> {
            mMessage.setText(text);
            mMessage.setVisibility(View.VISIBLE);
        });
    }

    private void showKeyboard() {
        getSystemService(InputMethodManager.class).showSoftInput(mTerminalView, 0);
    }

    private void setFontSize() {
        mTerminalView.setTextSize(Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, mFontSp, getResources().getDisplayMetrics())));
    }

    @Override
    protected void onDestroy() {
        if (mSession != null) mSession.finishIfRunning();
        super.onDestroy();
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

    /* TerminalSessionClient */

    @Override
    public void onTextChanged(TerminalSession changedSession) {
        mTerminalView.onScreenUpdated();
    }

    @Override
    public void onTitleChanged(TerminalSession changedSession) {
        String title = changedSession.getTitle();
        if (title != null) setTitle(title);
    }

    @Override
    public void onSessionFinished(TerminalSession finishedSession) {
        finish();
    }

    @Override
    public void onCopyTextToClipboard(TerminalSession session, String text) {
        getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text));
    }

    @Override
    public void onPasteTextFromClipboard(TerminalSession session) {
        ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0 || mSession == null) return;
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        if (text != null) mSession.getEmulator().paste(text.toString());
    }

    @Override
    public void onBell(TerminalSession session) {
    }

    @Override
    public void onColorsChanged(TerminalSession session) {
        mTerminalView.invalidate();
    }

    @Override
    public void onTerminalCursorStateChange(boolean state) {
    }

    @Override
    public Integer getTerminalCursorStyle() {
        return TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE;
    }

    /* Logging, for both clients */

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
