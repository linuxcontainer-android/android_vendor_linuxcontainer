// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ServiceManager;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;

import org.linuxtabp11.linuxcontainer.ContainerConfig;
import org.linuxtabp11.linuxcontainer.ContainerState;
import org.linuxtabp11.linuxcontainer.ILinuxContainerCallback;
import org.linuxtabp11.linuxcontainer.ILinuxContainerService;

import java.util.ArrayList;
import java.util.List;

/**
 * The containers: a card each, with its state and its actions (open a
 * terminal on it, start or stop it, its settings, delete it), and a new one
 * from an image of linuxcontainers.org. A container being created shows its
 * progress in its card (and in a notification: the creation runs in
 * SessionService, whatever happens to this screen).
 */
public class ContainersActivity extends AppCompatActivity implements SessionService.Listener {
    private static final String TAG = "LinuxTerminal";
    private static final String SERVICE = "linuxcontainer";
    private static final long DEFAULT_SIZE_GB = 8;

    /** A row: a container, or one being created (CREATION set). */
    private static final class Item {
        String name;
        String distribution;
        int state = ContainerState.STOPPED;
        long used = -1;
        long size = -1;
        SessionService.Creation creation;
    }

    private ILinuxContainerService mContainers;
    private SessionService mSessions;
    private final List<Item> mItems = new ArrayList<>();
    private final Adapter mAdapter = new Adapter();
    private TextView mEmpty;
    private View mRoot;

