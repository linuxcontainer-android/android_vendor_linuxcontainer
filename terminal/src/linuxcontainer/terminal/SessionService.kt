// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ServiceInfo
import android.net.TetheringManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Binder
import android.os.IBinder
import android.os.ServiceSpecificException
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import java.io.IOException
import kotlin.math.max
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import linuxcontainer.ContainerState
import linuxcontainer.ILinuxContainerCallback
import linuxcontainer.ILinuxContainerService
import linuxcontainer.Network
import linuxcontainer.terminal.display.DisplayService

/**
 * Keeps the terminal sessions while they run, whatever happens to the windows
 * (a foreground service, with a notification while there are sessions). Each
 * session belongs to a window (its tabs); the sessions of a window that is
 * closed go to the main one. Session events go to the windows. Its state is
 * the main thread's: the work with the container service runs in coroutines.
 */
class SessionService : Service(), TerminalSessionClient {

    /** What a window hears about the sessions. Main thread. */
    interface Listener {
        fun onSessionsChanged()

        fun onTextChanged(session: TerminalSession)

        fun onSessionStartFailed(window: Int, message: String)

        /** Containers being created, or done. */
        fun onCreationsChanged()

        fun onCreationFailed(name: String, message: String)
    }

    /** A container being created: what it is doing, how far (0-100, -1 unknown). */
    class Creation(val name: String) {
        var status: String = ""
        var percent = -1
    }

    /** A session and the window whose tab it is. */
    private class Entry(val session: TerminalSession, val container: String, val user: String,
                        var window: Int) {
        /* The name the user gave the tab, or null: the title the shell sets */
        var title: String? = null
    }

    inner class LocalBinder : Binder() {
        fun getService(): SessionService = this@SessionService
    }

    private val scope = MainScope()
    private val binder: IBinder = LocalBinder()
    private val entries = mutableListOf<Entry>()
    private val listeners = mutableListOf<Listener>()
    private var nextWindow = MAIN_WINDOW + 1
    /* Sessions being opened, by window */
    private val openingCount = mutableMapOf<Int, Int>()
    /* Containers being created, in order */
    private val creations = linkedMapOf<String, Creation>()

