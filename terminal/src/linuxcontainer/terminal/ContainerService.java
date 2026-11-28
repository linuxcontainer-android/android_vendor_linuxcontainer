// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal;

import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import linuxcontainer.ILinuxContainerService;

/**
 * The container service: a lazy service, which servicemanager has init start
 * when it is looked for. Never on the main thread: it may take a moment.
 */
public final class ContainerService {
    private static final String TAG = "LinuxContainerService";
    public static final String NAME = "linuxcontainer";

    /*
     * Only waitForService starts a lazy service: the getService of Java is a
     * checkService. It waits as long as it takes: on a thread of its own, one
     * wait at a time, which callers give up on after a while.
     */
    private static final ExecutorService sWaiter = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ContainerService");
        t.setDaemon(true);
        return t;
    });
    private static Future<IBinder> sWait;

    private ContainerService() {
    }

    /** The service, started if needed; null if it does not come (not on the device) */
    public static ILinuxContainerService get() {
        IBinder binder = ServiceManager.checkService(NAME);
        if (binder == null) {
            Future<IBinder> wait;
            synchronized (ContainerService.class) {
                if (sWait == null) sWait = sWaiter.submit(() -> ServiceManager.waitForService(NAME));
                wait = sWait;
            }
            try {
                binder = wait.get(5, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                Log.w(TAG, "not there");
                return null;
            } catch (Exception e) {
                Log.w(TAG, "waitForService", e);
            }
            synchronized (ContainerService.class) {
                if (sWait == wait) sWait = null;
            }
        }
        return binder != null ? ILinuxContainerService.Stub.asInterface(binder) : null;
    }

    /** The service with the containers on; null if they are off (or it does not come) */
    public static ILinuxContainerService on() {
        ILinuxContainerService service = get();
        try {
            return service != null && service.isEnabled() ? service : null;
        } catch (RemoteException e) {
            return null;
        }
    }
}
