package com.pocketnt.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.text.format.Formatter;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicBoolean;

/** File pickers own the URI grants; the operation stays in this activity until it finishes or cancels. */
public final class SnapshotActivity extends Activity {
    static final int REQUEST = 19;
    private static final int EXPORT = 20, IMPORT = 21;
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static SnapshotActivity current;
    static boolean busy() { return BUSY.get(); }
    static void abandon() { if (current != null) current.cancelled = true; }
    private final Handler main = new Handler(Looper.getMainLooper());
    private Session session;
    private TextView status;
    private ProgressBar progress;
    private Button export, restore, cancel;
    private volatile boolean cancelled, working;
    private long shown;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        session = Session.get(this);
        setTitle(R.string.snapshot_title);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int side = Math.max(dp(24), (getResources().getDisplayMetrics().widthPixels - dp(640)) / 2);
        body.setPadding(side, dp(24), side, dp(24));
        TextView title = text(getString(R.string.snapshot_title));
        title.setTextSize(25);
        title.setAccessibilityHeading(true);
        body.addView(title);
        body.addView(text(getString(R.string.snapshot_about)));
        export = button(R.string.snapshot_export, this::pickExport);
        restore = button(R.string.snapshot_import, this::pickImport);
        body.addView(export);
        body.addView(restore);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setVisibility(View.GONE);
        body.addView(progress);
        status = text("");
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(status);
        cancel = button(R.string.cancel, () -> {
            if (working) { cancelled = true; status.setText(R.string.snapshot_cancelling); }
            else finish();
        });
        body.addView(cancel);
        scroll.addView(body);
        setContentView(scroll);
        controls();
        if (busy()) status.setText(R.string.snapshot_busy);
    }

    private void controls() {
        export.setEnabled(!busy() && session.kernel.installed());
        restore.setEnabled(!busy());
        cancel.setEnabled(true);
        cancel.setText(working ? R.string.cancel : R.string.back);
        progress.setVisibility(working ? View.VISIBLE : View.GONE);
    }

    private void pickExport() {
        String name = "Windows-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm")) + SnapshotArchive.EXTENSION;
        pick(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(SnapshotArchive.MIME).putExtra(Intent.EXTRA_TITLE, name), EXPORT);
    }

    private void pickImport() {
        pick(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), IMPORT);
    }

    private void pick(Intent intent, int request) {
        try { startActivityForResult(intent, request); }
        catch (ActivityNotFoundException e) { status.setText(R.string.error_no_chooser); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null || busy()) return;
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) {
            status.setText(R.string.error_open);
            return;
        }
        if (request == EXPORT) {
            // An output on C: would become part of itself and change during the copy.
            if ((getPackageName() + ".documents").equals(uri.getAuthority()) || (getPackageName() + ".files").equals(uri.getAuthority())) {
                removeOutput(uri);
                status.setText(R.string.snapshot_outside);
                return;
            }
            confirm(uri, false);
        } else if (request == IMPORT) confirm(uri, true);
    }

    private void confirm(Uri uri, boolean importing) {
        SharedPreferences prefs = getSharedPreferences("app", MODE_PRIVATE);
        boolean terms = importing && !prefs.getBoolean("terms accepted", false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(12), dp(24), 0);
        ScrollView confirmation = new ScrollView(this);
        confirmation.addView(body);
        body.addView(text(getString(importing ? R.string.snapshot_restore_about : R.string.snapshot_save_about)));
        CheckBox license = new CheckBox(this);
        if (terms) {
            body.addView(text(getString(R.string.agree_windows)));
            license.setText(R.string.agree_box);
            body.addView(license);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(importing ? R.string.snapshot_import : R.string.snapshot_export)
                .setView(confirmation).setPositiveButton(importing ? R.string.snapshot_import : R.string.snapshot_export, null)
                .setNegativeButton(R.string.cancel, (d, w) -> { if (!importing) removeOutput(uri); })
                .setOnCancelListener(d -> { if (!importing) removeOutput(uri); });
        if (terms) builder.setNeutralButton(R.string.agree_read, null);
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> {
            if (terms) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> Help.open(this, "https://www.microsoft.com/useterms"));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (terms && !license.isChecked()) {
                    license.setError(getString(R.string.agree_first));
                    return;
                }
                if (terms) prefs.edit().putBoolean("terms accepted", true).apply();
                dialog.dismiss();
                begin(uri, importing);
            });
        });
        dialog.show();
    }

    private boolean update(long at, long total, String path) {
        if (cancelled) return false;
        long now = System.nanoTime();
        if (now - shown > 250_000_000L || at == total && path.isEmpty()) {
            shown = now;
            int amount = total == 0 ? 0 : (int)(1000.0 * at / total);
            String label = total == 0 ? getString(R.string.snapshot_scan) :
                    Formatter.formatFileSize(this, at) + " / " + Formatter.formatFileSize(this, total);
            main.post(() -> {
                if (isDestroyed() || !working) return;
                progress.setIndeterminate(total == 0);
                progress.setProgress(amount);
                status.setText(label + (path.isEmpty() ? "" : "\n" + path));
            });
            SessionService.progress(this, amount / 10, R.string.snapshot_title);
        }
        return !cancelled;
    }

    private void begin(Uri uri, boolean importing) {
        if (!BUSY.compareAndSet(false, true)) { status.setText(R.string.snapshot_busy); return; }
        current = this;
        working = true;
        cancelled = false;
        controls();
        status.setText(R.string.snapshot_stopping);
        // All session starts, including monitor auto-connect, are gated by BUSY before stopping the guest.
        session.stop();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        SessionService.startSetup(this);
        new Thread(() -> {
            PowerManager.WakeLock awake = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketNT:snapshot");
            boolean ok = false;
            String why = null;
            File stage = new File(getFilesDir(), "rootfs.snapshot-stage");
            try {
                awake.acquire(6 * 3600 * 1000L);
                session.kernel.quiesce();
                if (importing) {
                    Kernel.deleteTree(stage);
                    if (!stage.mkdir()) throw new IOException("Cannot create a separate Windows copy");
                    SnapshotArchive.Info info;
                    try (InputStream input = getContentResolver().openInputStream(uri)) {
                        if (input == null) throw new IOException(getString(R.string.error_open));
                        info = SnapshotArchive.read(input, stage, this::update);
                    }
                    if (cancelled) throw new InterruptedException();
                    main.post(() -> { if (!isDestroyed()) { cancel.setEnabled(false); status.setText(R.string.snapshot_applying); } });
                    session.kernel.restoreRoot(stage);
                    getSharedPreferences("app", MODE_PRIVATE).edit().putString("windows version", info.version())
                            .putString("windows language", info.language()).apply();
                } else {
                    SharedPreferences prefs = getSharedPreferences("app", MODE_PRIVATE);
                    try (OutputStream output = getContentResolver().openOutputStream(uri, "wt")) {
                        if (output == null) throw new IOException(getString(R.string.error_open));
                        SnapshotArchive.write(session.kernel.root(), output, prefs.getString("windows version", "Windows"),
                                prefs.getString("windows language", ""), this::update);
                    }
                }
                ok = true;
            } catch (InterruptedException e) {
                why = getString(R.string.snapshot_cancelled);
            } catch (IOException | RuntimeException e) {
                Log.w(Kernel.TAG, "Windows snapshot", e);
                why = getString(R.string.snapshot_failed, e.getMessage());
            } finally {
                if (importing && stage.exists()) Kernel.deleteTree(stage);
                if (!ok && !importing) removeOutput(uri);
                if (awake.isHeld()) awake.release();
            }
            boolean success = ok;
            String message = why;
            main.post(() -> {
                if (current == this) current = null;
                working = false;
                BUSY.set(false);
                SessionService.stop(this);
                if (isDestroyed()) return;
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                controls();
                if (success) status.setText(importing ? R.string.snapshot_restored : R.string.snapshot_saved);
                if (!success) { status.setText(message); return; }
                AlertDialog.Builder done = new AlertDialog.Builder(this).setTitle(R.string.snapshot_title)
                        .setMessage(importing ? R.string.snapshot_restored : R.string.snapshot_saved)
                        .setPositiveButton(R.string.ready_open, (d, w) -> finish());
                if (!importing) done.setNeutralButton(R.string.snapshot_share, (d, w) -> share(uri));
                done.show();
            });
        }, "pocketnt-snapshot").start();
    }

    private void removeOutput(Uri uri) {
        try { DocumentsContract.deleteDocument(getContentResolver(), uri); }
        catch (IOException | RuntimeException e) { Log.i(Kernel.TAG, "Cannot remove incomplete snapshot", e); }
    }

    private void share(Uri uri) {
        Intent intent = new Intent(Intent.ACTION_SEND).setType(SnapshotArchive.MIME).putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri("Windows snapshot", uri));
        try { startActivity(Intent.createChooser(intent, getString(R.string.snapshot_share))); }
        catch (ActivityNotFoundException e) { status.setText(R.string.error_no_chooser); }
    }

    @Override public void onBackPressed() {
        if (working) { cancelled = true; status.setText(R.string.snapshot_cancelling); }
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (working) cancelled = true;
        super.onDestroy();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView text(String value) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(16);
        view.setPadding(0, dp(8), 0, dp(8));
        return view;
    }
    private Button button(int label, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(v -> action.run());
        return button;
    }
}
