// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.os.IBinder
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import linuxcontainer.ILinuxContainerService

/**
 * The container service: a lazy service, which servicemanager has init start
 * when it is looked for. Never on the main thread: it may take a moment.
 */
object ContainerService {
    private const val TAG = "LinuxContainerService"
    const val NAME = "linuxcontainer"

    /*
     * Only waitForService starts a lazy service: the getService of Java is a
     * checkService. It waits as long as it takes: on a thread of its own, one
     * wait at a time, which callers give up on after a while.
     */
    private val waiter: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ContainerService").apply { isDaemon = true }
    }
    private var wait: Future<IBinder?>? = null

    /** The service, started if needed; null if it does not come (not on the device) */
    @JvmStatic
    fun get(): ILinuxContainerService? {
        var binder: IBinder? = ServiceManager.checkService(NAME)
        if (binder == null) {
            val pending = synchronized(this) {
                wait ?: waiter.submit<IBinder?> { ServiceManager.waitForService(NAME) }
                    .also { wait = it }
            }
            binder = try {
                pending.get(5, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                Log.w(TAG, "not there")
                return null
            } catch (e: Exception) {
                Log.w(TAG, "waitForService", e)
                null
            }
            synchronized(this) { if (wait === pending) wait = null }
        }
        return binder?.let { ILinuxContainerService.Stub.asInterface(it) }
    }

    /** The service with the containers on; null if they are off (or it does not come) */
    @JvmStatic
    fun on(): ILinuxContainerService? {
        val service = get() ?: return null
        return try {
            if (service.isEnabled) service else null
        } catch (e: RemoteException) {
            null
        }
    }
}
