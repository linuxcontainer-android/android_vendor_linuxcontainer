// SPDX-License-Identifier: Apache-2.0

package linuxcontainer.terminal;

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
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;

import linuxcontainer.ContainerConfig;
import linuxcontainer.ContainerState;
import linuxcontainer.ILinuxContainerCallback;
import linuxcontainer.ILinuxContainerService;

import java.util.ArrayList;
import java.util.List;

/**
 * The containers, the first tab of every terminal window (it cannot be
 * closed): a card each, with its state and its actions (open a terminal on
 * it, start or stop it, its settings, delete it), and a new one from an image
 * of linuxcontainers.org. A container being created shows its progress in its
 * card (and in a notification: the creation runs in SessionService).
 */
final class ContainersPanel {
    private static final String TAG = "LinuxTerminal";
    private static final long DEFAULT_SIZE_GB = 8;
    /* Sizes in decimal GB, as Android shows them (Formatter) */
    private static final long GB = 1_000_000_000L;

    /** The window the panel is in. */
    interface Host {
        /** The sessions service, or null until bound. */
        SessionService sessions();

        /** A tab of this window on a container. */
        void openTerminal(String container);
    }

    /** A row: a container, or one being created (CREATION set). */
    private static final class Item {
        String name;
        String distribution;
        int state = ContainerState.STOPPED;
        long used = -1;
        long size = -1;
        SessionService.Creation creation;
        boolean resizing;
    }

    private final AppCompatActivity mActivity;
    private final Host mHost;
    private final View mRoot;
    private ILinuxContainerService mContainers;
    private final List<Item> mItems = new ArrayList<>();
    /* Containers whose filesystem is being resized */
    private final java.util.Set<String> mResizing = new java.util.HashSet<>();
    private final Adapter mAdapter = new Adapter();
    private final TextView mEmpty;
    private View mCreate;
    private View mTurnOn;
    private boolean mDestroyed;

    private final ILinuxContainerCallback mCallback = new ILinuxContainerCallback.Stub() {
        @Override
        public void onStateChanged(String name, int state) {
            mActivity.runOnUiThread(() -> refresh());
        }

        @Override
        public void onSessionEnded(int sessionId, int status) {
        }
    };

    ContainersPanel(AppCompatActivity activity, Host host) {
        mActivity = activity;
        mHost = host;
        mRoot = LayoutInflater.from(activity).inflate(R.layout.containers_panel, null);
        RecyclerView list = mRoot.findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(activity));
        list.setAdapter(mAdapter);
        mEmpty = mRoot.findViewById(R.id.empty);
        ExtendedFloatingActionButton create = mRoot.findViewById(R.id.create);
        create.setOnClickListener(v -> showCreate());

        mCreate = create;
        mTurnOn = mRoot.findViewById(R.id.turn_on);
        mTurnOn.setOnClickListener(v -> turnOn());

