// SPDX-License-Identifier: Apache-2.0
package linuxcontainer.terminal

import android.os.Bundle
import android.os.RemoteException
import android.view.View
import android.view.WindowInsets
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The settings of the Terminal; the windows apply them as they change. */
class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_activity)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        findViewById<View>(R.id.settings_root).setOnApplyWindowInsetsListener { v, insets ->
            val i = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            WindowInsets.CONSUMED
        }
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction().replace(R.id.settings, Fragment()).commit()
        }
    }

    class Fragment : PreferenceFragmentCompat() {
        /*
         * The containers on or off: the setting of the container service,
         * read and changed through it (off the main thread)
         */
        private fun containersSwitch(on: SwitchPreferenceCompat) {
            on.isEnabled = false
            lifecycleScope.launch {
                val (service, enabled) = withContext(Dispatchers.IO) {
                    val service = ContainerService.get()
                    service to try {
                        service?.isEnabled ?: false
                    } catch (e: RemoteException) {
                        false  // no service: the switch stays off and disabled
                    }
                }
                on.isChecked = enabled
                on.isEnabled = service != null
                service ?: return@launch
                on.setOnPreferenceChangeListener { _, value ->
                    val want = value as Boolean
                    lifecycleScope.launch {
                        val done = withContext(Dispatchers.IO) {
                            try {
                                service.setEnabled(want)
                                true
                            } catch (e: Exception) {
                                false
                            }
                        }
                        if (!done) on.isChecked = !want
                    }
                    true
                }
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.terminal_settings, rootKey)
            findPreference<SwitchPreferenceCompat>(TerminalSettings.CONTAINERS_ENABLED)
                ?.let { containersSwitch(it) }
            findPreference<EditTextPreference>(TerminalSettings.EXTRA_KEYS)?.setSummaryProvider {
                (it as EditTextPreference).text?.takeIf { v -> v.isNotBlank() }
                    ?: TerminalSettings.DEFAULT_EXTRA_KEYS
            }
            findPreference<EditTextPreference>(TerminalSettings.USER)?.setSummaryProvider {
                (it as EditTextPreference).text?.takeIf { v -> v.isNotBlank() } ?: "user"
            }
        }
    }
}