    /* The Wayland displays of the containers live as long as the sessions */
    private val display = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {}
        override fun onServiceDisconnected(name: ComponentName) {}
    }

    /*
     * The running containers: the service stays in the foreground while any
     * runs (their programs may open windows), not only while sessions do
     */
    private val running = mutableSetOf<String>()
    private var states: ILinuxContainerService? = null
    /*
     * The running containers with a private network: Android's virtual
     * tethering serves their bridge while there is one
     */
    private val privateNetworks = mutableSetOf<String>()
    private var tethering = false

    private val stateCallback = object : ILinuxContainerCallback.Stub() {
        override fun onStateChanged(name: String, state: Int) {
            scope.launch {
                val changed = if (state == ContainerState.RUNNING) running.add(name)
                              else running.remove(name)
                if (changed) updateForeground()
                updateNetwork(name, state == ContainerState.RUNNING)
            }
        }

        override fun onSessionEnded(sessionId: Int, status: Int) {}
    }

    override fun onCreate() {
        super.onCreate()
        bindService(Intent(this, DisplayService::class.java), display,
                BIND_AUTO_CREATE or BIND_IMPORTANT)
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                val service = ContainerService.get() ?: return@withContext null
                try {
                    service.registerCallback(stateCallback)
                    service to service.listContainers()
                        .filter { service.getState(it) == ContainerState.RUNNING }
                } catch (e: android.os.RemoteException) {
                    Log.w(TAG, "container states", e)
                    null
                }
            } ?: return@launch
            states = found.first
            running.addAll(found.second)
            updateForeground()
            for (name in found.second) updateNetwork(name, true)
        }
    }

    /* A container started or stopped: the tethering of the private networks follows */
    private suspend fun updateNetwork(name: String, up: Boolean) {
        if (up) {
            val service = states ?: return
            val network = withContext(Dispatchers.IO) {
                try {
                    service.getConfig(name).network
                } catch (e: Exception) {
                    null
                }
            }
            if (network == Network.PRIVATE) privateNetworks.add(name)
        } else {
            privateNetworks.remove(name)
        }
        setTethering(privateNetworks.isNotEmpty())
    }

    /*
     * Virtual tethering on the bridge of the containers (linuxcontainerd names
     * it as the tethering expects): addresses, DHCP, DNS and NAT by Android
     */
    private fun setTethering(on: Boolean) {
        if (on == tethering) return
        val tm = getSystemService(TetheringManager::class.java) ?: return
        tethering = on
        if (!on) {
            tm.stopTethering(TetheringManager.TETHERING_VIRTUAL)
            Log.i(TAG, "private networks: tethering off")
            return
        }
        val request = TetheringManager.TetheringRequest.Builder(TetheringManager.TETHERING_VIRTUAL)
            .build()
        tm.startTethering(request, mainExecutor, object : TetheringManager.StartTetheringCallback {
            override fun onTetheringStarted() {
                Log.i(TAG, "private networks: tethering on")
            }

            override fun onTetheringFailed(error: Int) {
                Log.w(TAG, "private networks: tethering failed, error $error")
                tethering = false
            }
        })
    }

    override fun onDestroy() {
        setTethering(false)
        scope.cancel()
        states?.let { service ->
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    service.unregisterCallback(stateCallback)
                } catch (e: android.os.RemoteException) {
                    // gone with it
                }
            }
        }
        unbindService(display)
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_EXIT) {
            entries.toList().forEach { it.session.finishIfRunning() }
            entries.clear()
            notifyChanged()
            /* Exit: the containers go too, or the service would stay for them */
            val toStop = running.toList()
            val service = states
            if (service != null && toStop.isNotEmpty()) {
                CoroutineScope(Dispatchers.IO).launch {
                    for (name in toStop) {
                        try {
                            service.stop(name)
                        } catch (e: Exception) {
                            Log.w(TAG, "stop $name", e)
                        }
                    }
                }
            }
            updateForeground()
        }
        return START_NOT_STICKY
    }

    fun addListener(l: Listener) {
        listeners.add(l)
    }

    fun removeListener(l: Listener) {
        listeners.remove(l)
    }

    fun newWindowId(): Int = nextWindow++

    /** The sessions (tabs) of a window, in order. */
    fun sessionsOf(window: Int): List<TerminalSession> =
        entries.filter { it.window == window }.map { it.session }

    /** A window closed for good: its tabs go to the main window. */
    fun windowClosed(window: Int) {
        if (window == MAIN_WINDOW) return
        entries.filter { it.window == window }.forEach { it.window = MAIN_WINDOW }
        notifyChanged()
    }

    /** The containers being created. */
    fun creations(): List<Creation> = creations.values.toList()

    /**
     * Creates a container from an image, in the background: its progress in
     * the notification and to the listeners; once done, a tab of the main
     * window sets it up (sudo, the user) and a notification says it is ready.
     */
    /** A user of a new container: its password none if empty. */
    class NewUser(val name: String, val password: String, val admin: Boolean)

    /**
     * The settings of a new container, made once it is created: its init,
     * network, users, the password of root (none if empty), and the user its
     * sessions log in as (null: they start with a login prompt).
     */
    class Setup(val imageInit: Boolean, val network: Byte, val users: List<NewUser>,
                val rootPassword: String, val autoLogin: String?)

    fun createContainer(image: LxcImages.Image, name: String, sizeBytes: Long, setup: Setup) {
        if (name in creations) return
        Distributions.remember(this, name, image.distribution)
        val creation = Creation(name).apply { status = getString(R.string.downloading_short) }
        creations[name] = creation
        creationsChanged()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val service = ContainerService.on()
                        ?: throw IOException(getString(R.string.containers_off))
                    ContainerCreator.create(service, cacheDir, image, name, sizeBytes,
                        object : ContainerCreator.Progress {
                            override fun onDownloading(percent: Int) = progress(creation,
                                    getString(R.string.downloading, max(percent, 0)), percent)

                            override fun onUnpacking(mb: Long) = progress(creation,
                                    if (mb == 0L) getString(R.string.unpacking)
                                    else getString(R.string.unpacking_mb, mb), -1)
                        })
                }
                progress(creation, getString(R.string.configuring), -1)
                val warnings = withContext(Dispatchers.IO) { configure(name, setup) }
                creations.remove(name)
                creationsChanged()
                notifyCreated(name, null, warnings)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "create $name", e)
                val message = e.message ?: e.toString()
                creations.remove(name)
                creationsChanged()
                notifyCreated(name, message)
                listeners.toList().forEach { it.onCreationFailed(name, message) }
            }
        }
    }

    /* From the creating thread: shown on the main one */
    private fun progress(creation: Creation, status: String, percent: Int) {
        scope.launch {
            /* The notification is updated when something shows: not for every block */
            if (status == creation.status && percent == creation.percent) return@launch
            creation.status = status
            creation.percent = percent
            creationsChanged()
        }
    }

    private fun creationsChanged() {
        updateForeground()
        listeners.toList().forEach { it.onCreationsChanged() }
    }

    /* Done (message null) or failed: a notification that stays */
    private fun notifyCreated(name: String, message: String?, warnings: List<String> = emptyList()) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CREATED,
                getString(R.string.channel_created), NotificationManager.IMPORTANCE_DEFAULT))
        val b = Notification.Builder(this, CHANNEL_CREATED)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setAutoCancel(true)
        if (message == null) {
            val text = if (warnings.isEmpty()) getString(R.string.created_text)
                       else warnings.joinToString("\n")
            b.setContentTitle(getString(R.string.created_title, name))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(PendingIntent.getActivity(this, 1, mainWindowIntent(),
                        PendingIntent.FLAG_IMMUTABLE))
        } else {
            b.setContentTitle(getString(R.string.create_failed, name))
                .setContentText(message)
                .setStyle(Notification.BigTextStyle().bigText(message))
        }
        nm.notify(name, NOTIFICATION_CREATED, b.build())
    }

    /* As the launcher does: brings the main window back, or opens it */
    private fun mainWindowIntent() =
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(this, TerminalActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

    /*
     * A new container set up as asked, in the background: its settings, then
     * its users (the container runs for that, and stops again). What did not
     * work is said in the notification.
     */
    private fun configure(name: String, setup: Setup): List<String> {
        val warnings = mutableListOf<String>()
        val service = ContainerService.on() ?: return listOf(getString(R.string.containers_off))
        val settings = TerminalSettings(this)
        try {
            val config = service.getConfig(name)
            config.imageInit = setup.imageInit
            config.network = setup.network
            service.setConfig(name, config)
        } catch (e: Exception) {
            warnings += e.message ?: e.toString()
        }
        settings.setAskLogin(name, setup.autoLogin == null)
        settings.setUser(name, setup.autoLogin)
        if (setup.users.isEmpty() && setup.rootPassword.isEmpty()) return warnings
        val running = service.getState(name) == ContainerState.RUNNING
        try {
            for (u in setup.users) {
                try {
                    ContainerUsers.running(service, name).addUser(name, u.name, u.password, false)
                } catch (e: ServiceSpecificException) {
                    warnings += getString(R.string.user_not_created, u.name, e.message)
                    continue
                }
                if (u.admin) {
                    try {
                        service.setUserAdmin(name, u.name, true)
                    } catch (e: ServiceSpecificException) {
                        warnings += getString(R.string.user_not_admin, u.name, e.message)
                    }
                }
            }
            if (setup.rootPassword.isNotEmpty()) {
                ContainerUsers.running(service, name).setUserPassword(name, "root", setup.rootPassword)
            }
        } catch (e: Exception) {
            Log.w(TAG, "set up $name", e)
            warnings += e.message ?: e.toString()
        } finally {
            if (!running) {
                try {
                    service.stop(name)
                } catch (e: Exception) {
                    // stopped or gone
                }
            }
        }
        return warnings
    }

    /** Whether sessions are being opened for a window. */
    fun opening(window: Int): Boolean = (openingCount[window] ?: 0) > 0

    private fun opened(window: Int) {
        openingCount[window] = (openingCount[window] ?: 0) - 1
    }

    private fun entryOf(session: TerminalSession) = entries.find { it.session === session }

    /** The name the user gave a tab, or null. */
    fun titleOf(session: TerminalSession): String? = entryOf(session)?.title

    /** Names a tab (null or empty: the title the shell sets again). */
    fun rename(session: TerminalSession, title: String?) {
        val e = entryOf(session) ?: return
        e.title = title?.takeIf { it.isNotEmpty() }
        notifyChanged()
    }

    /** Moves a tab to another window. */
    fun move(session: TerminalSession, window: Int) {
        val e = entryOf(session) ?: return
        e.window = window
        notifyChanged()
    }

    /** The container of a session, or null. */
    fun containerOf(session: TerminalSession): String? = entryOf(session)?.container

    /** The Linux user of a session (null: it started with a login prompt). */
    fun userOf(session: TerminalSession): String? = entryOf(session)?.user?.ifEmpty { null }

    /**
     * Opens a new session for WINDOW on CONTAINER, starting it if needed, for
     * USER (null: the usual one), running COMMAND (null: a login shell).
     */
    /*
     * USER: as that user; null, as the settings of the container say (its
     * automatic login, or a login prompt). LOGIN: a login prompt whatever they say.
     */
    fun openSession(window: Int, container: String?, user: String?, command: String?,
                    login: Boolean = false) {
        openingCount[window] = (openingCount[window] ?: 0) + 1
        scope.launch {
            val settings = TerminalSettings(this@SessionService)
            val opened = try {
                withContext(Dispatchers.IO) {
                    val service = ContainerService.on()
                        ?: return@withContext Result.failure<Pair<linuxcontainer.TerminalSession, String>>(
                                IOException(getString(R.string.containers_off)))
                    if (container == null || container !in service.listContainers()) {
                        return@withContext Result.failure(
                                IOException(getString(R.string.no_container)))
                    }
                    if (service.getState(container) != ContainerState.RUNNING) {
                        service.start(container)
                    }
                    val who = user ?: settings.user(container)
                    /* With a login, as on a console: login (as root) asks the user and its password */
                    val prompt = command == null &&
                        (login || (user == null && settings.askLogin(container)))
                    Result.success(service.openTerminal(container,
                            if (prompt) "root" else who, if (prompt) "exec login" else command,
                            80, 24) to (if (prompt) "" else who))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "openSession", e)
                Result.failure(IOException(getString(R.string.error, e.message)))
            }
            opened(window)
            opened.onSuccess { (ts, who) ->
                val name = container!!
                val s = TerminalSession(ContainerPty(ts.pty), settings.scrollback(),
                        this@SessionService)
                s.mSessionName = name
                entries.add(Entry(s, name, who, window))
                LauncherShortcuts.used(this@SessionService, name)
                updateForeground()
                notifyChanged()
            }.onFailure { e ->
                val message = e.message ?: e.toString()
                listeners.toList().forEach { it.onSessionStartFailed(window, message) }
            }
        }
    }

    /** Ends a session (closing its tab): hangs up its terminal. */
    fun closeSession(session: TerminalSession) {
        session.finishIfRunning()
        remove(session)
    }

    private fun remove(session: TerminalSession) {
        entries.removeAll { it.session === session }
        updateForeground()
        notifyChanged()
    }

    private fun notifyChanged() {
        listeners.toList().forEach { it.onSessionsChanged() }
    }

    /*
     * Notifications: one for the sessions (it stays while there are some,
     * to get back to them or end them all) and one for each container being
     * created (its progress, until it is done): separate, they may be there
     * at the same time. The service is in the foreground on one of them.
     */
    private val postedCreations = mutableSetOf<Int>()

    private fun updateForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL,
                getString(R.string.channel_sessions), NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CREATING,
                getString(R.string.channel_creating), NotificationManager.IMPORTANCE_LOW))

        val sessions = if (entries.isEmpty() && running.isEmpty()) null else sessionsNotification()
        val creationNotifications = creations.values
            .associate { creationId(it.name) to creationNotification(it) }

        if (sessions == null && creationNotifications.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            postedCreations.forEach { nm.cancel(it) }
            postedCreations.clear()
            stopSelf()
            return
        }
        val foregroundId = if (sessions != null) NOTIFICATION_ID
                           else creationNotifications.keys.first()
        startForegroundService(Intent(this, SessionService::class.java))
        startForeground(foregroundId, sessions ?: creationNotifications.getValue(foregroundId),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        if (sessions == null) nm.cancel(NOTIFICATION_ID)
        creationNotifications.forEach { (id, n) -> if (id != foregroundId) nm.notify(id, n) }
        /* Creations done: their progress goes */
        postedCreations.filter { it !in creationNotifications }.forEach { nm.cancel(it) }
        postedCreations.clear()
        postedCreations.addAll(creationNotifications.keys)
    }

    private fun sessionsNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, mainWindowIntent(),
                PendingIntent.FLAG_IMMUTABLE)
        val exit = PendingIntent.getService(this, 0,
                Intent(ACTION_EXIT, null, this, SessionService::class.java),
                PendingIntent.FLAG_IMMUTABLE)
        val n = entries.size
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(if (n > 0) resources.getQuantityString(R.plurals.sessions_running, n, n)
                             else resources.getQuantityString(R.plurals.containers_running,
                                     running.size, running.size))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.exit), exit).build())
            .build()
    }

    /* The main window: its containers tab shows the progress */
    private fun creationNotification(c: Creation): Notification =
        Notification.Builder(this, CHANNEL_CREATING)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.creating, c.name))
            .setContentText(c.status)
            .setProgress(100, max(c.percent, 0), c.percent < 0)
            .setContentIntent(PendingIntent.getActivity(this, 2, mainWindowIntent(),
                    PendingIntent.FLAG_IMMUTABLE))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()

    /* TerminalSessionClient, for every session */

    override fun onTextChanged(changedSession: TerminalSession) {
        listeners.toList().forEach { it.onTextChanged(changedSession) }
    }

    override fun onTitleChanged(changedSession: TerminalSession) = notifyChanged()

    override fun onSessionFinished(finishedSession: TerminalSession) = remove(finishedSession)

    override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        if (clip == null || clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(this) ?: return
        session?.emulator?.paste(text.toString())
    }

    /* A bell never takes the terminal down: without its sound or vibration, nothing */
    override fun onBell(session: TerminalSession) {
        try {
            when (TerminalSettings(this).bell()) {
                "vibrate" -> getSystemService(Vibrator::class.java)
                    ?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
                "beep" -> ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).apply {
                    startTone(ToneGenerator.TONE_PROP_BEEP, 120)
                    /* Its native resources go once the tone is over */
                    android.os.Handler(mainLooper).postDelayed({ release() }, 200)
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "bell", e)
        }
    }

    override fun onColorsChanged(session: TerminalSession) {
        listeners.toList().forEach { it.onTextChanged(session) }
    }

    override fun onTerminalCursorStateChange(state: Boolean) {}

    override fun getTerminalCursorStyle(): Int = TerminalSettings(this).cursorStyle()

    override fun logError(tag: String, message: String) { Log.e(tag, message) }
    override fun logWarn(tag: String, message: String) { Log.w(tag, message) }
    override fun logInfo(tag: String, message: String) { Log.i(tag, message) }
    override fun logDebug(tag: String, message: String) { Log.d(tag, message) }
    override fun logVerbose(tag: String, message: String) { Log.v(tag, message) }

    override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {
        Log.e(tag, message, e)
    }

    override fun logStackTrace(tag: String, e: Exception) { Log.e(tag, "", e) }

    companion object {
        private const val TAG = "LinuxTerminal"
        private const val CHANNEL = "sessions"
        private const val CHANNEL_CREATED = "created"
        private const val CHANNEL_CREATING = "creating"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_CREATED = 2
        const val ACTION_EXIT = "linuxcontainer.terminal.EXIT"
        const val MAIN_WINDOW = 0

        private fun creationId(name: String) = 1000 + (name.hashCode() and 0x7fff)
    }
}
