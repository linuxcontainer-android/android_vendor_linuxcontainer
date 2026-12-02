// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.text.format.Formatter
import android.util.Log
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.widget.SliderPreference
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A new container from an image of linuxcontainers.org: its distribution,
 * release, name and size, as a screen of settings with Create in its bar.
 * The creation runs in SessionService (its progress in the list of the
 * containers and in a notification).
 */
class NewContainerActivity : CollapsingToolbarBaseActivity() {
    var sessions: SessionService? = null
        private set
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            sessions = (binder as SessionService.LocalBinder).getService()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            sessions = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle(R.string.new_container)
        setActionButtonText(getString(R.string.create))
        setActionButtonEnabled(false)
        bindService(Intent(this, SessionService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(com.android.settingslib.collapsingtoolbar.R.id.content_frame, Fragment())
                .commit()
        }
    }

    override fun onDestroy() {
        unbindService(connection)
        super.onDestroy()
    }

    class Fragment : SettingsBasePreferenceFragment() {
        private var byDistribution: Map<String, List<LxcImages.Image>> = emptyMap()
        private var chosen: LxcImages.Image? = null
        private var downloadSize = -1L
        private var sizeJob: Job? = null
        private var existing: Set<String> = emptySet()
        /* The users to create, and the one the sessions log in as (kept when turned off) */
        private val users = mutableListOf<SessionService.NewUser>()
        private var autoUser: String? = null
        private var autoOn = false
        private val userPrefs = mutableListOf<androidx.preference.Preference>()

        private val host get() = requireActivity() as NewContainerActivity

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.new_container, rootKey)
            val distribution = pref<ListPreference>(DISTRIBUTION)
            val version = pref<ListPreference>(VERSION)
            val name = pref<EditTextPreference>(NAME)
            val size = pref<SliderPreference>(SIZE)
            for (p in listOf(distribution, version, name, size)) p.isEnabled = false
            pref<androidx.preference.Preference>(DOWNLOAD).isVisible = false

