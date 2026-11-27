// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ServiceManager;
import android.util.Log;

import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;

import org.linuxtabp11.linuxcontainer.ContainerState;
import org.linuxtabp11.linuxcontainer.ILinuxContainerCallback;
import org.linuxtabp11.linuxcontainer.ILinuxContainerService;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Keeps the terminal sessions while they run, whatever happens to the windows
 * (a foreground service, with a notification while there are sessions). Each
 * session belongs to a window (its tabs); the sessions of a window that is
 * closed go to the main one. Session events go to the windows.
 */
public class SessionService extends Service implements TerminalSessionClient {
    /* The Wayland displays of the containers live as long as the sessions */
    private final android.content.ServiceConnection mDisplay = new android.content.ServiceConnection() {
        @Override
        public void onServiceConnected(android.content.ComponentName name, IBinder binder) {
        }

        @Override
        public void onServiceDisconnected(android.content.ComponentName name) {
        }
    };

    /*
     * The running containers: the service stays in the foreground while any
     * runs (their programs may open windows), not only while sessions do
     */
    private final Set<String> mRunning = new HashSet<>();
    private ILinuxContainerService mStates;
    private final ILinuxContainerCallback mStateCallback = new ILinuxContainerCallback.Stub() {
        @Override
        public void onStateChanged(String name, int state) {
            mMain.post(() -> {
                boolean changed = state == ContainerState.RUNNING ? mRunning.add(name)
                        : mRunning.remove(name);
                if (changed) updateForeground();
            });
        }

        @Override
        public void onSessionEnded(int sessionId, int status) {
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        bindService(new Intent(this, org.linuxtabp11.linuxcontainer.terminal.display.DisplayService.class),
                mDisplay, BIND_AUTO_CREATE | BIND_IMPORTANT);
        new Thread(() -> {
            IBinder binder = ServiceManager.checkService(SERVICE);
            if (binder == null) return;
            ILinuxContainerService service = ILinuxContainerService.Stub.asInterface(binder);
            try {
                service.registerCallback(mStateCallback);
                Set<String> running = new HashSet<>();
                for (String name : service.listContainers()) {
                    if (service.getState(name) == ContainerState.RUNNING) running.add(name);
                }
                mMain.post(() -> {
                    mStates = service;
                    mRunning.addAll(running);
                    updateForeground();
                });
            } catch (android.os.RemoteException e) {
                Log.w(TAG, "container states", e);
            }
        }).start();
    }

    @Override
    public void onDestroy() {
        if (mStates != null) {
            ILinuxContainerService service = mStates;
            new Thread(() -> {
                try {
                    service.unregisterCallback(mStateCallback);
                } catch (android.os.RemoteException e) {
                    // gone with it
                }
            }).start();
        }
        unbindService(mDisplay);
        super.onDestroy();
    }

    private static final String TAG = "LinuxTerminal";
    private static final String SERVICE = "linuxcontainer";

    private static final String CHANNEL = "sessions";
    private static final String CHANNEL_CREATED = "created";
    private static final String CHANNEL_CREATING = "creating";
    private static final int NOTIFICATION_ID = 1;
    private static final int NOTIFICATION_CREATED = 2;
    static final String ACTION_EXIT = "org.linuxtabp11.linuxcontainer.terminal.EXIT";
    static final int MAIN_WINDOW = 0;

    /** What a window hears about the sessions. Main thread. */
    interface Listener {
        void onSessionsChanged();

        void onTextChanged(TerminalSession session);

        void onSessionStartFailed(int window, String message);

        /** Containers being created, or done. */
        default void onCreationsChanged() {
        }

        default void onCreationFailed(String name, String message) {
        }
    }

    /** A container being created: what it is doing, how far (0-100, -1 unknown). */
    static final class Creation {
        final String name;
        String status;
        int percent = -1;

        Creation(String name) {
            this.name = name;
        }
    }

    /** A session and the window whose tab it is. */
    static final class Entry {
        final TerminalSession session;
        final String container;
        int window;
        /* The name the user gave the tab, or null: the title the shell sets */
        String title;

        Entry(TerminalSession session, String container, int window) {
            this.session = session;
            this.container = container;
            this.window = window;
        }
    }

    final class LocalBinder extends Binder {
        SessionService getService() {
            return SessionService.this;
        }
    }

    private final IBinder mBinder = new LocalBinder();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final List<Entry> mEntries = new ArrayList<>();
    private final List<Listener> mListeners = new CopyOnWriteArrayList<>();
    private int mNextWindow = MAIN_WINDOW + 1;
    /* Sessions being opened, by window (main thread) */
    private final Map<Integer, Integer> mOpening = new HashMap<>();
    /* Containers being created, in order (main thread) */
    private final Map<String, Creation> mCreations = new LinkedHashMap<>();

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_EXIT.equals(intent.getAction())) {
            for (Entry e : new ArrayList<>(mEntries)) e.session.finishIfRunning();
            mEntries.clear();
            notifyChanged();
            /* Exit: the containers go too, or the service would stay for them */
            Set<String> running = new HashSet<>(mRunning);
            ILinuxContainerService service = mStates;
            if (service != null && !running.isEmpty()) {
                new Thread(() -> {
                    for (String name : running) {
                        try {
                            service.stop(name);
                        } catch (android.os.RemoteException | RuntimeException e) {
                            Log.w(TAG, "stop " + name, e);
                        }
                    }
                }).start();
            }
            updateForeground();
        }
        return START_NOT_STICKY;
    }

    void addListener(Listener l) {
        mListeners.add(l);
    }

    void removeListener(Listener l) {
        mListeners.remove(l);
    }

    int newWindowId() {
        return mNextWindow++;
    }

    /** The sessions (tabs) of a window, in order. */
    List<TerminalSession> sessionsOf(int window) {
        List<TerminalSession> list = new ArrayList<>();
        for (Entry e : mEntries) if (e.window == window) list.add(e.session);
        return list;
    }

    /** A window closed for good: its tabs go to the main window. */
    void windowClosed(int window) {
        if (window == MAIN_WINDOW) return;
        for (Entry e : mEntries) if (e.window == window) e.window = MAIN_WINDOW;
        notifyChanged();
    }

    /** The containers being created. */
    List<Creation> creations() {
        return new ArrayList<>(mCreations.values());
    }

    /**
     * Creates a container from an image, in the background: its progress in
     * the notification and to the listeners; once done, a tab of the main
     * window sets it up (sudo, the user) and a notification says it is ready.
     */
    void createContainer(LxcImages.Image image, String name, long sizeBytes) {
        if (mCreations.containsKey(name)) return;
        Distributions.remember(this, name, image.distribution);
        Creation creation = new Creation(name);
        creation.status = getString(R.string.downloading_short);
        mCreations.put(name, creation);
        creationsChanged();
        new Thread(() -> {
            try {
                IBinder binder = ServiceManager.checkService(SERVICE);
                if (binder == null) throw new IOException(getString(R.string.containers_off));
                ILinuxContainerService service = ILinuxContainerService.Stub.asInterface(binder);
                ContainerCreator.create(service, getCacheDir(), image, name, sizeBytes,
                        new ContainerCreator.Progress() {
                            @Override
                            public void onDownloading(int percent) {
                                progress(creation, getString(R.string.downloading, Math.max(percent, 0)), percent);
                            }

                            @Override
                            public void onUnpacking(long mb) {
                                progress(creation, mb == 0 ? getString(R.string.unpacking)
                                        : getString(R.string.unpacking_mb, mb), -1);
                            }
                        });
                mMain.post(() -> {
                    mCreations.remove(name);
                    creationsChanged();
                    notifyCreated(name, null);
                    /* First start: sudo and the user, then the user's shell */
                    openSession(MAIN_WINDOW, name, "root", setupCommand());
                });
            } catch (Exception e) {
                Log.e(TAG, "create " + name, e);
                String message = e.getMessage() != null ? e.getMessage() : e.toString();
                mMain.post(() -> {
                    mCreations.remove(name);
                    creationsChanged();
                    notifyCreated(name, message);
                    for (Listener l : mListeners) l.onCreationFailed(name, message);
                });
            }
        }, "LinuxTerminalCreate").start();
    }

    private void progress(Creation creation, String status, int percent) {
        mMain.post(() -> {
            /* The notification is updated when something shows: not for every block */
            if (status.equals(creation.status) && percent == creation.percent) return;
            creation.status = status;
            creation.percent = percent;
            creationsChanged();
        });
    }

    private void creationsChanged() {
        updateForeground();
        for (Listener l : mListeners) l.onCreationsChanged();
    }

    /* Done (MESSAGE null) or failed: a notification that stays */
    private void notifyCreated(String name, String message) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_CREATED,
                getString(R.string.channel_created), NotificationManager.IMPORTANCE_DEFAULT));
        Notification.Builder b = new Notification.Builder(this, CHANNEL_CREATED)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setAutoCancel(true);
        if (message == null) {
            b.setContentTitle(getString(R.string.created_title, name))
                    .setContentText(getString(R.string.created_text))
                    .setContentIntent(PendingIntent.getActivity(this, 1, mainWindowIntent(),
                            PendingIntent.FLAG_IMMUTABLE));
        } else {
            b.setContentTitle(getString(R.string.create_failed, name))
                    .setContentText(message)
                    .setStyle(new Notification.BigTextStyle().bigText(message));
        }
        nm.notify(name, NOTIFICATION_CREATED, b.build());
    }

    private Intent mainWindowIntent() {
        /* As the launcher does: brings the main window back, or opens it */
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClass(this, TerminalActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    }

    private String setupCommand() {
        try (InputStream in = getResources().openRawResource(R.raw.setup)) {
            String script = new String(in.readAllBytes());
            return "USER_NAME=" + new TerminalSettings(this).user() + "\n" + script
                    + "\nexec su -l \"$USER_NAME\"\n";
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether sessions are being opened for a window. */
    boolean opening(int window) {
        return mOpening.getOrDefault(window, 0) > 0;
    }

    private void opened(int window) {
        mOpening.merge(window, -1, Integer::sum);
    }

    private Entry entryOf(TerminalSession session) {
        for (Entry e : mEntries) if (e.session == session) return e;
        return null;
    }

    /** The name the user gave a tab, or null. */
    String titleOf(TerminalSession session) {
        Entry e = entryOf(session);
        return e != null ? e.title : null;
    }

    /** Names a tab (null or empty: the title the shell sets again). */
    void rename(TerminalSession session, String title) {
        Entry e = entryOf(session);
        if (e == null) return;
        e.title = title == null || title.isEmpty() ? null : title;
        notifyChanged();
    }

    /** Moves a tab to another window. */
    void move(TerminalSession session, int window) {
        Entry e = entryOf(session);
        if (e == null) return;
        e.window = window;
        notifyChanged();
    }

    /** The container of a session, or null. */
    String containerOf(TerminalSession session) {
        for (Entry e : mEntries) if (e.session == session) return e.container;
        return null;
    }

    /**
     * Opens a new session for WINDOW on CONTAINER, starting it if needed, for
     * USER (null: the usual one), running COMMAND (null: a login shell).
     */
    void openSession(int window, String container, String user, String command) {
        mOpening.merge(window, 1, Integer::sum);
        new Thread(() -> {
            try {
                IBinder binder = ServiceManager.checkService(SERVICE);
                if (binder == null) {
                    failed(window, getString(R.string.containers_off));
                    return;
                }
                ILinuxContainerService service = ILinuxContainerService.Stub.asInterface(binder);
                String[] names = service.listContainers();
                if (names.length == 0) {
                    failed(window, getString(R.string.no_container));
                    return;
                }
                String name = container;
                if (name == null || !Arrays.asList(names).contains(name)) {
                    failed(window, getString(R.string.no_container));
                    return;
                }
                if (service.getState(name) != ContainerState.RUNNING) service.start(name);
                TerminalSettings settings = new TerminalSettings(this);
                org.linuxtabp11.linuxcontainer.TerminalSession ts = service.openTerminal(
                        name, user != null ? user : settings.user(), command, 80, 24);
                int scrollback = settings.scrollback();
                final String opened = name;
                mMain.post(() -> {
                    TerminalSession s = new TerminalSession(
                            new ContainerPty(ts.pty), scrollback, this);
                    s.mSessionName = opened;
                    mEntries.add(new Entry(s, opened, window));
                    opened(window);
                    LauncherShortcuts.used(this, opened);
                    updateForeground();
                    notifyChanged();
                });
            } catch (Exception e) {
                Log.e(TAG, "openSession", e);
                failed(window, getString(R.string.error, e.getMessage()));
            }
        }, "LinuxTerminalOpen").start();
    }

    /** Ends a session (closing its tab): hangs up its terminal. */
    void closeSession(TerminalSession session) {
        session.finishIfRunning();
        remove(session);
    }

    private void remove(TerminalSession session) {
        mEntries.removeIf(e -> e.session == session);
        updateForeground();
        notifyChanged();
    }

    private void failed(int window, String message) {
        mMain.post(() -> {
            opened(window);
            for (Listener l : mListeners) l.onSessionStartFailed(window, message);
        });
    }

    private void notifyChanged() {
        for (Listener l : mListeners) l.onSessionsChanged();
    }

    /*
     * Notifications: one for the sessions (it stays while there are some,
     * to get back to them or end them all) and one for each container being
     * created (its progress, until it is done): separate, they may be there
     * at the same time. The service is in the foreground on one of them.
     */
    private int mForegroundId;
    private final java.util.Set<Integer> mPostedCreations = new java.util.HashSet<>();

    private static int creationId(String name) {
        return 1000 + (name.hashCode() & 0x7fff);
    }

    private void updateForeground() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                getString(R.string.channel_sessions), NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_CREATING,
                getString(R.string.channel_creating), NotificationManager.IMPORTANCE_LOW));

        Notification sessions = mEntries.isEmpty() && mRunning.isEmpty() ? null
                : sessionsNotification();
        Map<Integer, Notification> creations = new LinkedHashMap<>();
        for (Creation c : mCreations.values()) creations.put(creationId(c.name), creationNotification(c));

        if (sessions == null && creations.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            for (int id : mPostedCreations) nm.cancel(id);
            mPostedCreations.clear();
            mForegroundId = 0;
            stopSelf();
            return;
        }
        int foregroundId = sessions != null ? NOTIFICATION_ID : creations.keySet().iterator().next();
        startForegroundService(new Intent(this, SessionService.class));
        startForeground(foregroundId, sessions != null ? sessions : creations.get(foregroundId),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        mForegroundId = foregroundId;

        if (sessions == null) nm.cancel(NOTIFICATION_ID);
        for (Map.Entry<Integer, Notification> e : creations.entrySet()) {
            if (e.getKey() != foregroundId) nm.notify(e.getKey(), e.getValue());
        }
        /* Creations done: their progress goes */
        for (int id : mPostedCreations) {
            if (!creations.containsKey(id)) nm.cancel(id);
        }
        mPostedCreations.clear();
        mPostedCreations.addAll(creations.keySet());
    }

    private Notification sessionsNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, mainWindowIntent(),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent exit = PendingIntent.getService(this, 0,
                new Intent(ACTION_EXIT, null, this, SessionService.class),
                PendingIntent.FLAG_IMMUTABLE);
        int n = mEntries.size();
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(n > 0
                        ? getResources().getQuantityString(R.plurals.sessions_running, n, n)
                        : getResources().getQuantityString(R.plurals.containers_running,
                                mRunning.size(), mRunning.size()))
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.exit), exit)
                        .build())
                .build();
    }

    private Notification creationNotification(Creation c) {
        /* The main window: its containers tab shows the progress */
        PendingIntent open = PendingIntent.getActivity(this, 2, mainWindowIntent(),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_CREATING)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(getString(R.string.creating, c.name))
                .setContentText(c.status)
                .setProgress(100, Math.max(c.percent, 0), c.percent < 0)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build();
    }

    /* TerminalSessionClient, for every session */

    @Override
    public void onTextChanged(TerminalSession changedSession) {
        for (Listener l : mListeners) l.onTextChanged(changedSession);
    }

    @Override
    public void onTitleChanged(TerminalSession changedSession) {
        notifyChanged();
    }

    @Override
    public void onSessionFinished(TerminalSession finishedSession) {
        remove(finishedSession);
    }

    @Override
    public void onCopyTextToClipboard(TerminalSession session, String text) {
        getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text));
    }

    @Override
    public void onPasteTextFromClipboard(TerminalSession session) {
        ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        if (text != null) session.getEmulator().paste(text.toString());
    }

    @Override
    public void onBell(TerminalSession session) {
        switch (new TerminalSettings(this).bell()) {
            case "vibrate":
                android.os.Vibrator v = getSystemService(android.os.Vibrator.class);
                if (v != null) {
                    v.vibrate(android.os.VibrationEffect.createPredefined(
                            android.os.VibrationEffect.EFFECT_TICK));
                }
                break;
            case "beep":
                new android.media.ToneGenerator(android.media.AudioManager.STREAM_NOTIFICATION, 60)
                        .startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120);
                break;
            default:
                break;
        }
    }

    @Override
    public void onColorsChanged(TerminalSession session) {
        for (Listener l : mListeners) l.onTextChanged(session);
    }

    @Override
    public void onTerminalCursorStateChange(boolean state) {
    }

    @Override
    public Integer getTerminalCursorStyle() {
        return new TerminalSettings(this).cursorStyle();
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
