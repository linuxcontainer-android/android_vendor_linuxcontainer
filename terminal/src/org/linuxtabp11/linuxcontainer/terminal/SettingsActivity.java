// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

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
        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            setPreferencesFromResource(R.xml.terminal_settings, rootKey);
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