        mCreate.setVisibility(View.GONE);
        background(() -> {
            ILinuxContainerService service = ContainerService.get();
            boolean on = false;
            try {
                if (service != null) {
                    service.registerCallback(mCallback);
                    on = service.isEnabled();
                }
            } catch (Exception e) {
                Log.w(TAG, "container service", e);
            }
            boolean enabled = on;
            mActivity.runOnUiThread(() -> {
                mContainers = service;
                if (mDestroyed) {
                    destroy();
                    return;
                }
                if (service == null) {
                    mEmpty.setText(R.string.containers_unavailable);
                    mEmpty.setVisibility(View.VISIBLE);
                } else if (!enabled) {
                    showOff();
                } else {
                    mCreate.setVisibility(View.VISIBLE);
                    refresh();
                }
            });
        });
    }

    /* The containers off: say so, and offer to turn them on */
    private void showOff() {
        mEmpty.setText(R.string.containers_off);
        mEmpty.setVisibility(View.VISIBLE);
        mCreate.setVisibility(View.GONE);
        mTurnOn.setVisibility(View.VISIBLE);
        mTurnOn.setEnabled(true);
    }

    /* On: the setting of the service; then the list */
    private void turnOn() {
        if (mContainers == null) return;
        mTurnOn.setEnabled(false);
        background(() -> {
            String error = null;
            try {
                mContainers.setEnabled(true);
            } catch (Exception e) {
                Log.w(TAG, "setEnabled", e);
                error = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            String failed = error;
            mActivity.runOnUiThread(() -> {
                if (failed != null) {
                    /* Say why: a firmware with an older policy, for one */
                    showOff();
                    mEmpty.setText(failed);
                    return;
                }
                mTurnOn.setVisibility(View.GONE);
                mCreate.setVisibility(View.VISIBLE);
                mEmpty.setVisibility(View.GONE);
                refresh();
            });
        });
    }

    View view() {
        return mRoot;
    }

    void destroy() {
        mDestroyed = true;
        ILinuxContainerService service = mContainers;
        if (service == null) return;
        background(() -> {
            try {
                service.unregisterCallback(mCallback);
            } catch (Exception e) {
                Log.w(TAG, "unregisterCallback", e);
            }
        });
    }

    /* The containers and their states (off the main thread), with the creations */
    void refresh() {
        if (mContainers == null) return;
        background(() -> {
            String[] names = mContainers.listContainers();
            java.util.Arrays.sort(names);
            LauncherShortcuts.containersChanged(mActivity, java.util.Arrays.asList(names));
            List<Item> items = new ArrayList<>();
            for (String name : names) {
                Item item = new Item();
                item.name = name;
                item.state = mContainers.getState(name);
                item.distribution = Distributions.of(mActivity, name);
                try {
                    long[] usage = mContainers.getDiskUsage(name);
                    item.used = usage[0];
                    item.size = usage[1];
                } catch (Exception e) {
                    Log.w(TAG, "getDiskUsage " + name, e);
                }
                items.add(item);
            }
            mActivity.runOnUiThread(() -> {
                if (mHost.sessions() != null) {
                    for (SessionService.Creation c : mHost.sessions().creations()) {
                        Item item = null;
                        for (Item i : items) if (i.name.equals(c.name)) item = i;
                        if (item == null) {
                            item = new Item();
                            item.name = c.name;
                            item.distribution = Distributions.of(mActivity, c.name);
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

    /* From the window (it listens to SessionService) */

    void onCreationsChanged() {
        refresh();
    }

    void onCreationFailed(String name, String message) {
        Snackbar.make(mRoot, mActivity.getString(R.string.create_failed, name) + ": " + message,
                Snackbar.LENGTH_LONG).show();
    }

    /* Actions */

    private void openTerminal(String container) {
        mHost.openTerminal(container);
    }

    private void startStop(Item item) {
        boolean running = item.state == ContainerState.RUNNING;
        background(() -> {
            if (running) mContainers.stop(item.name);
            else mContainers.start(item.name);
        });
    }

    private void confirmDelete(Item item) {
        new MaterialAlertDialogBuilder(mActivity)
                .setIcon(R.drawable.ic_delete)
                .setTitle(mActivity.getString(R.string.delete_title, item.name))
                .setMessage(R.string.delete_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete, (d, w) -> background(() -> {
                    if (item.state == ContainerState.RUNNING) mContainers.stop(item.name);
                    mContainers.deleteContainer(item.name);
                    Distributions.forget(mActivity, item.name);
                    refresh();
                }))
                .show();
    }

    /* Init and limits: the limits apply at once, the init at the next start */
    private void showSettings(Item item) {
        boolean running = item.state == ContainerState.RUNNING;
        background(() -> {
            ContainerConfig config = mContainers.getConfig(item.name);
            mActivity.runOnUiThread(() -> {
                View form = LayoutInflater.from(mActivity).inflate(R.layout.settings_dialog, null);
                MaterialSwitch imageInit = form.findViewById(R.id.image_init);
                EditText memory = form.findViewById(R.id.memory);
                EditText swap = form.findViewById(R.id.swap);
                EditText pids = form.findViewById(R.id.pids);
                imageInit.setChecked(config.imageInit);
                memory.setText(String.valueOf(config.memoryMaxBytes >> 20));
                swap.setText(String.valueOf(config.swapMaxBytes >> 20));
                pids.setText(String.valueOf(config.pidsMax));
                /* The size of the filesystem: with the container stopped */
                EditText disk = form.findViewById(R.id.disk);
                com.google.android.material.textfield.TextInputLayout diskLayout =
                        form.findViewById(R.id.disk_layout);
                long gb = Math.max(1, Math.round(item.size / (double) GB));
                disk.setText(item.size > 0 ? String.valueOf(gb) : "");
                boolean stopped = item.state == ContainerState.STOPPED
                        || item.state == ContainerState.ERROR;
                disk.setEnabled(stopped && item.size > 0);
                if (!stopped) diskLayout.setHelperText(
                        mActivity.getString(R.string.disk_size_stop_first));
                new MaterialAlertDialogBuilder(mActivity)
                        .setIcon(R.drawable.ic_settings)
                        .setTitle(mActivity.getString(R.string.settings_title, item.name))
                        .setView(form)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok, (d, w) -> {
                            ContainerConfig c = new ContainerConfig();
                            c.imageInit = imageInit.isChecked();
                            c.memoryMaxBytes = parse(memory) << 20;
                            c.swapMaxBytes = parse(swap) << 20;
                            c.pidsMax = (int) parse(pids);
                            long newGb = parse(disk);
                            if (disk.isEnabled() && newGb > 0 && newGb != gb) resize(item, newGb);
                            background(() -> {
                                mContainers.setConfig(item.name, c);
                                if (running && c.imageInit != config.imageInit) {
                                    mActivity.runOnUiThread(() -> Snackbar.make(mRoot,
                                            R.string.restart_for_init,
                                            Snackbar.LENGTH_LONG).show());
                                }
                            });
                        })
                        .show();
            });
        });
    }

    /*
     * The filesystem of a stopped container to SIZE GB: not smaller than its
     * files (the service checks it too, against the filesystem itself)
     */
    private void resize(Item item, long gb) {
        long bytes = gb * GB;
        if (item.used > 0 && bytes < item.used) {
            Snackbar.make(mRoot, mActivity.getString(R.string.disk_size_too_small,
                    android.text.format.Formatter.formatShortFileSize(mActivity, item.used)),
                    Snackbar.LENGTH_LONG).show();
            return;
        }
        mResizing.add(item.name);
        refresh();
        background(() -> {
            try {
                mContainers.resizeContainer(item.name, bytes);
            } finally {
                mActivity.runOnUiThread(() -> {
                    mResizing.remove(item.name);
                    refresh();
                });
            }
        });
    }

    /* Releases that are not the stable one of their distribution */
    private static final java.util.Set<String> DEVELOPMENT = java.util.Set.of(
            "edge", "snapshot", "unstable", "sisyphus", "forky", "tumbleweed", "10-stream");

    private void showCreate() {
        View form = LayoutInflater.from(mActivity).inflate(R.layout.create_dialog, null);
        AutoCompleteTextView distributions = form.findViewById(R.id.distribution);
        AutoCompleteTextView versions = form.findViewById(R.id.version);
        com.google.android.material.textfield.TextInputLayout versionLayout =
                form.findViewById(R.id.version_layout);
        EditText name = form.findViewById(R.id.name);
        EditText size = form.findViewById(R.id.size);
        size.setText(String.valueOf(DEFAULT_SIZE_GB));
        LxcImages.Image[] chosen = new LxcImages.Image[1];

        AlertDialog dialog = new MaterialAlertDialogBuilder(mActivity)
                .setIcon(R.drawable.ic_add)
                .setTitle(R.string.new_container)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.create, null)
                .create();
        dialog.show();
        Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        ok.setEnabled(false);
        View loading = form.findViewById(R.id.loading);
        View fields = form.findViewById(R.id.fields);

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
            mActivity.runOnUiThread(() -> {
                distributions.setAdapter(new ArrayAdapter<>(mActivity,
                        android.R.layout.simple_list_item_1, names));
                Runnable[] pickVersion = new Runnable[1];
                java.util.function.Consumer<String> pickDistribution = id -> {
                    List<LxcImages.Image> releases = byDistribution.get(id);
                    List<String> labels = new ArrayList<>();
                    for (LxcImages.Image i : releases) labels.add(i.release);
                    versions.setAdapter(new ArrayAdapter<>(mActivity,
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
                    versionLayout.setHelperText(mActivity.getString(R.string.download_size_unknown));
                    new Thread(() -> {
                        long bytes = LxcImages.downloadSize(image);
                        mActivity.runOnUiThread(() -> {
                            if (chosen[0] != image || bytes < 0) return;
                            versionLayout.setHelperText(mActivity.getString(R.string.download_size,
                                    android.text.format.Formatter.formatShortFileSize(mActivity, bytes)));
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
                loading.setVisibility(View.GONE);
                fields.setVisibility(View.VISIBLE);
                ok.setEnabled(true);
            });
        });

        ok.setOnClickListener(v -> {
            String n = name.getText().toString().trim();
            long gb = parse(size);
            if (chosen[0] == null || n.isEmpty() || gb < 1 || mHost.sessions() == null) return;
            dialog.dismiss();
            /* Off this screen: in the service, its progress here and in a notification */
            mActivity.startForegroundService(new Intent(mActivity, SessionService.class));
            mHost.sessions().createContainer(chosen[0], n, gb * GB);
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

    /* The state, or what is being done to it */
    private String summary(Item item) {
        if (item.creation != null) return item.creation.status;
        if (item.resizing) return mActivity.getString(R.string.state_resizing);
        return stateName(item);
    }

    /* The color of the dot of a state */
    private int stateColor(Item item) {
        if (item.creation != null || item.resizing) return 0xFFFFA000;
        switch (item.state) {
            case ContainerState.RUNNING:
                return 0xFF43A047;
            case ContainerState.STARTING:
            case ContainerState.STOPPING:
                return 0xFFFFA000;
            case ContainerState.ERROR:
                return 0xFFE53935;
            default:
                return 0xFF9E9E9E;
        }
    }

    private String stateName(Item item) {
        switch (item.state) {
            case ContainerState.RUNNING:
                return mActivity.getString(R.string.state_running);
            case ContainerState.STARTING:
                return mActivity.getString(R.string.state_starting);
            case ContainerState.STOPPING:
                return mActivity.getString(R.string.state_stopping);
            case ContainerState.ERROR:
                return mActivity.getString(R.string.state_error);
            default:
                return mActivity.getString(R.string.state_stopped);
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
                mActivity.runOnUiThread(() -> Snackbar.make(mRoot,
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
        final android.widget.ImageView stateDot;
        final LinearProgressIndicator progress;
        final View usageRow;
        final LinearProgressIndicator usage;
        final TextView usageText;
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
            stateDot = v.findViewById(R.id.state_dot);
            progress = v.findViewById(R.id.progress);
            usageRow = v.findViewById(R.id.usage_row);
            usage = v.findViewById(R.id.usage);
            usageText = v.findViewById(R.id.usage_text);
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
            item.resizing = mResizing.contains(item.name);
            h.state.setText(summary(item));
            h.stateDot.setImageTintList(
                    android.content.res.ColorStateList.valueOf(stateColor(item)));
            /* The initial of the distribution, in its color */
            String d = item.distribution;
            h.avatar.setText((d != null ? Distributions.name(d) : item.name)
                    .substring(0, 1).toUpperCase(java.util.Locale.ROOT));
            h.avatar.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                    Distributions.color(d)));
            h.avatar.setContentDescription(d != null ? Distributions.name(d) : null);
            boolean creating = item.creation != null || item.resizing;
            h.progress.setVisibility(creating ? View.VISIBLE : View.GONE);
            if (item.creation != null) {
                h.progress.setIndeterminate(item.creation.percent < 0);
                if (item.creation.percent >= 0) h.progress.setProgress(item.creation.percent);
            } else if (item.resizing) {
                h.progress.setIndeterminate(true);
            }
            h.actions.setVisibility(creating ? View.GONE : View.VISIBLE);
            boolean known = !creating && item.used >= 0 && item.size > 0;
            h.usageRow.setVisibility(known ? View.VISIBLE : View.GONE);
            if (known) {
                h.usage.setProgress((int) Math.min(1000, item.used * 1000 / item.size));
                h.usageText.setText(mActivity.getString(R.string.usage_of,
                        android.text.format.Formatter.formatShortFileSize(mActivity, item.used),
                        android.text.format.Formatter.formatShortFileSize(mActivity, item.size)));
            }
            boolean running = item.state == ContainerState.RUNNING;
            boolean busy = item.state == ContainerState.STARTING
                    || item.state == ContainerState.STOPPING;
            h.startStop.setIconResource(running ? R.drawable.ic_stop : R.drawable.ic_play);
            String label = mActivity.getString(running ? R.string.stop : R.string.start);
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
