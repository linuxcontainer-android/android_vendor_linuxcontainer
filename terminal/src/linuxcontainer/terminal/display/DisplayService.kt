// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal.display

import android.app.Service
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import android.view.Display
import android.view.WindowManager
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import linuxcontainer.ContainerState
import linuxcontainer.ILinuxContainerCallback
import linuxcontainer.ILinuxContainerService
import linuxcontainer.terminal.ContainerService
import linuxcontainer.terminal.R

/**
 * Serves the Wayland displays of the running containers, in the :display
 * process (bound by the SessionService while it runs). Its work runs one
 * thing at a time, on a dispatcher of its own.
 */
class DisplayService : Service() {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val displays = mutableSetOf<String>()
    private val desktops = mutableSetOf<String>()  // their displays for desktops
    private var service: ILinuxContainerService? = null
    private var keymap = ByteArray(0)
    private val screen = WaylandCompositor.Screen()

    private val callback = object : ILinuxContainerCallback.Stub() {
        override fun onStateChanged(name: String, state: Int) {
            scope.launch { update(name, state) }
        }

        override fun onSessionEnded(sessionId: Int, status: Int) {}
    }

    override fun onCreate() {
        super.onCreate()
        WaylandCompositor.init(this)
        /* The screen as Android has it: size, physical size, refresh, maker */
        val m = resources.displayMetrics
        val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        screen.density = m.density
        screen.width = bounds.width()
        screen.height = bounds.height()
        screen.mmWidth = (bounds.width() / m.xdpi * 25.4f).roundToInt()
        screen.mmHeight = (bounds.height() / m.ydpi * 25.4f).roundToInt()
        screen.refreshMilliHz = ((display?.refreshRate ?: 60f) * 1000).roundToInt()
        screen.make = Build.MANUFACTURER
        screen.model = Build.MODEL
        keymap = try {
            resources.openRawResource(R.raw.keymap_us).use { it.readBytes() }
        } catch (e: java.io.IOException) {
            ByteArray(0)
        }
        scope.launch { connect() }
    }

    /*
     * The container service (started by looking for it: it stays while we
     * use it). Its callback brings the displays of the containers as they
     * run; should it die, they go, and it is looked for again.
     */
    private suspend fun connect() {
        while (true) {
            val found = ContainerService.get()
            if (found == null) {
                delay(5000)
                continue
            }
            try {
                found.asBinder().linkToDeath({ scope.launch { disconnected() } }, 0)
                service = found
                found.registerCallback(callback)
                for (name in found.listContainers()) update(name, found.getState(name))
                return
            } catch (e: RemoteException) {
                Log.w(TAG, "container service", e)
                dropDisplays()
                delay(1000)
            }
        }
    }

    /* The container service gone, with its containers */
    private suspend fun disconnected() {
        dropDisplays()
        delay(1000)
        connect()
    }

    private fun dropDisplays() {
        service = null
        displays.forEach { WaylandCompositor.removeDisplay(it, false) }
        desktops.forEach { WaylandCompositor.removeDisplay(it, true) }
        displays.clear()
        desktops.clear()
    }

    private fun update(name: String, state: Int) {
        when (state) {
            ContainerState.RUNNING -> {
                val s = service ?: return
                if (name in displays || name in desktops) return
                try {
                    val fd = s.openDisplay(name)
                    if (WaylandCompositor.addDisplay(name, fd.detachFd(), keymap, screen, false)) {
                        displays.add(name)
                        Log.i(TAG, "$name: display on")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "$name: no display", e)
                }
                try {
                    val fd = s.openDesktopDisplay(name)
                    if (WaylandCompositor.addDisplay(name, fd.detachFd(), keymap, screen, true)) {
                        desktops.add(name)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "$name: no display for desktops", e)
                }
            }
            ContainerState.STOPPED, ContainerState.ERROR, ContainerState.STOPPING -> {
                if (displays.remove(name)) {
                    WaylandCompositor.removeDisplay(name, false)
                    Log.i(TAG, "$name: display off")
                }
                if (desktops.remove(name)) WaylandCompositor.removeDisplay(name, true)
            }
        }
    }

    override fun onBind(intent: Intent): IBinder = Binder()

    override fun onDestroy() {
        /* The displays go before the scope does */
        scope.launch(NonCancellable) {
            try {
                service?.unregisterCallback(callback)
            } catch (e: RemoteException) {
                // gone with it
            }
            dropDisplays()
        }
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "LinuxDisplay"
    }
}
