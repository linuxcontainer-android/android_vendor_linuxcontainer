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
                    s.getConfig(name) to s.getDiskUsage(name)
                }
                service = s
                config = c
                used = usage.getOrElse(0) { -1L }
                size = usage.getOrElse(1) { -1L }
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
            pref<EditTextPreference>(MEMORY).text = (config.memoryMaxBytes shr 20).toString()
            pref<EditTextPreference>(SWAP).text = (config.swapMaxBytes shr 20).toString()
            pref<EditTextPreference>(PIDS).text = config.pidsMax.toString()
            pref<ListPreference>(NETWORK).value = config.network ?: "shared"
            pref<EditTextPreference>(PORTS).text = config.ports.orEmpty().replace(",", ", ")
            pref<EditTextPreference>(DESKTOP).text = TerminalSettings(ctx).desktopCommand(name)
            pref<Preference>(DISK).summary = if (size > 0) {
                getString(R.string.usage_of, Formatter.formatShortFileSize(ctx, max(0L, used)),
                        Formatter.formatShortFileSize(ctx, size))
            } else {
                null
            }
        }

        private fun setup() {
            val numeric = EditTextPreference.OnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_NUMBER
                it.setSelection(it.text.length)
            }
            for (key in listOf(MEMORY, SWAP)) {
                pref<EditTextPreference>(key).apply {
                    setOnBindEditTextListener(numeric)
                    setSummaryProvider { getString(R.string.size_mb, (it as EditTextPreference).text) }
                }
            }
            pref<EditTextPreference>(PIDS).apply {
                setOnBindEditTextListener(numeric)
                setSummaryProvider { (it as EditTextPreference).text }
            }
            pref<EditTextPreference>(PORTS).setSummaryProvider {
                (it as EditTextPreference).text?.takeIf { t -> t.isNotBlank() }
                    ?: getString(R.string.none_set)
            }
            pref<EditTextPreference>(DESKTOP).setSummaryProvider {
                (it as EditTextPreference).text?.takeIf { t -> t.isNotBlank() }
                    ?: getString(R.string.found_automatically)
            }

            /* Each change goes to the service; the preference shows it once it took */
            pref<SwitchPreferenceCompat>(IMAGE_INIT).setOnPreferenceChangeListener { _, v ->
                change(restart = true) { imageInit = v as Boolean }
                false
            }
            pref<EditTextPreference>(MEMORY).setOnPreferenceChangeListener { _, v ->
                (v as String).trim().toLongOrNull()?.let { mb -> change { memoryMaxBytes = mb shl 20 } }
                false
            }
            pref<EditTextPreference>(SWAP).setOnPreferenceChangeListener { _, v ->
                (v as String).trim().toLongOrNull()?.let { mb -> change { swapMaxBytes = mb shl 20 } }
                false
            }
            pref<EditTextPreference>(PIDS).setOnPreferenceChangeListener { _, v ->
                (v as String).trim().toIntOrNull()?.let { n -> change { pidsMax = n } }
                false
            }
            pref<ListPreference>(NETWORK).setOnPreferenceChangeListener { _, v ->
                change(restart = true) { network = v as String }
                false
            }
            pref<EditTextPreference>(PORTS).setOnPreferenceChangeListener { _, v ->
                change(restart = true) { ports = (v as String).replace(" ", "") }
                false
            }
            /* The desktop is a setting of the app */
            pref<EditTextPreference>(DESKTOP).setOnPreferenceChangeListener { _, v ->
                TerminalSettings(requireContext()).setDesktopCommand(name, v as String)
                true
            }
            pref<Preference>(DISK).setOnPreferenceClickListener {
                resize()
                true
            }
            pref<Preference>(DELETE).setOnPreferenceClickListener {
                confirmDelete()
                true
            }

            /* The users: settings of the app, and the users of the container */
            val settings = TerminalSettings(requireContext())
            pref<SwitchPreferenceCompat>(ASK_LOGIN).apply {
                isChecked = settings.askLogin(name)
                setOnPreferenceChangeListener { _, v ->
                    settings.setAskLogin(name, v as Boolean)
                    true
                }
            }
            pref<ListPreference>(DEFAULT_USER).setOnPreferenceChangeListener { _, v ->
                settings.setUser(name, (v as String).ifEmpty { null })
                true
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
                        if (s.getState(name) == ContainerState.RUNNING) {
                            ContainerUsers.list(s, name) to true
                        } else {
                            s.listUsers(name).filter { ContainerUsers.validName(it) }
                                .map { ContainerUsers.User(it, false) } to false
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
            }
        }

        private val userPrefs = mutableListOf<Preference>()

        private fun showUsers(users: List<ContainerUsers.User>, known: Boolean) {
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
                                ContainerUsers.Password.NONE -> getString(R.string.user_no_password)
                                ContainerUsers.Password.LOCKED -> getString(R.string.user_locked)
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
            /* Whose the sessions are: the Terminal's user, or one of these */
            val settings = TerminalSettings(ctx)
            val names = users.map { it.name } + "root"
            pref<ListPreference>(DEFAULT_USER).apply {
                entries = (listOf(getString(R.string.default_user_terminal, settings.user())) + names)
                    .toTypedArray()
                entryValues = (listOf("") + names).toTypedArray()
                value = if (settings.hasUser(name)) settings.user(name) else ""
            }
        }

        private fun userActions(u: ContainerUsers.User, known: Boolean) {
            val ctx = requireContext()
            val actions = mutableListOf(getString(R.string.change_password) to { userDialog(u.name) })
            if (known) {
                actions += getString(if (u.admin) R.string.remove_admin else R.string.make_admin) to {
                    op { s -> ContainerUsers.setAdmin(s, name, u.name, !u.admin) }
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
                    if (existing == null) ContainerUsers.add(s, name, n, p, makeAdmin)
                    else ContainerUsers.setPassword(s, name, n, p)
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
                    op { s -> ContainerUsers.delete(s, name, user) }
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

        /* The size of the filesystem: with the container stopped, not below its files */
        private fun resize() {
            val s = service ?: return
            val ctx = requireContext()
            lifecycleScope.launch {
                val state = withContext(Dispatchers.IO) { s.getState(name) }
                if (state != ContainerState.STOPPED && state != ContainerState.ERROR) {
                    message(getString(R.string.disk_size_stop_first))
                    return@launch
                }
                val form = LayoutInflater.from(ctx.material()).inflate(R.layout.number_dialog, null)
                val field = form.findViewById<EditText>(R.id.number)
                val gb = max(1L, (size / GB.toDouble()).roundToLong())
                field.setText(gb.toString())
                MaterialAlertDialogBuilder(ctx.material())
                    .setTitle(R.string.disk_size_gb)
                    .setView(form)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val newGb = field.text.toString().trim().toLongOrNull() ?: return@setPositiveButton
                        if (newGb != gb) doResize(s, newGb * GB)
                    }
                    .show()
            }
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
                    used = usage.getOrElse(0) { -1L }
                    size = usage.getOrElse(1) { -1L }
                    show()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message(e.message ?: e.toString())
                } finally {
                    progress.dismiss()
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

        private const val IMAGE_INIT = "image_init"
        private const val MEMORY = "memory"
        private const val SWAP = "swap"
        private const val PIDS = "pids"
        private const val DISK = "disk"
        private const val NETWORK = "network"
        private const val PORTS = "ports"
        private const val DESKTOP = "desktop"
        private const val DELETE = "delete"
        private const val USERS = "users"
        private const val DEFAULT_USER = "default_user"
        private const val ASK_LOGIN = "ask_login"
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
    }
}
