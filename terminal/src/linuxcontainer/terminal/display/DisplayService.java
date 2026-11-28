// SPDX-License-Identifier: Apache-2.0

package linuxcontainer.terminal.display;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import linuxcontainer.ContainerState;
import linuxcontainer.ILinuxContainerCallback;
import linuxcontainer.ILinuxContainerService;
import linuxcontainer.terminal.R;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * Serves the Wayland displays of the running containers, in the :display
 * process (bound by the SessionService while it runs).
 */
public class DisplayService extends Service {
    private static final String TAG = "LinuxDisplay";

    private final java.util.concurrent.ScheduledExecutorService mWorker =
            Executors.newSingleThreadScheduledExecutor();
    private final Set<String> mDisplays = new HashSet<>();
    private ILinuxContainerService mService;
    private byte[] mKeymap;
    private final WaylandCompositor.Screen mScreen = new WaylandCompositor.Screen();

    private final ILinuxContainerCallback mCallback = new ILinuxContainerCallback.Stub() {
        @Override
        public void onStateChanged(String name, int state) {
            mWorker.execute(() -> update(name, state));
        }

        @Override
        public void onSessionEnded(int sessionId, int status) {
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        WaylandCompositor.init(this);
        /* The screen as Android has it: size, physical size, refresh, maker */
        android.util.DisplayMetrics m = getResources().getDisplayMetrics();
        android.graphics.Rect bounds = getSystemService(android.view.WindowManager.class)
                .getMaximumWindowMetrics().getBounds();
        android.view.Display display = getSystemService(android.hardware.display.DisplayManager.class)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY);
        mScreen.density = m.density;
        mScreen.width = bounds.width();
        mScreen.height = bounds.height();
        mScreen.mmWidth = Math.round(bounds.width() / m.xdpi * 25.4f);
        mScreen.mmHeight = Math.round(bounds.height() / m.ydpi * 25.4f);
        mScreen.refreshMilliHz = Math.round((display != null ? display.getRefreshRate() : 60f) * 1000);
        mScreen.make = android.os.Build.MANUFACTURER;
        mScreen.model = android.os.Build.MODEL;
        try (InputStream in = getResources().openRawResource(R.raw.keymap_us)) {
            mKeymap = in.readAllBytes();
        } catch (IOException e) {
            mKeymap = new byte[0];
        }
        mWorker.execute(this::connect);
    }

    /*
     * On the worker: the container service (started by looking for it: it
     * stays while we use it). Its callback brings the displays of the
     * containers as they run; should it die, they go, and it is looked for
     * again.
     */
    private void connect() {
        if (mWorker.isShutdown()) return;
        ILinuxContainerService service = linuxcontainer.terminal.ContainerService.get();
        if (service == null) {
            mWorker.schedule(this::connect, 5, java.util.concurrent.TimeUnit.SECONDS);
            return;
        }
        try {
            service.asBinder().linkToDeath(() -> mWorker.execute(this::disconnected), 0);
            mService = service;
            mService.registerCallback(mCallback);
            for (String name : mService.listContainers()) {
                update(name, mService.getState(name));
            }
        } catch (RemoteException e) {
            Log.w(TAG, "container service", e);
            disconnected();
        }
    }

    /* On the worker: the container service gone, with its containers */
    private void disconnected() {
        mService = null;
        for (String name : mDisplays) WaylandCompositor.removeDisplay(name);
        mDisplays.clear();
        try {
            mWorker.schedule(this::connect, 1, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // the service is being destroyed
        }
    }

    /* On the worker */
    private void update(String name, int state) {
        if (state == ContainerState.RUNNING) {
            if (mDisplays.contains(name) || mService == null) return;
            try {
                ParcelFileDescriptor fd = mService.openDisplay(name);
                if (WaylandCompositor.addDisplay(name, fd.detachFd(), mKeymap, mScreen)) {
                    mDisplays.add(name);
                    Log.i(TAG, name + ": display on");
                }
            } catch (RemoteException | RuntimeException e) {
                Log.w(TAG, name + ": no display", e);
            }
        } else if (state == ContainerState.STOPPED || state == ContainerState.ERROR
                || state == ContainerState.STOPPING) {
            if (mDisplays.remove(name)) {
                WaylandCompositor.removeDisplay(name);
                Log.i(TAG, name + ": display off");
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new Binder();
    }

    @Override
    public void onDestroy() {
        mWorker.execute(() -> {
            try {
                if (mService != null) mService.unregisterCallback(mCallback);
            } catch (RemoteException e) {
                // gone with it
            }
            for (String name : mDisplays) WaylandCompositor.removeDisplay(name);
            mDisplays.clear();
        });
        mWorker.shutdown();
        super.onDestroy();
    }
}
