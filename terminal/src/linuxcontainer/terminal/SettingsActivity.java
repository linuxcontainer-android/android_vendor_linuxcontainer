// SPDX-License-Identifier: Apache-2.0

package linuxcontainer.terminal;

import android.graphics.Insets;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.EditTextPreference;
import androidx.preference.PreferenceFragmentCompat;

import com.google.android.material.appbar.MaterialToolbar;

/** The settings of the Terminal; the windows apply them as they change. */
public class SettingsActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.settings_activity);
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setNavigationOnClickListener(v -> finish());
        View root = findViewById(R.id.settings_root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.settings, new Fragment())
                    .commit();
        }
    }

    public static class Fragment extends PreferenceFragmentCompat {
        /*
         * The containers on or off: the setting of the container service,
         * read and changed through it (off the main thread)
         */
        private void containersSwitch(androidx.preference.SwitchPreferenceCompat on) {
            on.setEnabled(false);
            java.util.concurrent.Executor worker =
                    java.util.concurrent.Executors.newSingleThreadExecutor();
            android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            worker.execute(() -> {
                linuxcontainer.ILinuxContainerService service = ContainerService.get();
                boolean enabled = false;
                try {
                    if (service != null) enabled = service.isEnabled();
                } catch (android.os.RemoteException e) {
                    // no service: the switch stays off and disabled
                }
                boolean checked = enabled;
                main.post(() -> {
                    on.setChecked(checked);
                    on.setEnabled(service != null);
                });
                if (service == null) return;
                main.post(() -> on.setOnPreferenceChangeListener((p, value) -> {
                    boolean want = (Boolean) value;
                    worker.execute(() -> {
                        try {
                            service.setEnabled(want);
                        } catch (android.os.RemoteException | RuntimeException e) {
                            main.post(() -> on.setChecked(!want));
                        }
                    });
                    return true;
                }));
            });
        }

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.terminal_settings, rootKey);
            androidx.preference.SwitchPreferenceCompat on =
                    findPreference(TerminalSettings.CONTAINERS_ENABLED);
            if (on != null) containersSwitch(on);
            EditTextPreference keys = findPreference(TerminalSettings.EXTRA_KEYS);
            if (keys != null) {
                keys.setSummaryProvider(p -> {
                    String v = ((EditTextPreference) p).getText();
                    return v == null || v.trim().isEmpty() ? TerminalSettings.DEFAULT_EXTRA_KEYS : v;
                });
            }
            EditTextPreference user = findPreference(TerminalSettings.USER);
            if (user != null) {
                user.setSummaryProvider(p -> {
                    String v = ((EditTextPreference) p).getText();
                    return v == null || v.trim().isEmpty() ? "user" : v;
                });
            }
        }
    }
}
