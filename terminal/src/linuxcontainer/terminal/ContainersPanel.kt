// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Intent
import android.content.res.ColorStateList
import android.os.ServiceSpecificException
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

        /** A tab of this window running COMMAND, a desktop, in the container: it shows in a window. */
        fun openDesktop(container: String, command: String)
    }

    /** A row: a container, or one being created (creation set). */
    private class Item(val name: String, val distribution: String?) {
        var state = ContainerState.STOPPED
        var used = -1L
        var size = -1L
        var creation: SessionService.Creation? = null
        var resizing = false
    }

    /* Its work, on the main thread unless it says otherwise: gone with the panel */
    private val scope = MainScope()
    private val root: View = LayoutInflater.from(activity).inflate(R.layout.containers_panel, null)
    private var containers: ILinuxContainerService? = null
    private var items: List<Item> = emptyList()
    /* Containers whose filesystem is being resized */
    private val resizingNames = mutableSetOf<String>()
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
        create.setOnClickListener { showCreate() }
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

    /* The containers and their states (off the main thread), with the creations */
    fun refresh() {
        val service = containers ?: return
        background {
            val listed = withContext(Dispatchers.IO) {
                val names = service.listContainers().sorted()
                LauncherShortcuts.containersChanged(activity, names)
                names.map { name ->
                    Item(name, Distributions.of(activity, name)).apply {
                        state = service.getState(name)
                        try {
                            val usage = service.getDiskUsage(name)
                            used = usage[0]
                            size = usage[1]
                        } catch (e: Exception) {
                            Log.w(TAG, "getDiskUsage $name", e)
                        }
                    }
                }.toMutableList()
            }
            host.sessions()?.creations()?.forEach { c ->
                val item = listed.find { it.name == c.name }
                    ?: Item(c.name, Distributions.of(activity, c.name)).also { listed.add(it) }
                item.creation = c
            }
            items = listed
            adapter.notifyDataSetChanged()
            empty.setText(R.string.no_container)
            empty.visibility = if (listed.isEmpty()) View.VISIBLE else View.GONE
        }
    }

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
                    }
                    refresh()
                }
            }
            .show()
    }

    /* Init and limits: the limits apply at once, the init at the next start */
    private fun showSettings(item: Item) {
        val service = containers ?: return
        val running = item.state == ContainerState.RUNNING
        background {
            val config = withContext(Dispatchers.IO) { service.getConfig(item.name) }
            val form = LayoutInflater.from(activity).inflate(R.layout.settings_dialog, null)
            val imageInitSwitch = form.findViewById<MaterialSwitch>(R.id.image_init)
            val memory = form.findViewById<EditText>(R.id.memory)
            val swap = form.findViewById<EditText>(R.id.swap)
            val pids = form.findViewById<EditText>(R.id.pids)
            imageInitSwitch.isChecked = config.imageInit
            memory.setText((config.memoryMaxBytes shr 20).toString())
            swap.setText((config.swapMaxBytes shr 20).toString())
            pids.setText(config.pidsMax.toString())
            /* The size of the filesystem: with the container stopped */
            val disk = form.findViewById<EditText>(R.id.disk)
            val diskLayout = form.findViewById<TextInputLayout>(R.id.disk_layout)
            val gb = max(1L, (item.size / GB.toDouble()).roundToLong())
            disk.setText(if (item.size > 0) gb.toString() else "")
            val stopped = item.state == ContainerState.STOPPED || item.state == ContainerState.ERROR
            disk.isEnabled = stopped && item.size > 0
            if (!stopped) diskLayout.helperText = activity.getString(R.string.disk_size_stop_first)
            /* Its network, by the names the service knows */
            val network = form.findViewById<AutoCompleteTextView>(R.id.network)
            val networkLabels = NETWORKS.map { activity.getString(it.second) }
            network.setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1,
                    networkLabels))
            var chosenNetwork = config.network?.takeIf { n -> NETWORKS.any { it.first == n } }
                ?: "shared"
            network.setText(networkLabels[NETWORKS.indexOfFirst { it.first == chosenNetwork }], false)
            network.setOnItemClickListener { _, _, pos, _ -> chosenNetwork = NETWORKS[pos].first }
            /* Its forwarded ports, as the user writes them: "8080:80, 2222:22" */
            val ports = form.findViewById<EditText>(R.id.ports)
            ports.setText(config.ports.orEmpty().replace(",", ", "))
            /* Its desktop: a setting of the app */
            val settings = TerminalSettings(activity)
            val desktop = form.findViewById<EditText>(R.id.desktop_command)
            desktop.setText(settings.desktopCommand(item.name))
            MaterialAlertDialogBuilder(activity)
                .setIcon(R.drawable.ic_settings)
                .setTitle(activity.getString(R.string.settings_title, item.name))
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val c = ContainerConfig().apply {
                        imageInit = imageInitSwitch.isChecked
                        memoryMaxBytes = parse(memory) shl 20
                        swapMaxBytes = parse(swap) shl 20
                        pidsMax = parse(pids).toInt()
                        this.network = chosenNetwork
                        this.ports = ports.text.toString().replace(" ", "")
                    }
                    settings.setDesktopCommand(item.name, desktop.text.toString())
                    val newGb = parse(disk)
                    if (disk.isEnabled && newGb > 0 && newGb != gb) resize(item, newGb)
                    background {
                        withContext(Dispatchers.IO) { service.setConfig(item.name, c) }
                        if (running && c.imageInit != config.imageInit) {
                            Snackbar.make(root, R.string.restart_for_init, Snackbar.LENGTH_LONG)
                                .show()
                        } else if (running && (c.network != config.network ||
                                    c.ports != config.ports.orEmpty())) {
                            Snackbar.make(root, R.string.restart_for_network, Snackbar.LENGTH_LONG)
                                .show()
                        }
                    }
                }
                .show()
        }
    }

    /*
     * The desktop of a container in a window: its command as set, or the first
     * desktop installed in it (the container started to look)
     */
    private fun openDesktop(item: Item) {
        val service = containers ?: return
        val settings = TerminalSettings(activity)
        background {
            val command = settings.desktopCommand(item.name).ifEmpty {
                withContext(Dispatchers.IO) {
                    if (service.getState(item.name) != ContainerState.RUNNING) service.start(item.name)
                    val user = settings.user()
                    DESKTOPS.firstOrNull { (path, _) ->
                        try {
                            service.statFile(item.name, user, path)
                            true
                        } catch (e: ServiceSpecificException) {
                            false
                        }
                    }?.second.orEmpty()
                }
            }
            if (command.isEmpty()) {
                Snackbar.make(root, activity.getString(R.string.desktop_none, item.name),
                        Snackbar.LENGTH_LONG).show()
            } else {
                host.openDesktop(item.name, command)
            }
        }
    }

    /*
     * The filesystem of a stopped container to SIZE GB: not smaller than its
     * files (the service checks it too, against the filesystem itself)
     */
    private fun resize(item: Item, gb: Long) {
        val service = containers ?: return
        val bytes = gb * GB
        if (item.used > 0 && bytes < item.used) {
            Snackbar.make(root, activity.getString(R.string.disk_size_too_small,
                    Formatter.formatShortFileSize(activity, item.used)), Snackbar.LENGTH_LONG)
                .show()
            return
        }
        resizingNames.add(item.name)
        refresh()
        background {
            try {
                withContext(Dispatchers.IO) { service.resizeContainer(item.name, bytes) }
            } finally {
                resizingNames.remove(item.name)
                refresh()
            }
        }
    }

    private fun showCreate() {
        val form = LayoutInflater.from(activity).inflate(R.layout.create_dialog, null)
        val distributions = form.findViewById<AutoCompleteTextView>(R.id.distribution)
        val versions = form.findViewById<AutoCompleteTextView>(R.id.version)
        val versionLayout = form.findViewById<TextInputLayout>(R.id.version_layout)
        val name = form.findViewById<EditText>(R.id.name)
        val size = form.findViewById<EditText>(R.id.size)
        size.setText(DEFAULT_SIZE_GB.toString())
        var chosen: LxcImages.Image? = null
        var sizeJob: Job? = null

        val dialog = MaterialAlertDialogBuilder(activity)
            .setIcon(R.drawable.ic_add)
            .setTitle(R.string.new_container)
            .setView(form)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.create, null)
            .create()
        dialog.show()
        val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.isEnabled = false

        /* The name it would have, and how much the download is */
        fun pickVersion(image: LxcImages.Image) {
            chosen = image
            name.setText(freeName(image.defaultName()))
            versionLayout.helperText = activity.getString(R.string.download_size_unknown)
            sizeJob?.cancel()
            sizeJob = background {
                val bytes = withContext(Dispatchers.IO) { LxcImages.downloadSize(image) }
                if (chosen === image && bytes >= 0) {
                    versionLayout.helperText = activity.getString(R.string.download_size,
                            Formatter.formatShortFileSize(activity, bytes))
                }
            }
        }

        background {
            /* The images by distribution, the distributions by the name people know */
            val byDistribution = withContext(Dispatchers.IO) {
                LxcImages.list().groupBy { it.distribution }
                    .toSortedMap(compareBy(String.CASE_INSENSITIVE_ORDER) { Distributions.name(it) })
            }
            val ids = byDistribution.keys.toList()
            distributions.setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1,
                    ids.map { Distributions.name(it) }))

            fun pickDistribution(id: String) {
                val releases = byDistribution.getValue(id)
                versions.setAdapter(ArrayAdapter(activity, android.R.layout.simple_list_item_1,
                        releases.map { it.release }))
                /* The newest stable release */
                val best = releases.lastOrNull { it.release.lowercase(Locale.ROOT) !in DEVELOPMENT }
                    ?: releases.last()
                versions.setText(best.release, false)
                pickVersion(best)
            }

            distributions.setOnItemClickListener { _, _, pos, _ -> pickDistribution(ids[pos]) }
            versions.setOnItemClickListener { _, _, pos, _ ->
                chosen?.let { pickVersion(byDistribution.getValue(it.distribution)[pos]) }
            }
            val first = if ("debian" in ids) "debian" else ids[0]
            distributions.setText(Distributions.name(first), false)
            pickDistribution(first)
            form.findViewById<View>(R.id.loading).visibility = View.GONE
            form.findViewById<View>(R.id.fields).visibility = View.VISIBLE
            ok.isEnabled = true
        }

        ok.setOnClickListener {
            val n = name.text.toString().trim()
            val gb = parse(size)
            val image = chosen ?: return@setOnClickListener
            val sessions = host.sessions() ?: return@setOnClickListener
            if (n.isEmpty() || gb < 1) return@setOnClickListener
            dialog.dismiss()
            /* Off this screen: in the service, its progress here and in a notification */
            activity.startForegroundService(Intent(activity, SessionService::class.java))
            sessions.createContainer(image, n, gb * GB)
        }
    }

    /* NAME, or NAME-2, NAME-3...: one no container has */
    private fun freeName(name: String): String =
        generateSequence(1) { it + 1 }
            .map { if (it == 1) name else "$name-$it" }
            .first { candidate -> items.none { it.name == candidate } }

    /* The state, or what is being done to it */
    private fun summary(item: Item): String = when {
        item.creation != null -> item.creation!!.status
        item.resizing -> activity.getString(R.string.state_resizing)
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
        item.creation != null || item.resizing -> BUSY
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
            item.resizing = item.name in resizingNames
            h.state.text = summary(item)
            h.stateDot.imageTintList = ColorStateList.valueOf(stateColor(item))
            /* The initial of the distribution, in its color */
            val d = item.distribution
            h.avatar.text = (if (d != null) Distributions.name(d) else item.name)
                .substring(0, 1).uppercase(Locale.ROOT)
            h.avatar.backgroundTintList = ColorStateList.valueOf(Distributions.color(d))
            h.avatar.contentDescription = d?.let { Distributions.name(it) }
            val creation = item.creation
            val busyWith = creation != null || item.resizing
            h.progress.visibility = if (busyWith) View.VISIBLE else View.GONE
            if (creation != null) {
                h.progress.isIndeterminate = creation.percent < 0
                if (creation.percent >= 0) h.progress.progress = creation.percent
            } else if (item.resizing) {
                h.progress.isIndeterminate = true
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
            h.startStop.setOnClickListener { startStop(item) }
            h.settings.setOnClickListener { showSettings(item) }
            h.desktop.setOnClickListener { openDesktop(item) }
            h.delete.setOnClickListener { confirmDelete(item) }
            h.itemView.setOnClickListener(
                if (busyWith) null else View.OnClickListener { host.openTerminal(item.name) })
        }

        override fun getItemCount() = items.size
    }

    private companion object {
        const val TAG = "LinuxTerminal"
        const val DEFAULT_SIZE_GB = 8L
        /* Sizes in decimal GB, as Android shows them (Formatter) */
        const val GB = 1_000_000_000L
        val BUSY = 0xFFFFA000.toInt()

        /* The networks of a container: its name for the service, and the one shown */
        val NETWORKS = listOf(
            "shared" to R.string.network_shared,
            "isolated" to R.string.network_isolated,
            "private" to R.string.network_private)

        /* Releases that are not the stable one of their distribution */
        val DEVELOPMENT = setOf(
            "edge", "snapshot", "unstable", "sisyphus", "forky", "tumbleweed", "10-stream")

        /* The desktops looked for, by their program, and the command of each */
        val DESKTOPS = listOf(
            "/usr/bin/startplasma-wayland" to "startplasma-wayland",
            "/usr/bin/labwc" to "labwc",
            "/usr/bin/sway" to "sway",
            "/usr/bin/weston" to "weston")

        fun parse(e: EditText): Long = e.text.toString().trim().toLongOrNull() ?: 0
    }
}