    private final ILinuxContainerCallback mCallback = new ILinuxContainerCallback.Stub() {
        @Override
        public void onStateChanged(String name, int state) {
            runOnUiThread(() -> refresh());
        }

        @Override
        public void onSessionEnded(int sessionId, int status) {
        }
    };

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            mSessions = ((SessionService.LocalBinder) binder).getService();
            mSessions.addListener(ContainersActivity.this);
            refresh();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mSessions = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.containers_activity);
        mRoot = findViewById(android.R.id.content);
        RecyclerView list = findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(mAdapter);
        mEmpty = findViewById(R.id.empty);
        ExtendedFloatingActionButton create = findViewById(R.id.create);
        create.setOnClickListener(v -> showCreate());

        IBinder binder = ServiceManager.checkService(SERVICE);
        if (binder == null) {
            mEmpty.setText(R.string.containers_off);
            mEmpty.setVisibility(View.VISIBLE);
            create.setVisibility(View.GONE);
            return;
        }
        mContainers = ILinuxContainerService.Stub.asInterface(binder);
        try {
            mContainers.registerCallback(mCallback);
        } catch (Exception e) {
            Log.w(TAG, "registerCallback", e);
        }
        /* Started, so that a creation goes on when this screen goes */
        Intent service = new Intent(this, SessionService.class);
        bindService(service, mConnection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onDestroy() {
        if (mContainers != null) {
            try {
                mContainers.unregisterCallback(mCallback);
            } catch (Exception e) {
                Log.w(TAG, "unregisterCallback", e);
            }
            if (mSessions != null) mSessions.removeListener(this);
            unbindService(mConnection);
        }
        super.onDestroy();
    }

    /* The containers and their states (off the main thread), with the creations */
    private void refresh() {
        if (mContainers == null) return;
        background(() -> {
            String[] names = mContainers.listContainers();
            java.util.Arrays.sort(names);
            List<Item> items = new ArrayList<>();
            for (String name : names) {
                Item item = new Item();
                item.name = name;
                item.state = mContainers.getState(name);
                item.distribution = Distributions.of(this, name);
                try {
                    long[] usage = mContainers.getDiskUsage(name);
                    item.used = usage[0];
                    item.size = usage[1];
                } catch (Exception e) {
                    Log.w(TAG, "getDiskUsage " + name, e);
                }
                items.add(item);
            }
            runOnUiThread(() -> {
                if (mSessions != null) {
                    for (SessionService.Creation c : mSessions.creations()) {
                        Item item = null;
                        for (Item i : items) if (i.name.equals(c.name)) item = i;
                        if (item == null) {
                            item = new Item();
                            item.name = c.name;
                            item.distribution = Distributions.of(this, c.name);
                            items.add(item);
                        }
                        item.creation = c;
                    }
                }
                mItems.clear();
                mItems.addAll(items);
                mAdapter.notifyDataSetChanged();
                mEmpty.setText(R.string.no_container);
                mEmpty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
            });
        });
    }

    /* SessionService.Listener */

    @Override
    public void onSessionsChanged() {
    }

    @Override
    public void onTextChanged(com.termux.terminal.TerminalSession session) {
    }

    @Override
    public void onSessionStartFailed(int window, String message) {
    }

    @Override
    public void onCreationsChanged() {
        refresh();
    }

    @Override
    public void onCreationFailed(String name, String message) {
        Snackbar.make(mRoot, getString(R.string.create_failed, name) + ": " + message,
                Snackbar.LENGTH_LONG).show();
    }

    /* Actions */

    /* A tab in the main window, and back to it */
    private void openTerminal(String container) {
        if (mSessions == null) return;
        mSessions.openSession(SessionService.MAIN_WINDOW, container, null, null);
        /* Opened from a terminal window, it is under this one; otherwise, open one */
        if (isTaskRoot()) startActivity(new Intent(this, TerminalActivity.class));
        finish();
    }

    private void startStop(Item item) {
        boolean running = item.state == ContainerState.RUNNING;
        background(() -> {
            if (running) mContainers.stop(item.name);
            else mContainers.start(item.name);
        });
    }

    private void confirmDelete(Item item) {
        new MaterialAlertDialogBuilder(this)
                .setIcon(R.drawable.ic_delete)
                .setTitle(getString(R.string.delete_title, item.name))
                .setMessage(R.string.delete_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete, (d, w) -> background(() -> {
                    if (item.state == ContainerState.RUNNING) mContainers.stop(item.name);
                    mContainers.deleteContainer(item.name);
                    Distributions.forget(this, item.name);
                    refresh();
                }))
                .show();
    }

    /* Init and limits: the limits apply at once, the init at the next start */
    private void showSettings(Item item) {
        boolean running = item.state == ContainerState.RUNNING;
        background(() -> {
            ContainerConfig config = mContainers.getConfig(item.name);
            runOnUiThread(() -> {
                View form = LayoutInflater.from(this).inflate(R.layout.settings_dialog, null);
                MaterialSwitch systemd = form.findViewById(R.id.systemd);
                EditText memory = form.findViewById(R.id.memory);
                EditText swap = form.findViewById(R.id.swap);
                EditText pids = form.findViewById(R.id.pids);
                systemd.setChecked(config.systemd);
                memory.setText(String.valueOf(config.memoryMaxBytes >> 20));
                swap.setText(String.valueOf(config.swapMaxBytes >> 20));
                pids.setText(String.valueOf(config.pidsMax));
                new MaterialAlertDialogBuilder(this)
                        .setIcon(R.drawable.ic_settings)
                        .setTitle(getString(R.string.settings_title, item.name))
                        .setView(form)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok, (d, w) -> {
                            ContainerConfig c = new ContainerConfig();
                            c.systemd = systemd.isChecked();
                            c.memoryMaxBytes = parse(memory) << 20;
                            c.swapMaxBytes = parse(swap) << 20;
                            c.pidsMax = (int) parse(pids);
                            background(() -> {
                                mContainers.setConfig(item.name, c);
                                if (running && c.systemd != config.systemd) {
                                    runOnUiThread(() -> Snackbar.make(mRoot,
                                            R.string.restart_for_init,
                                            Snackbar.LENGTH_LONG).show());
                                }
                            });
                        })
                        .show();
            });
        });
    }

    /* Releases that are not the stable one of their distribution */
    private static final java.util.Set<String> DEVELOPMENT = java.util.Set.of(
            "edge", "snapshot", "unstable", "sisyphus", "forky", "tumbleweed", "10-stream");

    private void showCreate() {
        View form = LayoutInflater.from(this).inflate(R.layout.create_dialog, null);
        AutoCompleteTextView distributions = form.findViewById(R.id.distribution);
        AutoCompleteTextView versions = form.findViewById(R.id.version);
        com.google.android.material.textfield.TextInputLayout versionLayout =
                form.findViewById(R.id.version_layout);
        EditText name = form.findViewById(R.id.name);
        EditText size = form.findViewById(R.id.size);
        size.setText(String.valueOf(DEFAULT_SIZE_GB));
        LxcImages.Image[] chosen = new LxcImages.Image[1];

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setIcon(R.drawable.ic_add)
                .setTitle(R.string.new_container)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.create, null)
                .create();
        dialog.show();
        Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        ok.setEnabled(false);

        background(() -> {
            /* The images by distribution, the distributions by the name people know */
            java.util.Map<String, List<LxcImages.Image>> byDistribution =
                    new java.util.TreeMap<>((a, b) -> Distributions.name(a)
                            .compareToIgnoreCase(Distributions.name(b)));
            for (LxcImages.Image i : LxcImages.list()) {
                byDistribution.computeIfAbsent(i.distribution, k -> new ArrayList<>()).add(i);
            }
            List<String> ids = new ArrayList<>(byDistribution.keySet());
            List<String> names = new ArrayList<>();
            for (String id : ids) names.add(Distributions.name(id));
            runOnUiThread(() -> {
                distributions.setAdapter(new ArrayAdapter<>(this,
                        android.R.layout.simple_list_item_1, names));
                Runnable[] pickVersion = new Runnable[1];
                java.util.function.Consumer<String> pickDistribution = id -> {
                    List<LxcImages.Image> releases = byDistribution.get(id);
                    List<String> labels = new ArrayList<>();
                    for (LxcImages.Image i : releases) labels.add(i.release);
                    versions.setAdapter(new ArrayAdapter<>(this,
                            android.R.layout.simple_list_item_1, labels));
                    /* The newest stable release */
                    LxcImages.Image best = releases.get(releases.size() - 1);
                    for (LxcImages.Image i : releases) {
                        if (!DEVELOPMENT.contains(i.release.toLowerCase(java.util.Locale.ROOT))) {
                            best = i;
                        }
                    }
                    chosen[0] = best;
                    versions.setText(best.release, false);
                    pickVersion[0].run();
                };
                pickVersion[0] = () -> {
                    LxcImages.Image image = chosen[0];
                    name.setText(freeName(image.defaultName()));
                    versionLayout.setHelperText(getString(R.string.download_size_unknown));
                    new Thread(() -> {
                        long bytes = LxcImages.downloadSize(image);
                        runOnUiThread(() -> {
                            if (chosen[0] != image || bytes < 0) return;
                            versionLayout.setHelperText(getString(R.string.download_size,
                                    android.text.format.Formatter.formatShortFileSize(this, bytes)));
                        });
                    }, "LinuxTerminalSize").start();
                };
                distributions.setOnItemClickListener((p, v, pos, id) ->
                        pickDistribution.accept(ids.get(pos)));
                versions.setOnItemClickListener((p, v, pos, id) -> {
                    String d = chosen[0].distribution;
                    chosen[0] = byDistribution.get(d).get(pos);
                    pickVersion[0].run();
                });
                String first = ids.contains("debian") ? "debian" : ids.get(0);
                distributions.setText(Distributions.name(first), false);
                pickDistribution.accept(first);
                ok.setEnabled(true);
            });
        });

        ok.setOnClickListener(v -> {
            String n = name.getText().toString().trim();
            long gb = parse(size);
            if (chosen[0] == null || n.isEmpty() || gb < 1 || mSessions == null) return;
            dialog.dismiss();
            /* Off this screen: in the service, its progress here and in a notification */
            startForegroundService(new Intent(this, SessionService.class));
            mSessions.createContainer(chosen[0], n, gb << 30);
        });
    }

    /* NAME, or NAME-2, NAME-3...: one no container has */
    private String freeName(String name) {
        for (int n = 1; ; n++) {
            String candidate = n == 1 ? name : name + "-" + n;
            boolean taken = false;
            for (Item i : mItems) taken |= i.name.equals(candidate);
            if (!taken) return candidate;
        }
    }

    private static long parse(EditText e) {
        try {
            return Long.parseLong(e.getText().toString().trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /* State, then the space it takes: "Running · 1.2 GB of 8 GB" */
    private String summary(Item item) {
        if (item.creation != null) return item.creation.status;
        String state = stateName(item);
        if (item.used < 0) return state;
        return getString(R.string.state_and_usage, state,
                android.text.format.Formatter.formatShortFileSize(this, item.used),
                android.text.format.Formatter.formatShortFileSize(this, item.size));
    }

    private String stateName(Item item) {
        switch (item.state) {
            case ContainerState.RUNNING:
                return getString(R.string.state_running);
            case ContainerState.STARTING:
                return getString(R.string.state_starting);
            case ContainerState.STOPPING:
                return getString(R.string.state_stopping);
            case ContainerState.ERROR:
                return getString(R.string.state_error);
            default:
                return getString(R.string.state_stopped);
        }
    }

    interface Task {
        void run() throws Exception;
    }

    private void background(Task task) {
        new Thread(() -> {
            try {
                task.run();
            } catch (Exception e) {
                Log.e(TAG, "containers", e);
                runOnUiThread(() -> Snackbar.make(mRoot,
                        e.getMessage() != null ? e.getMessage() : e.toString(),
                        Snackbar.LENGTH_LONG).show());
            }
        }, "LinuxTerminalContainers").start();
    }

    /* The cards */

    private static final class Holder extends RecyclerView.ViewHolder {
        final TextView avatar;
        final TextView name;
        final TextView state;
        final LinearProgressIndicator progress;
        final View actions;
        final MaterialButton open;
        final MaterialButton startStop;
        final MaterialButton settings;
        final MaterialButton delete;

        Holder(View v) {
            super(v);
            avatar = v.findViewById(R.id.avatar);
            name = v.findViewById(R.id.name);
            state = v.findViewById(R.id.state);
            progress = v.findViewById(R.id.progress);
            actions = v.findViewById(R.id.actions);
            open = v.findViewById(R.id.open);
            startStop = v.findViewById(R.id.start_stop);
            settings = v.findViewById(R.id.settings);
            delete = v.findViewById(R.id.delete);
        }
    }

    private final class Adapter extends RecyclerView.Adapter<Holder> {
        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.container_item, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            Item item = mItems.get(position);
            h.name.setText(item.name);
            h.state.setText(summary(item));
            /* The initial of the distribution, in its color */
            String d = item.distribution;
            h.avatar.setText((d != null ? Distributions.name(d) : item.name)
                    .substring(0, 1).toUpperCase(java.util.Locale.ROOT));
            h.avatar.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                    Distributions.color(d)));
            h.avatar.setContentDescription(d != null ? Distributions.name(d) : null);
            boolean creating = item.creation != null;
            h.progress.setVisibility(creating ? View.VISIBLE : View.GONE);
            if (creating) {
                h.progress.setIndeterminate(item.creation.percent < 0);
                if (item.creation.percent >= 0) h.progress.setProgress(item.creation.percent);
            }
            h.actions.setVisibility(creating ? View.GONE : View.VISIBLE);
            boolean running = item.state == ContainerState.RUNNING;
            boolean busy = item.state == ContainerState.STARTING
                    || item.state == ContainerState.STOPPING;
            h.startStop.setIconResource(running ? R.drawable.ic_stop : R.drawable.ic_play);
            String label = getString(running ? R.string.stop : R.string.start);
            h.startStop.setContentDescription(label);
            h.startStop.setTooltipText(label);
            h.startStop.setEnabled(!busy);
            h.open.setOnClickListener(v -> openTerminal(item.name));
            h.startStop.setOnClickListener(v -> startStop(item));
            h.settings.setOnClickListener(v -> showSettings(item));
            h.delete.setOnClickListener(v -> confirmDelete(item));
            h.itemView.setOnClickListener(creating ? null : v -> openTerminal(item.name));
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }
    }
}
