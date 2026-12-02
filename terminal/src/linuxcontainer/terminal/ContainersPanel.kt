// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Intent
import android.content.res.ColorStateList
import android.text.format.Formatter
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputLayout
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import linuxcontainer.ContainerConfig
import linuxcontainer.ContainerState
import linuxcontainer.ILinuxContainerCallback
import linuxcontainer.ILinuxContainerService

/**
 * The containers, the first tab of every terminal window (it cannot be
 * closed): a card each, with its state and its actions (open a terminal on
 * it, start or stop it, its settings, delete it), and a new one from an image
 * of linuxcontainers.org. A container being created shows its progress in its
 * card (and in a notification: the creation runs in SessionService).
 */
class ContainersPanel(private val activity: AppCompatActivity, private val host: Host) {

    /** The window the panel is in. */
    interface Host {
        /** The sessions service, or null until bound. */
        fun sessions(): SessionService?

        /** A tab of this window on a container. */
        fun openTerminal(container: String)

        /** A tab of this window on a container, as one of its users (null: with a login prompt). */
        fun openTerminalAs(container: String, user: String?)

        /** A tab of this window running COMMAND, a desktop, in the container: it shows in a window. */
        fun openDesktop(container: String, command: String)
    }

    /** A row: a container, or one being created (creation set). */
    private class Item(val name: String, val distribution: String?) {
        var state = ContainerState.STOPPED
        var used = -1L
        var size = -1L
        var creation: SessionService.Creation? = null
    }

    /* Its work, on the main thread unless it says otherwise: gone with the panel */
    private val scope = MainScope()
    private val root: View = LayoutInflater.from(activity).inflate(R.layout.containers_panel, null)
    private var containers: ILinuxContainerService? = null
    private var items: List<Item> = emptyList()
    private val adapter = Adapter()
    private val empty: TextView = root.findViewById(R.id.empty)
    private val create: View = root.findViewById(R.id.create)
    private val turnOn: View = root.findViewById(R.id.turn_on)

    private val callback = object : ILinuxContainerCallback.Stub() {
        override fun onStateChanged(name: String, state: Int) {
            activity.runOnUiThread { refresh() }
        }

        override fun onSessionEnded(sessionId: Int, status: Int) {}
    }

    init {
        root.findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = this@ContainersPanel.adapter
        }
        create.setOnClickListener {
            activity.startActivity(Intent(activity, NewContainerActivity::class.java))
        }
        turnOn.setOnClickListener { turnOn() }
        create.visibility = View.GONE

