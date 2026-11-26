// SPDX-License-Identifier: Apache-2.0

package org.linuxtabp11.linuxcontainer.terminal;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.ServiceManager;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.linuxtabp11.linuxcontainer.ContainerConfig;
import org.linuxtabp11.linuxcontainer.ContainerState;
import org.linuxtabp11.linuxcontainer.ILinuxContainerService;
import org.tukaani.xz.XZInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/**
 * The containers: open a terminal on one, start, stop, delete it, or create a
 * new one from an image of linuxcontainers.org (downloaded, checked,
 * decompressed here and given to linuxcontainerd as a tar stream), whose first
 * start sets up sudo and the user in a terminal tab.
 */
public class ContainersActivity extends Activity {
    private static final String TAG = "LinuxTerminal";
    private static final String SERVICE = "linuxcontainer";
    private static final long DEFAULT_SIZE_GB = 8;

    private ILinuxContainerService mContainers;
    private SessionService mSessions;
    private LinearLayout mList;

    private final ServiceConnection mConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            mSessions = ((SessionService.LocalBinder) binder).getService();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            mSessions = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.containers);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF121212);
        root.setPadding(dp(24), dp(16), dp(24), dp(16));
        TextView title = text(getString(R.string.containers), 24);
        root.addView(title);

        ScrollView scroll = new ScrollView(this);
        mList = new LinearLayout(this);
        mList.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(mList);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        Button create = new Button(this);
        create.setText(R.string.new_container);
        create.setOnClickListener(v -> showCreate());
        root.addView(create);

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
            v.setPadding(i.left + dp(24), i.top + dp(16), i.right + dp(24), i.bottom + dp(16));
            return WindowInsets.CONSUMED;
        });
        setContentView(root);

        IBinder binder = ServiceManager.checkService(SERVICE);
        if (binder == null) {
            mList.addView(text(getString(R.string.containers_off), 16));
            create.setEnabled(false);
            return;
        }
        mContainers = ILinuxContainerService.Stub.asInterface(binder);
        bindService(new Intent(this, SessionService.class), mConnection,
                Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onDestroy() {
        if (mContainers != null) unbindService(mConnection);
        super.onDestroy();
    }

    private void refresh() {
        if (mContainers == null) return;
        background(() -> {
            String[] names = mContainers.listContainers();
            int[] states = new int[names.length];
            for (int i = 0; i < names.length; i++) states[i] = mContainers.getState(names[i]);
            runOnUiThread(() -> {
                mList.removeAllViews();
                if (names.length == 0) mList.addView(text(getString(R.string.no_container), 16));
                for (int i = 0; i < names.length; i++) mList.addView(row(names[i], states[i]));
            });
        });
    }

    private View row(String name, int state) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        LinearLayout label = new LinearLayout(this);
        label.setOrientation(LinearLayout.VERTICAL);
        label.addView(text(name, 18));
        TextView st = text(stateName(state), 14);
        st.setTextColor(0xFFB0BEC5);
        label.addView(st);
        row.addView(label, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        boolean running = state == ContainerState.RUNNING;
        row.addView(button(R.string.open, v -> openTerminal(name, null, null)));
        row.addView(button(running ? R.string.stop : R.string.start, v -> background(() -> {
            if (running) mContainers.stop(name);
            else mContainers.start(name);
            refresh();
        })));
        row.addView(button(R.string.settings, v -> showSettings(name, running)));
        row.addView(button(R.string.delete, v -> confirmDelete(name, running)));
        return row;
    }

    /* Init and limits: the limits apply at once, the init at the next start */
    private void showSettings(String name, boolean running) {
        background(() -> {
            ContainerConfig config = mContainers.getConfig(name);
            runOnUiThread(() -> {
                LinearLayout form = new LinearLayout(this);
                form.setOrientation(LinearLayout.VERTICAL);
                form.setPadding(dp(24), dp(8), dp(24), 0);
                Switch systemd = new Switch(this);
                systemd.setText(R.string.use_systemd);
                systemd.setChecked(config.systemd);
                form.addView(systemd);
                TextView note = text(getString(R.string.use_systemd_summary), 13);
                note.setTextColor(0xFFB0BEC5);
                form.addView(note);
                EditText memory = number(form, R.string.memory_limit, config.memoryMaxBytes >> 20);
                EditText swap = number(form, R.string.swap_limit, config.swapMaxBytes >> 20);
                EditText pids = number(form, R.string.pids_limit, config.pidsMax);
                new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.settings_title, name))
                        .setView(form)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok, (d, w) -> {
                            ContainerConfig c = new ContainerConfig();
                            c.systemd = systemd.isChecked();
                            c.memoryMaxBytes = parse(memory) << 20;
                            c.swapMaxBytes = parse(swap) << 20;
                            c.pidsMax = (int) parse(pids);
                            background(() -> {
                                mContainers.setConfig(name, c);
                                if (running && c.systemd != config.systemd) {
                                    runOnUiThread(() -> new AlertDialog.Builder(this)
                                            .setMessage(R.string.restart_for_init)
                                            .setPositiveButton(android.R.string.ok, null)
                                            .show());
                                }
                            });
                        })
                        .show();
            });
        });
    }

    private EditText number(LinearLayout form, int label, long value) {
        TextView t = text(getString(label), 14);
        t.setPadding(0, dp(12), 0, 0);
        form.addView(t);
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf(value));
        form.addView(e);
        return e;
    }

    private static long parse(EditText e) {
        try {
            return Long.parseLong(e.getText().toString().trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private void confirmDelete(String name, boolean running) {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.delete_title, name))
                .setMessage(R.string.delete_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete, (d, w) -> background(() -> {
                    if (running) mContainers.stop(name);
                    mContainers.deleteContainer(name);
                    refresh();
                }))
                .show();
    }

    /* A tab in the main window, and back to it */
    private void openTerminal(String container, String user, String command) {
        if (mSessions == null) return;
        mSessions.openSession(SessionService.MAIN_WINDOW, container, user, command);
        /* Opened from a terminal window, it is under this one; otherwise, open one */
        if (isTaskRoot()) startActivity(new Intent(this, TerminalActivity.class));
        finish();
    }

    private void showCreate() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(8), dp(24), 0);
        Spinner images = new Spinner(this);
        EditText name = new EditText(this);
        name.setHint(R.string.container_name);
        name.setSingleLine(true);
        EditText size = new EditText(this);
        size.setHint(R.string.container_size);
        size.setInputType(InputType.TYPE_CLASS_NUMBER);
        size.setText(String.valueOf(DEFAULT_SIZE_GB));
        form.addView(images);
        form.addView(name);
        form.addView(size);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.new_container)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.create, null)
                .create();
        dialog.show();
        Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        ok.setEnabled(false);

        background(() -> {
            List<LxcImages.Image> list = LxcImages.list();
            runOnUiThread(() -> {
                ArrayAdapter<LxcImages.Image> adapter = new ArrayAdapter<>(this,
                        android.R.layout.simple_spinner_dropdown_item, list);
                images.setAdapter(adapter);
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).distribution.equals("debian")
                            && list.get(i).release.equals("trixie")) images.setSelection(i);
                }
                images.setOnItemSelectedListener(new android.widget.AdapterView
                        .OnItemSelectedListener() {
                    @Override
                    public void onItemSelected(android.widget.AdapterView<?> p, View v,
                            int pos, long id) {
                        name.setText(list.get(pos).defaultName());
                    }

                    @Override
                    public void onNothingSelected(android.widget.AdapterView<?> p) {
                    }
                });
                ok.setEnabled(true);
            });
        });

        ok.setOnClickListener(v -> {
            LxcImages.Image image = (LxcImages.Image) images.getSelectedItem();
            String n = name.getText().toString().trim();
            long gb;
            try {
                gb = Long.parseLong(size.getText().toString().trim());
            } catch (NumberFormatException e) {
                gb = 0;
            }
            if (image == null || n.isEmpty() || gb < 1) return;
            dialog.dismiss();
            create(image, n, gb << 30);
        });
    }

    private void create(LxcImages.Image image, String name, long sizeBytes) {
        TextView status = text(getString(R.string.downloading, 0), 16);
        status.setPadding(dp(24), dp(16), dp(24), dp(16));
        AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.creating, name))
                .setView(status)
                .setCancelable(false)
                .show();
        File archive = new File(getCacheDir(), "rootfs.tar.xz");
        new Thread(() -> {
            try {
                LxcImages.downloadRootfs(image, archive, (done, total) -> {
                    if (total > 0) {
                        int pct = (int) (done * 100 / total);
                        runOnUiThread(() -> status.setText(getString(R.string.downloading, pct)));
                    }
                });
                runOnUiThread(() -> status.setText(R.string.unpacking));
                unpackInto(archive, name, sizeBytes, status);
                archive.delete();
                runOnUiThread(() -> {
                    progress.dismiss();
                    /* First start: sudo and the user, then the user's shell */
                    openTerminal(name, "root", setupCommand());
                });
            } catch (Exception e) {
                Log.e(TAG, "create " + name, e);
                archive.delete();
                runOnUiThread(() -> {
                    progress.dismiss();
                    new AlertDialog.Builder(this)
                            .setTitle(getString(R.string.create_failed, name))
                            .setMessage(e.getMessage())
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                    refresh();
                });
            }
        }, "LinuxTerminalCreate").start();
    }

    /*
     * xz decompressed here, the tar stream through a pipe to linuxcontainerd.
     * Rewritten on the way in the GNU format: the tar of Android (toybox) knows
     * the long names of pax headers but not their long link targets
     * ("linkpath", Fedora has hard links past 100 characters), which GNU
     * long-link records carry. Extended attributes are dropped: toybox
     * ignores them, and file capabilities cannot be set on Android anyway.
     */
    private void unpackInto(File archive, String name, long sizeBytes, TextView status)
            throws Exception {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        IOException[] failure = new IOException[1];
        Thread writer = new Thread(() -> {
            try (TarArchiveInputStream in = new TarArchiveInputStream(new XZInputStream(
                         new BufferedInputStream(new FileInputStream(archive), 1 << 16)));
                 TarArchiveOutputStream out = new TarArchiveOutputStream(
                         new java.io.BufferedOutputStream(
                                 new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]),
                                 1 << 16))) {
                out.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
                out.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_STAR);
                byte[] buf = new byte[1 << 16];
                long done = 0;
                long shown = 0;
                TarArchiveEntry in_entry;
                while ((in_entry = in.getNextTarEntry()) != null) {
                    TarArchiveEntry e = copyEntry(in_entry);
                    out.putArchiveEntry(e);
                    if (e.isFile() && !e.isLink()) {
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            done += n;
                        }
                    }
                    out.closeArchiveEntry();
                    if (done - shown > (16 << 20)) {
                        shown = done;
                        long mb = done >> 20;
                        runOnUiThread(() -> status.setText(getString(R.string.unpacking_mb, mb)));
                    }
                }
                out.finish();
            } catch (IOException e) {
                failure[0] = e;
            }
        }, "LinuxTerminalUnpack");
        writer.start();
        try {
            mContainers.createContainer(name, pipe[0], sizeBytes);
        } finally {
            /* A failure on the other side ends the writer (EPIPE) */
            pipe[0].close();
            writer.join();
        }
        if (failure[0] != null) throw failure[0];
    }

    /* The same entry, without its pax headers: name, link, mode, owner, times, size */
    private static TarArchiveEntry copyEntry(TarArchiveEntry in) {
        byte type = in.isLink() ? TarConstants.LF_LINK
                : in.isSymbolicLink() ? TarConstants.LF_SYMLINK
                : in.isDirectory() ? TarConstants.LF_DIR
                : in.isCharacterDevice() ? TarConstants.LF_CHR
                : in.isBlockDevice() ? TarConstants.LF_BLK
                : in.isFIFO() ? TarConstants.LF_FIFO
                : TarConstants.LF_NORMAL;
        TarArchiveEntry e = new TarArchiveEntry(in.getName(), type);
        if (in.isLink() || in.isSymbolicLink()) e.setLinkName(in.getLinkName());
        e.setMode(in.getMode());
        e.setUserId(in.getLongUserId());
        e.setGroupId(in.getLongGroupId());
        e.setModTime(in.getModTime());
        if (in.isCharacterDevice() || in.isBlockDevice()) {
            e.setDevMajor(in.getDevMajor());
            e.setDevMinor(in.getDevMinor());
        }
        if (in.isFile() && !in.isLink()) e.setSize(in.getSize());
        return e;
    }

    private String setupCommand() {
        try (InputStream in = getResources().openRawResource(R.raw.setup)) {
            String script = new String(in.readAllBytes());
            return "USER_NAME=" + SessionService.USER + "\n" + script
                    + "\nexec su -l \"$USER_NAME\"\n";
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private String stateName(int state) {
        switch (state) {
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
                runOnUiThread(() -> new AlertDialog.Builder(this)
                        .setMessage(e.getMessage())
                        .setPositiveButton(android.R.string.ok, null)
                        .show());
            }
        }, "LinuxTerminalContainers").start();
    }

    private Button button(int label, View.OnClickListener onClick) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(label);
        b.setOnClickListener(onClick);
        return b;
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        return t;
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }
}