            name.setSummaryProvider { (it as EditTextPreference).text }
            name.setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                it.setSelection(it.text.length)
            }
            /* The disk: 1 GB to the space free on the device (a sparse image takes what it uses) */
            /* In steps of 500 MB */
            val free = (android.os.StatFs(android.os.Environment.getDataDirectory().path)
                .availableBytes / DISK_STEP).toInt()
            size.max = maxOf(2, free)
            size.min = 1
            size.setSliderIncrement(1)
            size.setShowSliderValue(true)
            size.setLabelFormater { v -> gb(v.toInt()) }
            size.value = minOf((DEFAULT_SIZE_GB * GB / DISK_STEP).toInt(), size.max)
            size.summary = gb(size.value)
            size.setOnPreferenceChangeListener { p, v ->
                p.summary = gb(v as Int)
                true
            }

            /* The users, one to start with (the user of the Terminal, administrator) */
            val first = TerminalSettings(requireContext()).user()
            if (users.isEmpty()) {
                users += SessionService.NewUser(first, "", true)
                autoUser = first
                autoOn = true
            }
            pref<androidx.preference.Preference>(ADD_USER).setOnPreferenceClickListener {
                userDialog(null)
                true
            }
            pref<AutoLoginPreference>(AUTO_LOGIN).apply {
                setOnPreferenceClickListener {
                    chooseAutoUser()
                    true
                }
                setOnPreferenceChangeListener { _, v ->
                    val on = v as Boolean
                    if (on && autoUser == null) {
                        chooseAutoUser()
                        false
                    } else {
                        autoOn = on
                        showUsers()
                        true
                    }
                }
            }
            showUsers()
            for (key in listOf(ROOT_PASSWORD)) {
                pref<EditTextPreference>(key).apply {
                    setSummaryProvider {
                        getString(if ((it as EditTextPreference).text.isNullOrEmpty()) R.string.password_none
                                  else R.string.password_set)
                    }
                    setOnBindEditTextListener {
                        it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    }
                }
            }
            distribution.setOnPreferenceChangeListener { _, v ->
                pickDistribution(v as String)
                true
            }
            version.setOnPreferenceChangeListener { _, v ->
                chosen?.let { c ->
                    byDistribution[c.distribution]?.firstOrNull { it.release == v }?.let { pickVersion(it) }
                }
                true
            }
            lifecycleScope.launch { load() }
        }

        override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            host.setActionButtonListener { create() }
        }

        private fun gb(steps: Int) = String.format("%.1f GB", steps * DISK_STEP / GB.toDouble())

        private fun <T : androidx.preference.Preference> pref(key: String): T = findPreference(key)!!

        /* The images of the server, by distribution, the distributions by the name people know */
        private suspend fun load() {
            try {
                byDistribution = withContext(Dispatchers.IO) {
                    existing = ContainerService.get()?.listContainers()?.toSet() ?: emptySet()
                    LxcImages.list().groupBy { it.distribution }
                        .toSortedMap(compareBy(String.CASE_INSENSITIVE_ORDER) { Distributions.name(it) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "images", e)
                pref<ListPreference>(DISTRIBUTION).summary = e.message ?: e.toString()
                return
            }
            val ids = byDistribution.keys.toList()
            pref<ListPreference>(DISTRIBUTION).apply {
                entries = ids.map { Distributions.name(it) }.toTypedArray()
                entryValues = ids.toTypedArray()
                setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance())
            }
            for (key in listOf(DISTRIBUTION, VERSION, NAME, SIZE)) pref<androidx.preference.Preference>(key).isEnabled = true
            pickDistribution(if ("debian" in ids) "debian" else ids[0])
            host.setActionButtonEnabled(true)
        }

        private fun pickDistribution(id: String) {
            val releases = byDistribution[id] ?: return
            pref<ListPreference>(DISTRIBUTION).value = id
            pref<ListPreference>(VERSION).apply {
                entries = releases.map { it.release }.toTypedArray()
                entryValues = entries
            }
            /* The newest stable release */
            pickVersion(releases.lastOrNull { it.release.lowercase(Locale.ROOT) !in DEVELOPMENT }
                ?: releases.last())
        }

        /* The name it would have, and how much the download is */
        private fun pickVersion(image: LxcImages.Image) {
            chosen = image
            downloadSize = -1
            pref<ListPreference>(VERSION).value = image.release
            showDownload()
            pref<EditTextPreference>(NAME).text = freeName(image.defaultName())
            sizeJob?.cancel()
            sizeJob = lifecycleScope.launch {
                val bytes = withContext(Dispatchers.IO) { LxcImages.downloadSize(image) }
                if (chosen === image) {
                    downloadSize = if (bytes >= 0) bytes else UNKNOWN
                    showDownload()
                }
            }
        }

        /* The size of the download, under the release: as soon as it is known */
        private fun showDownload() {
            pref<androidx.preference.Preference>(DOWNLOAD).apply {
                isVisible = chosen != null
                summary = when {
                    downloadSize >= 0 -> getString(R.string.download_size,
                            Formatter.formatShortFileSize(requireContext(), downloadSize))
                    downloadSize == UNKNOWN -> getString(R.string.download_unknown)
                    else -> getString(R.string.download_size_unknown)
                }
            }
        }

        /* The users as rows (between the title and Add), and the automatic login with them */
        private fun showUsers() {
            val ctx = context ?: return
            val category = pref<androidx.preference.PreferenceCategory>(USERS)
            userPrefs.forEach { category.removePreference(it) }
            userPrefs.clear()
            users.forEachIndexed { i, u ->
                val p = androidx.preference.Preference(ctx).apply {
                    title = u.name
                    summary = listOf(
                        getString(if (u.admin) R.string.user_admin else R.string.user_plain),
                        getString(if (u.password.isEmpty()) R.string.user_no_password_summary
                                  else R.string.user_password_summary)).joinToString(" · ")
                    order = 10 + i
                    isPersistent = false
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        userActions(u)
                        true
                    }
                }
                category.addPreference(p)
                userPrefs += p
            }
            /* The user to log in as is one of them; gone, the login is off */
            if (autoUser != null && users.none { it.name == autoUser }) {
                autoUser = null
                autoOn = false
            }
            pref<AutoLoginPreference>(AUTO_LOGIN).apply {
                checked = autoOn
                switchEnabled = users.isNotEmpty()
                isEnabled = users.isNotEmpty()
                summary = when {
                    users.isEmpty() -> getString(R.string.auto_login_no_users)
                    autoOn && autoUser != null -> getString(R.string.auto_login_as, autoUser)
                    else -> getString(R.string.auto_login_off)
                }
            }
        }

        private fun chooseAutoUser() {
            if (users.isEmpty()) return
            val names = users.map { it.name }
            MaterialAlertDialogBuilder(requireContext().material())
                .setTitle(R.string.auto_login_choose)
                .setSingleChoiceItems(names.toTypedArray(), names.indexOf(autoUser)) { d, i ->
                    autoUser = names[i]
                    autoOn = true
                    showUsers()
                    d.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun userActions(u: SessionService.NewUser) {
            val actions = listOf(getString(R.string.edit_user) to { userDialog(u) },
                    getString(R.string.remove_user) to {
                        users.remove(u)
                        showUsers()
                    })
            MaterialAlertDialogBuilder(requireContext().material())
                .setTitle(u.name)
                .setItems(actions.map { it.first }.toTypedArray()) { _, i -> actions[i].second() }
                .show()
        }

        /* A user to add (EXISTING null) or to change: its name, password (may be none), administrator */
        private fun userDialog(existing: SessionService.NewUser?) {
            val ctx = requireContext().material()
            val form = android.view.LayoutInflater.from(ctx).inflate(R.layout.user_dialog, null)
            val nameLayout = form.findViewById<com.google.android.material.textfield.TextInputLayout>(
                    R.id.name_layout)
            val nameField = form.findViewById<android.widget.EditText>(R.id.name)
            val password = form.findViewById<android.widget.EditText>(R.id.password)
            val again = form.findViewById<android.widget.EditText>(R.id.password_again)
            val againLayout = form.findViewById<com.google.android.material.textfield.TextInputLayout>(
                    R.id.password_again_layout)
            val admin = form.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(
                    R.id.admin)
            existing?.let {
                nameField.setText(it.name)
                password.setText(it.password)
                again.setText(it.password)
                admin.isChecked = it.admin
            }
            val dialog = MaterialAlertDialogBuilder(ctx)
                .setTitle(if (existing == null) R.string.add_user else R.string.edit_user)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val n = nameField.text.toString().trim()
                val p = password.text.toString()
                nameLayout.error = when {
                    !ContainerUsers.validName(n) || n == "root" -> getString(R.string.user_name_invalid)
                    users.any { it.name == n && it !== existing } -> getString(R.string.user_name_taken)
                    else -> null
                }
                againLayout.error = if (p != again.text.toString())
                    getString(R.string.user_password_mismatch) else null
                if (nameLayout.error != null || againLayout.error != null) return@setOnClickListener
                dialog.dismiss()
                val user = SessionService.NewUser(n, p, admin.isChecked)
                if (existing == null) {
                    users += user
                    /* The first user: the sessions log in as it */
                    if (autoUser == null) {
                        autoUser = n
                        autoOn = true
                    }
                } else {
                    users[users.indexOf(existing)] = user
                    if (autoUser == existing.name) autoUser = n
                }
                showUsers()
            }
        }

        /* NAME, or NAME-2, NAME-3...: one no container has */
        private fun freeName(name: String): String =
            generateSequence(1) { it + 1 }
                .map { if (it == 1) name else "$name-$it" }
                .first { it !in existing }

        private fun create() {
            val image = chosen ?: return
            val s = host.sessions ?: return
            val n = pref<EditTextPreference>(NAME).text.orEmpty().trim()
            val steps = pref<SliderPreference>(SIZE).value.toLong()
            val problem = when {
                n.isEmpty() -> getString(R.string.name_required)
                n in existing -> getString(R.string.name_taken)
                else -> null
            }
            if (problem != null) {
                view?.let { Snackbar.make(it.context.material(), it, problem, Snackbar.LENGTH_LONG).show() }
                return
            }
            if (steps < 1) return
            /* Off this screen: in the service, its progress in the list and in a notification */
            val ctx = requireContext()
            ctx.startForegroundService(Intent(ctx, SessionService::class.java))
            val setup = SessionService.Setup(
                imageInit = pref<SwitchPreferenceCompat>(IMAGE_INIT).isChecked,
                network = ContainerSettingsActivity.networkOf(pref<ListPreference>(NETWORK).value.orEmpty()),
                users = users.toList(),
                rootPassword = pref<EditTextPreference>(ROOT_PASSWORD).text.orEmpty(),
                autoLogin = autoUser.takeIf { autoOn })
            s.createContainer(image, n, steps * DISK_STEP, setup)
            host.finish()
        }
    }

    private companion object {
        const val TAG = "LinuxTerminal"
        const val DEFAULT_SIZE_GB = 8L
        const val GB = 1_000_000_000L
        const val DISK_STEP = 500_000_000L
        const val DISTRIBUTION = "distribution"
        const val VERSION = "version"
        const val NAME = "name"
        const val SIZE = "size"
        const val DOWNLOAD = "download"
        /* The size of the download, when the server does not say it */
        const val UNKNOWN = -2L
        const val USERS = "users"
        const val ADD_USER = "add_user"
        const val AUTO_LOGIN = "auto_login"
        const val ROOT_PASSWORD = "root_password"
        const val IMAGE_INIT = "image_init"
        const val NETWORK = "network"
        /* Releases that are not the stable one of their distribution */
        val DEVELOPMENT = setOf(
            "edge", "snapshot", "unstable", "sisyphus", "forky", "tumbleweed", "10-stream")
    }
}