        background {
            val (service, enabled) = withContext(Dispatchers.IO) {
                val service = ContainerService.get()
                var on = false
                try {
                    if (service != null) {
                        service.registerCallback(callback)
                        on = service.isEnabled
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "container service", e)
                }
                service to on
            }
            containers = service
            when {
                service == null -> {
                    empty.setText(R.string.containers_unavailable)
                    empty.visibility = View.VISIBLE
                }
                !enabled -> showOff()
                else -> {
                    create.visibility = View.VISIBLE
                    refresh()
                }
            }
        }
    }

    /* The containers off: say so, and offer to turn them on */
    private fun showOff() {
        empty.setText(R.string.containers_off)
        empty.visibility = View.VISIBLE
        create.visibility = View.GONE
        turnOn.visibility = View.VISIBLE
        turnOn.isEnabled = true
    }

    /* On: the setting of the service; then the list */
    private fun turnOn() {
        val service = containers ?: return
        turnOn.isEnabled = false
        background {
            val error = withContext(Dispatchers.IO) {
                try {
                    service.setEnabled(true)
                    null
                } catch (e: Exception) {
                    Log.w(TAG, "setEnabled", e)
                    e.message ?: e.toString()
                }
            }
            if (error != null) {
                /* Say why: a firmware with an older policy, for one */
                showOff()
                empty.text = error
                return@background
            }
            turnOn.visibility = View.GONE
            create.visibility = View.VISIBLE
            empty.visibility = View.GONE
            refresh()
        }
    }

    fun view(): View = root

    fun destroy() {
        scope.cancel()
        val service = containers ?: return
        /* Not in the scope just cancelled */
        CoroutineScope(Dispatchers.IO).launch {
            try {
                service.unregisterCallback(callback)
            } catch (e: Exception) {
                Log.w(TAG, "unregisterCallback", e)
            }
        }
    }

    /*
     * The containers and their states (off the main thread), with the
     * creations; or that they are off (turned off, or on, from the settings
     * meanwhile)
     */
    fun refresh() {
        val service = containers ?: return
        background {
            val listed = withContext(Dispatchers.IO) {
                if (!service.isEnabled) return@withContext null
                val names = service.listContainers().sorted()
                LauncherShortcuts.containersChanged(activity, names)
                names.map { name ->
                    Item(name, Distributions.of(activity, name)).apply {
                        state = service.getState(name)
                        try {
                            val usage = service.getDiskUsage(name)
                            used = usage.usedBytes
                            size = usage.sizeBytes
                        } catch (e: Exception) {
                            Log.w(TAG, "getDiskUsage $name", e)
                        }
                    }
                }.toMutableList()
            }
            if (listed == null) {
                items = emptyList()
                adapter.notifyDataSetChanged()
                showOff()
                return@background
            }
            turnOn.visibility = View.GONE
            create.visibility = View.VISIBLE
            host.sessions()?.creations()?.forEach { c ->
                val item = listed.find { it.name == c.name }
                    ?: Item(c.name, Distributions.of(activity, c.name)).also { listed.add(it) }
                item.creation = c
            }
            items = listed
            adapter.notifyDataSetChanged()
            empty.setText(R.string.no_container)
            empty.visibility = if (listed.isEmpty()) View.VISIBLE else View.GONE
            refreshDesktops(service, listed)
        }
    }

    /*
     * The desktop sessions of the running containers, listed once each time
     * they run (their files are read only then), kept for when they do not
     */
    private val desktopsListed = mutableSetOf<String>()

    private fun refreshDesktops(service: ILinuxContainerService, listed: List<Item>) {
        desktopsListed.retainAll(listed.filter { it.state == ContainerState.RUNNING }.map { it.name }.toSet())
        val settings = TerminalSettings(activity)
        val toList = listed.filter { it.state == ContainerState.RUNNING && it.name !in desktopsListed }
        if (toList.isEmpty()) return
        toList.forEach { desktopsListed += it.name }
        background {
            withContext(Dispatchers.IO) {
                toList.forEach {
                    try {
                        DesktopSessions.refresh(activity, service, it.name, settings.user(it.name))
                    } catch (e: Exception) {
                        Log.w(TAG, "desktops of ${it.name}", e)
                    }
                }
            }
            adapter.notifyDataSetChanged()
        }
    }

    /* A desktop to run: unknown (never listed) is tried; known, it needs one, or a command set */
    private fun hasDesktop(name: String): Boolean =
        TerminalSettings(activity).desktopCommand(name).isNotEmpty() ||
            DesktopSessions.cached(activity, name)?.isNotEmpty() ?: true

    /* From the window (it listens to SessionService) */

    fun onCreationsChanged() = refresh()

    fun onCreationFailed(name: String, message: String) {
        Snackbar.make(root, activity.getString(R.string.create_failed, name) + ": " + message,
                Snackbar.LENGTH_LONG).show()
    }

    /* Actions */

    private fun startStop(item: Item) {
        val service = containers ?: return
        val running = item.state == ContainerState.RUNNING
        background {
            withContext(Dispatchers.IO) {
                if (running) service.stop(item.name) else service.start(item.name)
            }
        }
    }

    private fun confirmDelete(item: Item) {
        val service = containers ?: return
        MaterialAlertDialogBuilder(activity)
            .setIcon(R.drawable.ic_delete)
            .setTitle(activity.getString(R.string.delete_title, item.name))
            .setMessage(R.string.delete_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                background {
                    withContext(Dispatchers.IO) {
                        if (item.state == ContainerState.RUNNING) service.stop(item.name)
                        service.deleteContainer(item.name)
                        Distributions.forget(activity, item.name)
                        DesktopSessions.forget(activity, item.name)
                    }
                    refresh()
                }
            }
            .show()
    }

    /*
     * The desktop of a container in a window: its command as set, or the first
     * Wayland session installed in it (the container started to look)
     */
    private fun openDesktop(item: Item) {
        val service = containers ?: return
        val settings = TerminalSettings(activity)
        background {
            val command = settings.desktopCommand(item.name).ifEmpty {
                withContext(Dispatchers.IO) {
                    if (service.getState(item.name) != ContainerState.RUNNING) service.start(item.name)
                    DesktopSessions.refresh(activity, service, item.name, settings.user(item.name))
                        .firstOrNull()?.command.orEmpty()
                }
            }
            if (command.isEmpty()) {
                Snackbar.make(root, activity.getString(R.string.desktop_none, item.name),
                        Snackbar.LENGTH_LONG).show()
                adapter.notifyDataSetChanged()
            } else {
                host.openDesktop(item.name, command)
            }
        }
    }

    /* The desktop sessions of a container in a menu, to run one */
    private fun chooseDesktop(item: Item, anchor: View) {
        val service = containers ?: return
        val settings = TerminalSettings(activity)
        background {
            val sessions = withContext(Dispatchers.IO) {
                if (service.getState(item.name) != ContainerState.RUNNING) service.start(item.name)
                DesktopSessions.refresh(activity, service, item.name, settings.user(item.name))
            }
            if (sessions.isEmpty()) {
                Snackbar.make(root, activity.getString(R.string.desktop_none, item.name),
                        Snackbar.LENGTH_LONG).show()
                adapter.notifyDataSetChanged()
                return@background
            }
            val menu = android.widget.PopupMenu(activity, anchor)
            sessions.forEachIndexed { i, d -> menu.menu.add(0, i, i, d.name) }
            menu.setOnMenuItemClickListener {
                host.openDesktop(item.name, sessions[it.itemId].command)
                true
            }
            menu.show()
        }
    }

    /* The state, or what is being done to it */
    private fun summary(item: Item): String = when {
        item.creation != null -> item.creation!!.status
        else -> activity.getString(when (item.state) {
            ContainerState.RUNNING -> R.string.state_running
            ContainerState.STARTING -> R.string.state_starting
            ContainerState.STOPPING -> R.string.state_stopping
            ContainerState.ERROR -> R.string.state_error
            else -> R.string.state_stopped
        })
    }

    /* The color of the dot of a state */
    private fun stateColor(item: Item): Int = when {
        item.creation != null -> BUSY
        else -> when (item.state) {
            ContainerState.RUNNING -> 0xFF43A047.toInt()
            ContainerState.STARTING, ContainerState.STOPPING -> BUSY
            ContainerState.ERROR -> 0xFFE53935.toInt()
            else -> 0xFF9E9E9E.toInt()
        }
    }

    /*
     * Work of the panel: on the main thread (withContext for the rest), gone
     * with it; a failure shows as a snackbar
     */
    private fun background(block: suspend CoroutineScope.() -> Unit): Job = scope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "containers", e)
            Snackbar.make(root, e.message ?: e.toString(), Snackbar.LENGTH_LONG).show()
        }
    }

    /* The cards */

    private class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val avatar: TextView = v.findViewById(R.id.avatar)
        val name: TextView = v.findViewById(R.id.name)
        val state: TextView = v.findViewById(R.id.state)
        val stateDot: ImageView = v.findViewById(R.id.state_dot)
        val progress: LinearProgressIndicator = v.findViewById(R.id.progress)
        val usageRow: View = v.findViewById(R.id.usage_row)
        val usage: LinearProgressIndicator = v.findViewById(R.id.usage)
        val usageText: TextView = v.findViewById(R.id.usage_text)
        val actions: View = v.findViewById(R.id.actions)
        val open: MaterialButton = v.findViewById(R.id.open)
        val startStop: MaterialButton = v.findViewById(R.id.start_stop)
        val settings: MaterialButton = v.findViewById(R.id.settings)
        val desktop: MaterialButton = v.findViewById(R.id.desktop)
        val delete: MaterialButton = v.findViewById(R.id.delete)
    }

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context)
                .inflate(R.layout.container_item, parent, false))

        override fun onBindViewHolder(h: Holder, position: Int) {
            val item = items[position]
            h.name.text = item.name
            h.state.text = summary(item)
            h.stateDot.imageTintList = ColorStateList.valueOf(stateColor(item))
            /* The initial of the distribution, in its color */
            val d = item.distribution
            h.avatar.text = (if (d != null) Distributions.name(d) else item.name)
                .substring(0, 1).uppercase(Locale.ROOT)
            h.avatar.backgroundTintList = ColorStateList.valueOf(Distributions.color(d))
            h.avatar.contentDescription = d?.let { Distributions.name(it) }
            val creation = item.creation
            val busyWith = creation != null
            h.progress.visibility = if (busyWith) View.VISIBLE else View.GONE
            if (creation != null) {
                h.progress.isIndeterminate = creation.percent < 0
                if (creation.percent >= 0) h.progress.progress = creation.percent
            }
            h.actions.visibility = if (busyWith) View.GONE else View.VISIBLE
            val known = !busyWith && item.used >= 0 && item.size > 0
            h.usageRow.visibility = if (known) View.VISIBLE else View.GONE
            if (known) {
                h.usage.progress = min(1000L, item.used * 1000 / item.size).toInt()
                h.usageText.text = activity.getString(R.string.usage_of,
                        Formatter.formatShortFileSize(activity, item.used),
                        Formatter.formatShortFileSize(activity, item.size))
            }
            val running = item.state == ContainerState.RUNNING
            val busy = item.state == ContainerState.STARTING || item.state == ContainerState.STOPPING
            h.startStop.setIconResource(if (running) R.drawable.ic_stop else R.drawable.ic_play)
            val label = activity.getString(if (running) R.string.stop else R.string.start)
            h.startStop.contentDescription = label
            h.startStop.tooltipText = label
            h.startStop.isEnabled = !busy
            h.open.setOnClickListener { host.openTerminal(item.name) }
            /* A long press: as which user */
            h.open.setOnLongClickListener { v ->
                UserChooser.show(activity, v, item.name) { user -> host.openTerminalAs(item.name, user) }
                true
            }
            h.startStop.setOnClickListener { startStop(item) }
            h.settings.setOnClickListener {
                activity.startActivity(ContainerSettingsActivity.intent(activity, item.name))
            }
            h.desktop.setOnClickListener { openDesktop(item) }
            h.desktop.isEnabled = hasDesktop(item.name)
            /* A long press: which desktop session */
            h.desktop.setOnLongClickListener { v ->
                chooseDesktop(item, v)
                true
            }
            h.delete.setOnClickListener { confirmDelete(item) }
            h.itemView.setOnClickListener(
                if (busyWith) null else View.OnClickListener { host.openTerminal(item.name) })
        }

        override fun getItemCount() = items.size
    }

    private companion object {
        const val TAG = "LinuxTerminal"
        /* Sizes in decimal GB, as Android shows them (Formatter) */
        const val GB = 1_000_000_000L
        val BUSY = 0xFFFFA000.toInt()
    }
}
