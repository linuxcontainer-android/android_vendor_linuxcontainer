// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.text.format.Formatter
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import androidx.core.os.bundleOf
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.android.settingslib.widget.SliderPreference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlin.math.max
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import linuxcontainer.ContainerConfig
import linuxcontainer.ContainerState
import linuxcontainer.ILinuxContainerService
import linuxcontainer.ContainerUser
import linuxcontainer.Network
import linuxcontainer.PortForward
import linuxcontainer.UserPassword

/**
 * The settings of a container, as the settings of Android are: a change
 * applies as it is made (the limits at once, the rest when the container
 * starts again, which it offers to do).
 */
class ContainerSettingsActivity : CollapsingToolbarBaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(EXTRA_NAME)
        if (name == null) {
            finish()
            return
        }
        title = name
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(com.android.settingslib.collapsingtoolbar.R.id.content_frame,
                        Fragment().apply { arguments = bundleOf(EXTRA_NAME to name) })
                .commit()
        }
    }

    class Fragment : SettingsBasePreferenceFragment() {
        private lateinit var name: String
        private var service: ILinuxContainerService? = null
        /* The settings as the service has them */
        private var config = ContainerConfig()
        private var used = -1L
        private var size = -1L
        private var stopped = false

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            name = requireArguments().getString(EXTRA_NAME)!!
            setPreferencesFromResource(R.xml.container_settings, rootKey)
            preferenceScreen.isEnabled = false  // until the settings are read
            setup()
            lifecycleScope.launch { load() }
        }

        private fun <T : Preference> pref(key: String): T = findPreference(key)!!

        /* The settings of the container, read from the service */
        private suspend fun load() {
            try {
                val s = withContext(Dispatchers.IO) { ContainerService.get() }
                    ?: throw IllegalStateException(getString(R.string.containers_unavailable))
                val (c, usage) = withContext(Dispatchers.IO) {
                    stopped = s.getState(name).let {
                        it == ContainerState.STOPPED || it == ContainerState.ERROR
                    }
                    s.getConfig(name) to s.getDiskUsage(name)
                }
                service = s
                config = c
                used = usage.usedBytes
                size = usage.sizeBytes
                show()
                preferenceScreen.isEnabled = true
                loadUsers()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "settings of $name", e)
                message(e.message ?: e.toString())
            }
        }

        /* The values, as the settings are */
        private fun show() {
            val ctx = requireContext()
            pref<SwitchPreferenceCompat>(IMAGE_INIT).isChecked = config.imageInit
            slider(MEMORY, (config.memoryMaxBytes shr 20).toInt(), R.string.size_mb_value)
            slider(SWAP, (config.swapMaxBytes shr 20).toInt(), R.string.size_mb_value)
            slider(PIDS, config.pidsMax, 0)
            pref<ListPreference>(NETWORK).value = networkValue(config.network)
            pref<EditTextPreference>(PORTS).text = formatPorts(config.ports.orEmpty())
            desktops(TerminalSettings(ctx).desktopCommand(name))
            showDisk()
        }

        /*
         * The size of the disk: from what its files take (not below it) to its
         * size and the space free on the device; changed with the container stopped
         */
        private fun showDisk() {
            val ctx = context ?: return
            val disk = pref<DiskSliderPreference>(DISK)
            if (size <= 0) {
                disk.isEnabled = false
                return
            }
            /* In steps of 500 MB: the floor what the files take (up), the top what is free */
            val free = android.os.StatFs(android.os.Environment.getDataDirectory().path).availableBytes
            val usedSteps = maxOf(1L, (maxOf(0L, used) + DISK_STEP - 1) / DISK_STEP).toInt()
            val sizeSteps = maxOf(1L, Math.round(size / DISK_STEP.toDouble())).toInt()
            val maxSteps = maxOf(sizeSteps, usedSteps + 1, ((size + free) / DISK_STEP).toInt())
            disk.max = maxSteps
            disk.min = 0
            disk.setSliderIncrement(1)
            disk.setShowSliderValue(true)
            disk.setLabelFormater { v -> String.format("%.1f GB", v * DISK_STEP / GB.toDouble()) }
            disk.floor = usedSteps
            disk.value = sizeSteps.coerceIn(usedSteps, maxSteps)
            disk.isEnabled = stopped
            val sizes = getString(R.string.disk_used_of, Formatter.formatShortFileSize(ctx, size),
                    Formatter.formatShortFileSize(ctx, maxOf(0L, used)))
            disk.summary = if (stopped) sizes else sizes + " · " + getString(R.string.disk_size_stop_first)
        }

        private fun setup() {
            val numeric = EditTextPreference.OnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_NUMBER
                it.setSelection(it.text.length)
            }
            /* The limits on sliders: memory and swap up to that of the device, by 64 MB */
            val ram = (requireContext().getSystemService(android.app.ActivityManager::class.java)
                .let { am -> android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) } }
                .totalMem shr 20).toInt()
            sliderRange(MEMORY, MIN_MEMORY_MB, ram, MB_STEP)
            sliderRange(SWAP, 0, ram, MB_STEP)
            sliderRange(PIDS, MIN_PIDS, MAX_PIDS, PIDS_STEP)
            pref<EditTextPreference>(PORTS).setSummaryProvider {
                (it as EditTextPreference).text?.takeIf { t -> t.isNotBlank() }
                    ?: getString(R.string.none_set)
            }

            /* Each change goes to the service; the preference shows it once it took */
            pref<SwitchPreferenceCompat>(IMAGE_INIT).setOnPreferenceChangeListener { _, v ->
                change(restart = true) { imageInit = v as Boolean }
                false
            }
            pref<SliderPreference>(MEMORY).setOnPreferenceChangeListener { _, v ->
                change { memoryMaxBytes = (v as Int).toLong() shl 20 }
                true
            }
            pref<SliderPreference>(SWAP).setOnPreferenceChangeListener { _, v ->
                change { swapMaxBytes = (v as Int).toLong() shl 20 }
                true
            }
            pref<SliderPreference>(PIDS).setOnPreferenceChangeListener { _, v ->
                change { pidsMax = v as Int }
                true
            }
            pref<ListPreference>(NETWORK).setOnPreferenceChangeListener { _, v ->
                change(restart = true) { network = networkOf(v as String) }
                false
            }
            pref<EditTextPreference>(PORTS).setOnPreferenceChangeListener { _, v ->
                val ports = parsePorts(v as String)
                if (ports == null) message(getString(R.string.ports_invalid))
                else change(restart = true) { this.ports = ports }
                false
            }
            /* The desktop is a setting of the app */
            pref<ListPreference>(DESKTOP).setOnPreferenceChangeListener { _, v ->
                TerminalSettings(requireContext()).setDesktopCommand(name, v as String)
                true
            }
            /* Released: asked first; not done, the slider goes back to the size */
            pref<DiskSliderPreference>(DISK).setOnPreferenceChangeListener { p, v ->
                val steps = v as Int
                val s = service
                if (s == null || !stopped || steps < (p as DiskSliderPreference).floor) {
                    showDisk()
                    return@setOnPreferenceChangeListener false
                }
                val bytes = steps.toLong() * DISK_STEP
                val ctx = requireContext()
                MaterialAlertDialogBuilder(ctx.material())
                    .setTitle(getString(R.string.resize_title, name))
                    .setMessage(getString(R.string.resize_message,
                            Formatter.formatShortFileSize(ctx, size),
                            Formatter.formatShortFileSize(ctx, bytes)))
                    .setNegativeButton(android.R.string.cancel) { _, _ -> showDisk() }
                    .setOnCancelListener { showDisk() }
                    .setPositiveButton(R.string.resize) { _, _ -> doResize(s, bytes) }
                    .show()
                true
            }
            pref<Preference>(DELETE).setOnPreferenceClickListener {
                confirmDelete()
                true
            }

            /* The users: settings of the app, and the users of the container */
            val settings = TerminalSettings(requireContext())
            pref<AutoLoginPreference>(AUTO_LOGIN).apply {
                setOnPreferenceClickListener {
                    chooseAutoUser()
                    true
                }
                setOnPreferenceChangeListener { _, v ->
                    if (v as Boolean && autoUser() == null) {
                        chooseAutoUser()
                        false
                    } else {
                        settings.setAskLogin(name, !v)
                        showAutoLogin()
                        true
                    }
                }
            }
            pref<Preference>(ADD_USER).setOnPreferenceClickListener {
                userDialog(null)
                true
            }
        }

        /*
         * The users of the container (with a home): whether they administer it
         * is known with the container running only
         */
        private fun loadUsers() {
            val s = service ?: return
            lifecycleScope.launch {
                val (users, known) = try {
                    withContext(Dispatchers.IO) {
                        val state = s.getState(name)
                        stopped = state == ContainerState.STOPPED || state == ContainerState.ERROR
                        if (state == ContainerState.RUNNING) {
                            s.getUsers(name).toList() to true
                        } else {
                            s.listUsers(name).toList()
                                .map { ContainerUser().apply { this.name = it } } to false
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "users of $name", e)
                    message(e.message ?: e.toString())
                    return@launch
                }
                showUsers(users, known)
                showDisk()
            }
        }

        private val userPrefs = mutableListOf<Preference>()
        /* The users of the container (as last listed) */
        private var userNames: List<String> = emptyList()

        /*
         * The user the sessions log in as: the container's (or, never chosen,
         * the Terminal's); null when it was deleted, to be chosen again
         */
        private fun autoUser(): String? {
            val settings = TerminalSettings(requireContext())
            return when {
                settings.hasUser(name) -> settings.user(name)
                settings.askLogin(name) -> null
                else -> settings.user()
            }
        }

        private fun showAutoLogin() {
            val settings = TerminalSettings(context ?: return)
            val user = autoUser()
            val on = !settings.askLogin(name) && user != null
            pref<AutoLoginPreference>(AUTO_LOGIN).apply {
                checked = on
                summary = if (on) getString(R.string.auto_login_as, user)
                          else getString(R.string.auto_login_off)
            }
        }

        /* Among the users of the container, and root */
        private fun chooseAutoUser() {
            val names = userNames + "root"
            val settings = TerminalSettings(requireContext())
            MaterialAlertDialogBuilder(requireContext().material())
                .setTitle(R.string.auto_login_choose)
                .setSingleChoiceItems(names.toTypedArray(), names.indexOf(autoUser())) { d, i ->
                    settings.setUser(name, names[i])
                    settings.setAskLogin(name, false)
                    showAutoLogin()
                    d.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun showUsers(users: List<ContainerUser>, known: Boolean) {
            val ctx = context ?: return
            val category = pref<androidx.preference.PreferenceCategory>(USERS)
            userPrefs.forEach { category.removePreference(it) }
            userPrefs.clear()
            users.forEachIndexed { i, u ->
                val p = Preference(ctx).apply {
                    key = "user:" + u.name
                    title = u.name
                    summary = if (!known) null else listOfNotNull(
                            getString(if (u.admin) R.string.user_admin else R.string.user_plain),
                            when (u.password) {
                                UserPassword.NONE -> getString(R.string.user_no_password)
                                UserPassword.LOCKED -> getString(R.string.user_locked)
                                else -> null
                            }).joinToString(" · ")
                    order = 10 + i
                    isPersistent = false
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        userActions(u, known)
                        true
                    }
                }
                category.addPreference(p)
                userPrefs.add(p)
            }
            userNames = users.map { it.name }
            showAutoLogin()        }

        private fun userActions(u: ContainerUser, known: Boolean) {
            val ctx = requireContext()
            val actions = mutableListOf(getString(R.string.change_password) to { userDialog(u.name) })
            if (known) {
                actions += getString(if (u.admin) R.string.remove_admin else R.string.make_admin) to {
                    op { s -> ContainerUsers.running(s, name).setUserAdmin(name, u.name, !u.admin) }
                }
            }
            actions += getString(R.string.delete_user) to { confirmDeleteUser(u.name) }
            MaterialAlertDialogBuilder(ctx.material())
                .setTitle(u.name)
                .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
                .show()
        }

        /* A new user (EXISTING null), or the password of one */
        private fun userDialog(existing: String?) {
            val ctx = requireContext()
            val form = LayoutInflater.from(ctx.material()).inflate(R.layout.user_dialog, null)
            val nameLayout = form.findViewById<com.google.android.material.textfield.TextInputLayout>(
                    R.id.name_layout)
            val nameField = form.findViewById<EditText>(R.id.name)
            val password = form.findViewById<EditText>(R.id.password)
            val again = form.findViewById<EditText>(R.id.password_again)
            val againLayout = form.findViewById<com.google.android.material.textfield.TextInputLayout>(
                    R.id.password_again_layout)
            val admin = form.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
                    R.id.admin)
            if (existing != null) {
                nameLayout.visibility = View.GONE
                admin.visibility = View.GONE
            }
            val dialog = MaterialAlertDialogBuilder(ctx.material())
                .setTitle(if (existing == null) getString(R.string.add_user)
                          else getString(R.string.change_password) + ": " + existing)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = existing ?: nameField.text.toString().trim()
                val p = password.text.toString()
                nameLayout.error = if (existing == null && !ContainerUsers.validName(n))
                    getString(R.string.user_name_invalid) else null
                againLayout.error = when {
                    p.isEmpty() -> getString(R.string.user_password_empty)
                    p != again.text.toString() -> getString(R.string.user_password_mismatch)
                    else -> null
                }
                if (nameLayout.error != null || againLayout.error != null) return@setOnClickListener
                dialog.dismiss()
                val makeAdmin = admin.isChecked
                op { s ->
                    val running = ContainerUsers.running(s, name)
                    if (existing == null) running.addUser(name, n, p, makeAdmin)
                    else running.setUserPassword(name, n, p)
                }
            }
        }

        private fun confirmDeleteUser(user: String) {
            MaterialAlertDialogBuilder(requireContext().material())
                .setIcon(R.drawable.ic_delete)
                .setTitle(getString(R.string.delete_user_title, user))
                .setMessage(R.string.delete_user_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete) { _, _ ->
                    val settings = TerminalSettings(requireContext())
                    val wasAuto = autoUser() == user
                    op { s ->
                        ContainerUsers.running(s, name).deleteUser(name, user)
                        /* The user the sessions logged in as is gone: the login is off */
                        if (wasAuto) {
                            settings.setUser(name, null)
                            settings.setAskLogin(name, true)
                        }
                    }
                }
                .show()
        }

        /* Something done to the users, as root in the container (which starts if stopped) */
        private fun op(block: (ILinuxContainerService) -> Unit) {
            val s = service ?: return
            val ctx = requireContext()
            val progress = MaterialAlertDialogBuilder(ctx.material())
                .setTitle(R.string.working)
                .setView(LayoutInflater.from(ctx.material()).inflate(R.layout.progress_dialog, null))
                .setCancelable(false)
                .show()
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { block(s) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "users of $name", e)
                    message(e.message ?: e.toString())
                } finally {
                    progress.dismiss()
                }
                loadUsers()
            }
        }

        private fun sliderRange(key: String, min: Int, max: Int, step: Int) {
            pref<SliderPreference>(key).apply {
                /*
                 * The range, and every value, a whole number of steps (the
                 * slider insists); the maximum first (the minimum is kept
                 * below it), and a value in the range until the settings come
                 */
                this.max = min + maxOf(1, (max - min) / step) * step
                this.min = min
                setSliderIncrement(step)
                setShowSliderValue(true)
                value = min
            }
        }

        /* A slider at VALUE (to its step), its value as the summary (FORMAT: none, the number) */
        private fun slider(key: String, value: Int, format: Int) {
            pref<SliderPreference>(key).apply {
                val step = maxOf(1, sliderIncrement)
                val v = (min + Math.round((value - min).toFloat() / step) * step).coerceIn(min, max)
                this.value = v
                summary = if (key == PIDS) "$value · " + getString(R.string.pids_limit_summary)
                          else getString(format, value)
            }
        }

        /*
         * The desktop: the first session found, one of the Wayland sessions of
         * the container (read while it runs), or the command set before
         */
        private fun desktops(current: String) {
            val s = service ?: return
            lifecycleScope.launch {
                val ctx = requireContext().applicationContext
                val sessions = withContext(Dispatchers.IO) {
                    try {
                        if (s.getState(name) == ContainerState.RUNNING) {
                            DesktopSessions.refresh(ctx, s, name, TerminalSettings(ctx).user(name))
                        } else {
                            DesktopSessions.cached(ctx, name).orEmpty()
                        }
                    } catch (e: Exception) {
                        DesktopSessions.cached(ctx, name).orEmpty()
                    }
                }
                val labels = mutableListOf(getString(R.string.desktop_automatic))
                val values = mutableListOf("")
                sessions.forEach {
                    labels += it.name
                    values += it.command
                }
                if (current.isNotEmpty() && current !in values) {
                    labels += getString(R.string.desktop_custom, current)
                    values += current
                }
                pref<ListPreference>(DESKTOP).apply {
                    entries = labels.toTypedArray()
                    entryValues = values.toTypedArray()
                    value = current
                    /* Nothing to choose without a desktop (none known, none set) */
                    isEnabled = sessions.isNotEmpty() || current.isNotEmpty()
                    val none = getString(R.string.desktop_none_short)
                    summaryProvider = if (isEnabled) ListPreference.SimpleSummaryProvider.getInstance()
                                      else androidx.preference.Preference.SummaryProvider<ListPreference> { none }
                }
            }
        }

        /*
         * A change of the settings: applied by the service (which checks it),
         * then shown; RESTART: one that waits for the container to start again
         */
        private fun change(restart: Boolean = false, edit: ContainerConfig.() -> Unit) {
            val s = service ?: return
            val next = copy(config).apply(edit)
            lifecycleScope.launch {
                try {
                    val running = withContext(Dispatchers.IO) {
                        s.setConfig(name, next)
                        s.getState(name) == ContainerState.RUNNING
                    }
                    config = next
                    show()
                    if (restart && running) offerRestart()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "settings of $name", e)
                    message(e.message ?: e.toString())
                    show()
                }
            }
        }

        private fun offerRestart() {
            val s = service ?: return
            Snackbar.make(requireContext().material(), requireView(), getString(R.string.restart_to_apply), Snackbar.LENGTH_LONG)
                .setAction(R.string.restart) {
                    val root = view ?: return@setAction
                    Snackbar.make(root.context.material(), root, getString(R.string.restarting), Snackbar.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                s.stop(name)
                                s.start(name)
                            }
                        } catch (e: Exception) {
                            message(e.message ?: e.toString())
                        }
                    }
                }
                .show()
        }

        private fun doResize(s: ILinuxContainerService, bytes: Long) {
            val ctx = requireContext()
            if (used > 0 && bytes < used) {
                message(getString(R.string.disk_size_too_small, Formatter.formatShortFileSize(ctx, used)))
                return
            }
            val progress = MaterialAlertDialogBuilder(ctx.material())
                .setTitle(R.string.state_resizing)
                .setView(LayoutInflater.from(ctx.material()).inflate(R.layout.progress_dialog, null))
                .setCancelable(false)
                .show()
            lifecycleScope.launch {
                try {
                    val usage = withContext(Dispatchers.IO) {
                        s.resizeContainer(name, bytes)
                        s.getDiskUsage(name)
                    }
                    used = usage.usedBytes
                    size = usage.sizeBytes
                    show()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message(e.message ?: e.toString())
                } finally {
                    progress.dismiss()
                    showDisk()
                }
            }
        }

        private fun confirmDelete() {
            val s = service ?: return
            val ctx = requireContext()
            MaterialAlertDialogBuilder(ctx.material())
                .setIcon(R.drawable.ic_delete)
                .setTitle(getString(R.string.delete_title, name))
                .setMessage(R.string.delete_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete) { _, _ ->
                    val app = ctx.applicationContext
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                if (s.getState(name) == ContainerState.RUNNING) s.stop(name)
                                s.deleteContainer(name)
                                Distributions.forget(app, name)
                                DesktopSessions.forget(app, name)
                            }
                            activity?.finish()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            message(e.message ?: e.toString())
                        }
                    }
                }
                .show()
        }

        private fun message(text: String) {
            view?.let { Snackbar.make(it.context.material(), it, text, Snackbar.LENGTH_LONG).show() }
        }
    }

    companion object {
        private const val TAG = "LinuxTerminal"
        const val EXTRA_NAME = "linuxcontainer.terminal.CONTAINER_NAME"
        private const val GB = 1_000_000_000L
        /* The disk changes by half a GB */
        private const val DISK_STEP = 500_000_000L

        private const val IMAGE_INIT = "image_init"
        private const val MEMORY = "memory"
        private const val SWAP = "swap"
        private const val PIDS = "pids"
        private const val DISK = "disk"
        private const val NETWORK = "network"
        private const val PORTS = "ports"
        private const val DESKTOP = "desktop"
        private const val DELETE = "delete"
        private const val MIN_MEMORY_MB = 128
        private const val MB_STEP = 64
        private const val MIN_PIDS = 64
        private const val MAX_PIDS = 32768
        private const val PIDS_STEP = 64
        private const val USERS = "users"
        private const val AUTO_LOGIN = "auto_login"
        private const val ADD_USER = "add_user"

        fun intent(context: Context, name: String): Intent =
            Intent(context, ContainerSettingsActivity::class.java).putExtra(EXTRA_NAME, name)

        fun copy(c: ContainerConfig) = ContainerConfig().apply {
            imageInit = c.imageInit
            memoryMaxBytes = c.memoryMaxBytes
            swapMaxBytes = c.swapMaxBytes
            pidsMax = c.pidsMax
            network = c.network
            ports = c.ports
        }

        /* A network as the value of its list (network_values) */
        fun networkValue(network: Byte): String = when (network) {
            Network.ISOLATED -> "isolated"
            Network.PRIVATE -> "private"
            else -> "shared"
        }

        fun networkOf(value: String): Byte = when (value) {
            "isolated" -> Network.ISOLATED
            "private" -> Network.PRIVATE
            else -> Network.SHARED
        }

        /* Forwarded ports as typed: "8080:80, 2222:22"; null if not that */
        fun parsePorts(text: String): Array<PortForward>? {
            val ports = mutableListOf<PortForward>()
            for (item in text.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
                val pair = item.split(':').map { it.trim().toIntOrNull() }
                val host = pair.getOrNull(0)
                val container = pair.getOrNull(1)
                if (pair.size != 2 || host == null || container == null ||
                        host !in 1..65535 || container !in 1..65535) return null
                ports += PortForward().apply { hostPort = host; containerPort = container }
            }
            return ports.toTypedArray()
        }

        fun formatPorts(ports: Array<out PortForward>): String =
            ports.joinToString(", ") { "${it.hostPort}:${it.containerPort}" }
    }
}
