// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal.display;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.os.Bundle;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;

/**
 * The Android window of a Wayland toplevel: its surfaces are layers of the
 * SurfaceView, and the input of the view goes to the program.
 */
public class WaylandWindowActivity extends Activity {
    static final String EXTRA_ID = "org.linuxtabp11.linuxcontainer.terminal.display.ID";

    /* Pointer actions of nativePointer */
    private static final int POINTER_MOVE = 0, POINTER_LEAVE = 4, POINTER_SCROLL = 5,
            POINTER_SCROLL_END = 6;
    /* Around the program: the corners of the window round off nothing of it */
    static final int MARGIN_DP = 4;
    /* Touch actions of nativeTouch */
    private static final int TOUCH_DOWN = 0, TOUCH_MOVE = 1, TOUCH_UP = 2, TOUCH_CANCEL = 3;
    private static final int KEY_ESC = 1;  // evdev

    private long mId;
    private WaylandCompositor.Toplevel mToplevel;
    private boolean mClosedByProgram;
    private float mDensity;
    private WaylandView mView;
    private int mFrameColor;
    private FrameLayout mRoot;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mId = getIntent().getLongExtra(EXTRA_ID, 0);
        mToplevel = WaylandCompositor.toplevel(mId);
        if (mToplevel == null || mToplevel.activity != null) {
            mClosedByProgram = true;
            finishAndRemoveTask();
            return;
        }
        mToplevel.activity = this;
        mDensity = getResources().getDisplayMetrics().density;
        int frame = getColor(android.R.color.system_surface_container_high_dark);
        FrameLayout root = new FrameLayout(this);
        mRoot = root;
        root.setBackgroundColor(frame);
        WaylandView view = new WaylandView(this);
        mView = view;
        root.addView(view, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        int margin = Math.round(MARGIN_DP * mDensity);
        /* Within the bars of the system (full screen), with the margin */
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
            v.setPadding(i.left + margin, i.top + margin, i.right + margin, i.bottom + margin);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        view.requestFocus();
        mFrameColor = frame;
        updateTitle();
        /* Back is Esc for the program (the gesture, or the key) */
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> {
                    long now = android.os.SystemClock.uptimeMillis();
                    WaylandCompositor.nativeKey(mId, KEY_ESC, true, now);
                    WaylandCompositor.nativeKey(mId, KEY_ESC, false, now);
                });
    }

    void updateTitle() {
        String title = mToplevel.title.isEmpty() ? mToplevel.appId : mToplevel.title;
        if (title.isEmpty()) title = mToplevel.container;
        setTitle(title);
        /* The caption takes the color of the frame */
        ActivityManager.TaskDescription.Builder description =
                new ActivityManager.TaskDescription.Builder().setLabel(title)
                        .setPrimaryColor(mFrameColor).setBackgroundColor(mFrameColor)
                        .setStatusBarColor(mFrameColor);
        if (mToplevel.icon != null) {
            description.setIcon(android.graphics.drawable.Icon.createWithBitmap(mToplevel.icon));
        }
        setTaskDescription(description.build());
    }

    void setPointerCaptured(boolean capture) {
        if (capture) mView.requestPointerCapture();
        else mView.releasePointerCapture();
    }

    void closedByProgram() {
        mClosedByProgram = true;
        finishAndRemoveTask();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        /* The colors of the caption of the system, focused or not */
        int frame = getColor(hasFocus ? android.R.color.system_surface_container_high_dark
                : android.R.color.system_surface_dim_dark);
        mRoot.setBackgroundColor(frame);
        WaylandCompositor.nativeSetBackground(mId, frame);
        WaylandCompositor.nativeFocus(mId, hasFocus);
    }

    @Override
    protected void onDestroy() {
        if (mToplevel != null && mToplevel.activity == this) {
            mToplevel.activity = null;
            if (isFinishing() && !mClosedByProgram) WaylandCompositor.windowClosed(mToplevel);
        }
        super.onDestroy();
    }

    private final class WaylandView extends SurfaceView implements SurfaceHolder.Callback {
        private int mButtons;
        private float mSwipeX, mSwipeY;
        /* Captured touchpad: where the finger was, and pixels per unit */
        private float mPadX = Float.NaN, mPadY = Float.NaN;
        private float mPadScale = 1f;

        WaylandView(Context context) {
            super(context);
            getHolder().addCallback(this);
            setFocusable(true);
            setFocusableInTouchMode(true);
            setDefaultFocusHighlightEnabled(false);
        }

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            WaylandCompositor.nativeSetWindow(mId, holder.getSurface(), width, height, mDensity);
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            WaylandCompositor.nativeSetWindow(mId, null, 0, 0, mDensity);
        }

        private boolean isMouse(MotionEvent e) {
            return e.isFromSource(InputDevice.SOURCE_MOUSE)
                    || e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE;
        }

        private void pointer(MotionEvent e, int action) {
            mButtons = e.getButtonState();
            float v = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
            float h = e.getAxisValue(MotionEvent.AXIS_HSCROLL);
            if (e.getActionMasked() != MotionEvent.ACTION_SCROLL) v = h = 0;
            WaylandCompositor.nativePointer(mId, action, e.getX(), e.getY(), mButtons, v, h,
                    e.getEventTime());
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            /* Two fingers on the touchpad: scrolling, not the pointer */
            if (e.getClassification() == MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE) {
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    mSwipeX = e.getX();
                    mSwipeY = e.getY();
                } else if (a == MotionEvent.ACTION_MOVE) {
                    /* The distance of the gesture, or of its finger */
                    float dy = e.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE);
                    float dx = e.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_X_DISTANCE);
                    if (dx == 0 && dy == 0) {
                        dy = mSwipeY - e.getY();
                        dx = mSwipeX - e.getX();
                    }
                    mSwipeX = e.getX();
                    mSwipeY = e.getY();
                    WaylandCompositor.nativePointer(mId, POINTER_SCROLL, e.getX(), e.getY(), 0,
                            dy, dx, e.getEventTime());
                } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                    WaylandCompositor.nativePointer(mId, POINTER_SCROLL_END, e.getX(), e.getY(),
                            0, 0, 0, e.getEventTime());
                }
                return true;
            }
            if (isMouse(e)) {
                pointer(e, POINTER_MOVE);
                return true;
            }
            int action = e.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP: {
                    requestFocus();
                    int i = e.getActionIndex();
                    boolean down = action == MotionEvent.ACTION_DOWN
                            || action == MotionEvent.ACTION_POINTER_DOWN;
                    WaylandCompositor.nativeTouch(mId, down ? TOUCH_DOWN : TOUCH_UP,
                            e.getPointerId(i), e.getX(i), e.getY(i), e.getEventTime());
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    for (int i = 0; i < e.getPointerCount(); i++) {
                        WaylandCompositor.nativeTouch(mId, TOUCH_MOVE, e.getPointerId(i),
                                e.getX(i), e.getY(i), e.getEventTime());
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    WaylandCompositor.nativeTouch(mId, TOUCH_CANCEL, 0, 0, 0, e.getEventTime());
                    return true;
                default:
                    return true;
            }
        }

        @Override
        public boolean onGenericMotionEvent(MotionEvent e) {
            if (!isMouse(e) && !e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
                return super.onGenericMotionEvent(e);
            }
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_HOVER_ENTER:
                case MotionEvent.ACTION_HOVER_MOVE:
                case MotionEvent.ACTION_SCROLL:
                case MotionEvent.ACTION_BUTTON_PRESS:
                case MotionEvent.ACTION_BUTTON_RELEASE:
                    pointer(e, POINTER_MOVE);
                    return true;
                case MotionEvent.ACTION_HOVER_EXIT:
                    /* The touchpad ends its hover as the finger lifts, the pointer still
                     * in the view: only a pointer out of it leaves (SDL locks the
                     * pointer only for the window it is in) */
                    if (e.getX() >= 0 && e.getY() >= 0 && e.getX() < getWidth()
                            && e.getY() < getHeight()) {
                        return true;
                    }
                    pointer(e, POINTER_LEAVE);
                    return true;
                default:
                    return super.onGenericMotionEvent(e);
            }
        }

        @Override
        public void onPointerCaptureChange(boolean hasCapture) {
            if (!hasCapture) WaylandCompositor.nativeCaptureLost(mId);
            mPadX = Float.NaN;
        }

        /* The pointer captured: its motion as deltas */
        @Override
        public boolean onCapturedPointerEvent(MotionEvent e) {
            float dx = 0, dy = 0;
            if (e.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
                /* The touchpad gives where the finger is: deltas from there, in
                 * pixels at about 8 per millimeter */
                InputDevice dev = e.getDevice();
                InputDevice.MotionRange range =
                        dev != null ? dev.getMotionRange(MotionEvent.AXIS_X) : null;
                if (range != null && range.getResolution() > 0) {
                    mPadScale = 8f / range.getResolution();
                }
                int a = e.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN || Float.isNaN(mPadX)
                        || e.getPointerCount() > 1) {
                    mPadX = e.getX();
                    mPadY = e.getY();
                } else if (a == MotionEvent.ACTION_MOVE) {
                    dx = (e.getX() - mPadX) * mPadScale;
                    dy = (e.getY() - mPadY) * mPadScale;
                    mPadX = e.getX();
                    mPadY = e.getY();
                }
                if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) mPadX = Float.NaN;
            } else {
                for (int h = 0; h < e.getHistorySize(); h++) {
                    dx += e.getHistoricalX(h);
                    dy += e.getHistoricalY(h);
                }
                dx += e.getX();
                dy += e.getY();
            }
            WaylandCompositor.nativeRelative(mId, dx, dy, e.getButtonState(), e.getEventTime());
            return true;
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent e) {
            int code = e.getKeyCode();
            /* Ctrl+Alt lets the pointer go, as in virtual machines */
            if (hasPointerCapture() && e.getAction() == KeyEvent.ACTION_DOWN
                    && e.isCtrlPressed() && e.isAltPressed()) {
                releasePointerCapture();
                return true;
            }
            /* The keys of the system stay the system's */
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                    || code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_POWER
                    || code == KeyEvent.KEYCODE_BACK && e.getScanCode() == 0) {
                return super.dispatchKeyEvent(e);
            }
            int scan = e.getScanCode();
            if (scan <= 0) return super.dispatchKeyEvent(e);
            if (e.getRepeatCount() > 0) return true;  // the program repeats by itself
            if (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP) {
                WaylandCompositor.nativeKey(mId, scan, e.getAction() == KeyEvent.ACTION_DOWN,
                        e.getEventTime());
            }
            return true;
        }
    }
}
