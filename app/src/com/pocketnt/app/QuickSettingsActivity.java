package com.pocketnt.app;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A host panel opened by the Windows taskbar. No Windows radio drivers or background scanning. */
public final class QuickSettingsActivity extends Activity {
    private static final int PERMISSIONS = 71, ADD_WIFI = 72, ENABLE_BLUETOOTH = 73;
    private static final int INK = 0xfff5f5f5, MUTED = 0xffc7c7c7, ACCENT = 0xff4cc2ff;

    static void show(Context from, int page, ScanResult network, boolean configure) {
        Intent intent = new Intent(from, QuickSettingsActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra("page", page).putExtra("network", network).putExtra("configure", configure);
        try {
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
            from.startActivity(intent, options.toBundle());
        } catch (ActivityNotFoundException | SecurityException | IllegalArgumentException e) {
            try { from.startActivity(intent); }
            catch (ActivityNotFoundException | SecurityException ignored) {
                Toast.makeText(from, R.string.qs_unavailable, Toast.LENGTH_LONG).show();
            }
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiManager wifi;
    private BluetoothAdapter bluetooth;
    private ConnectivityManager connections;
    private AudioManager audio;
    private LinearLayout body, wifiList, bluetoothList;
    private TextView message, battery, vpnStatus;
    private Button wifiTile, bluetoothTile, vpnTile, airplaneTile;
    private SeekBar volume;
    private int page, wifiMessage = R.string.qs_wifi_hint;
    private boolean registered, networkRegistered, ownDiscovery, searching;
    private Runnable pending;
    private BluetoothLeScanner leScanner;
    private final Map<String, BluetoothDevice> devices = new LinkedHashMap<>();
    private final Map<String, String> deviceNames = new LinkedHashMap<>();

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setFinishOnTouchOutside(true);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        wifi = getApplicationContext().getSystemService(WifiManager.class);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        bluetooth = manager == null ? null : manager.getAdapter();
        connections = getSystemService(ConnectivityManager.class);
        audio = getSystemService(AudioManager.class);
        page = state == null ? getIntent().getIntExtra("page", 0) : state.getInt("page", 0);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setClipToPadding(false);
        scroll.setClipToOutline(true);
        scroll.setBackground(background(0xff242424));
        scroll.addView(body);
        setContentView(scroll);
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getWindow().setGravity(Gravity.BOTTOM | Gravity.END);
        render();
        if (state == null) requested(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        stopDiscovery();
        setIntent(intent);
        page = intent.getIntExtra("page", 0);
        render();
        requested(intent);
    }

    private void requested(Intent intent) {
        ScanResult network = intent.getParcelableExtra("network");
        if (page == 1 && network != null) chooseNetwork(network);
        if (page == 3 && intent.getBooleanExtra("configure", false) && Build.VERSION.SDK_INT >= 30) configureVpn();
    }

    private ScrollView scroll;
    private float scale;
    private void sizeWindow() {
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        Session session = Session.get(this);
        Link link = session.link();
        android.graphics.Bitmap frame = link == null ? null : link.frame();
        float unit = metrics.density;
        if (frame != null && session.dpi() > 0) {
            unit = session.dpi() / 96f * Math.min(metrics.widthPixels / (float) frame.getWidth(),
                    metrics.heightPixels / (float) frame.getHeight());
        }
        int offset = Math.round(unit * 44);
        scale = Math.max(1f, Math.min(metrics.density, Math.max(unit, metrics.density * .68f)));
        scale = Math.min(scale, Math.min(metrics.widthPixels / 376f, (metrics.heightPixels - offset) / 404f));
        scale = Math.max(0.8f, scale);
        int height = Math.max(px(160), metrics.heightPixels - offset - px(20));
        WindowManager.LayoutParams at = getWindow().getAttributes();
        at.width = Math.min(px(360), metrics.widthPixels - px(16));
        at.height = Math.min(height, px(page == 0 ? 380 : 442));
        at.x = px(10);
        at.y = offset + px(10);
        at.dimAmount = 0;
        at.screenBrightness = brightness(this);
        getWindow().setAttributes(at);
        scroll.setBackground(background(0xff242424));
        scroll.setPointerIcon(new CursorArt().desktopArrow(px(22)));
    }

    private int px(int value) { return Math.round(value * scale); }
    private void type(TextView view, int size) {
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size));
        view.setIncludeFontPadding(false);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        render();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("page", page);
        super.onSaveInstanceState(state);
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(LocationManager.MODE_CHANGED_ACTION);
        filter.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        // Only protected system actions. Bluetooth broadcasts can originate from a privileged non-system UID.
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(changes, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(changes, filter);
        registered = true;
        try {
            connections.registerDefaultNetworkCallback(networkChanges);
            networkRegistered = true;
        } catch (RuntimeException ignored) { }
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override protected void onStop() {
        stopDiscovery();
        main.removeCallbacks(wifiTimeout);
        if (registered) unregisterReceiver(changes);
        registered = false;
        if (networkRegistered) connections.unregisterNetworkCallback(networkChanges);
        networkRegistered = false;
        super.onStop();
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private final ConnectivityManager.NetworkCallback networkChanges = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network n) { main.post(QuickSettingsActivity.this::refresh); }
        @Override public void onLost(Network n) { main.post(QuickSettingsActivity.this::refresh); }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { main.post(QuickSettingsActivity.this::refresh); }
    };

    private final BroadcastReceiver changes = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String action = i.getAction();
            if (WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(action)) {
                main.removeCallbacks(wifiTimeout);
                wifiMessage = i.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false) ? R.string.qs_wifi_hint : R.string.qs_wifi_cached;
            }
            if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                if (!searching) return;
                BluetoothDevice device = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                remember(device, i.getStringExtra(BluetoothDevice.EXTRA_NAME));
            }
            if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) ownDiscovery = false;
            refresh();
        }
    };

    private void render() {
        sizeWindow();
        scroll.scrollTo(0, 0);
        body.removeAllViews();
        body.setPadding(px(18), px(page == 0 ? 16 : 8), px(18), 0);
        wifiList = bluetoothList = null;
        wifiTile = bluetoothTile = vpnTile = airplaneTile = null;
        battery = vpnStatus = message = null;
        volume = null;
        if (page != 0) action(R.string.qs_back, () -> { stopDiscovery(); page = 0; render(); });
        if (page != 0) text(getString(page == 1 ? R.string.qs_wifi : page == 2 ? R.string.qs_bluetooth : page == 3 ? R.string.qs_vpn : R.string.qs_title), 20, INK);
        if (page == 1) wifiPage();
        else if (page == 2) bluetoothPage();
        else if (page == 3) vpnPage();
        else home();
        refresh();
    }

    private void home() {
        LinearLayout row = row();
        wifiTile = tile(row, R.string.qs_wifi, R.drawable.ic_qs_wifi, () -> { page = 1; render(); });
        bluetoothTile = tile(row, R.string.qs_bluetooth, R.drawable.ic_qs_bluetooth, () -> { page = 2; render(); });
        vpnTile = tile(row, R.string.qs_vpn, R.drawable.ic_qs_vpn, () -> { page = 3; render(); });
        row = row();
        airplaneTile = tile(row, R.string.qs_airplane, R.drawable.ic_qs_airplane, () -> settings(Settings.ACTION_AIRPLANE_MODE_SETTINGS));
        tile(row, R.string.qs_accessibility, R.drawable.ic_qs_accessibility, () -> settings(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        tile(row, R.string.qs_display, R.drawable.ic_qs_display, () -> settings(Settings.ACTION_DISPLAY_SETTINGS));
        rule();

        SeekBar bright = new SeekBar(this);
        bright.setMax(95);
        float current = brightness(this);
        if (current < 0) current = Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 150) / 255f;
        bright.setProgress(Math.round(Math.max(0, Math.min(1, current)) * 100) - 5);
        bright.setContentDescription(getString(R.string.qs_brightness));
        slider(bright, R.drawable.ic_qs_sun);
        bright.setOnSeekBarChangeListener(new Slider() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean user) {
                if (!user) return;
                float value = (progress + 5) / 100f;
                getSharedPreferences("app", MODE_PRIVATE).edit().putFloat("windows_brightness", value).apply();
                applyBrightness(getWindow(), value);
                Session.get(QuickSettingsActivity.this).brightnessChanged(value);
            }
        });
        bright.setOnLongClickListener(v -> {
            getSharedPreferences("app", MODE_PRIVATE).edit().remove("windows_brightness").apply();
            applyBrightness(getWindow(), -1);
            Session.get(this).brightnessChanged(-1);
            render();
            return true;
        });
        volume = new SeekBar(this);
        volume.setMax(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        volume.setContentDescription(getString(R.string.qs_volume));
        slider(volume, R.drawable.ic_qs_sound);
        volume.setOnSeekBarChangeListener(new Slider() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean user) {
                if (user) try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0); }
                catch (SecurityException e) { toast(R.string.qs_unavailable); }
            }
        });
        LinearLayout foot = row();
        foot.setBackgroundColor(0xff1c1c1c);
        LinearLayout.LayoutParams box = new LinearLayout.LayoutParams(-1, px(51));
        box.setMargins(-px(18), px(10), -px(18), 0);
        foot.setLayoutParams(box);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        foot.setPadding(px(22), 0, px(12), 0);
        battery = new TextView(this);
        type(battery, 12);
        battery.setTextColor(INK);
        android.graphics.drawable.Drawable cell = getDrawable(R.drawable.ic_qs_cell);
        cell.setBounds(0,0,px(22),px(16));
        battery.setCompoundDrawablesRelative(cell,null,null,null);
        battery.setCompoundDrawablePadding(px(6));
        battery.setGravity(Gravity.CENTER_VERTICAL);
        foot.addView(battery, new LinearLayout.LayoutParams(0, -2, 1));
        android.widget.ImageButton gear = new android.widget.ImageButton(this);
        gear.setImageResource(R.drawable.ic_qs_gear);
        gear.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        gear.setPadding(px(11),px(11),px(11),px(11));
        gear.setBackgroundResource(android.R.drawable.list_selector_background);
        gear.setContentDescription(getString(R.string.qs_advanced));
        gear.setOnClickListener(v -> new AlertDialog.Builder(this).setItems(
                new String[]{getString(R.string.qs_brightness_auto), getString(R.string.qs_advanced), getString(R.string.close)},
                (d,i) -> { if (i == 0) bright.performLongClick(); else if (i == 1) settings(Settings.ACTION_SETTINGS); else finish(); }).show());
        foot.addView(gear, px(40), px(40));
    }

    private void slider(SeekBar bar, int icon) {
        LinearLayout line = row();
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(px(5), 0, px(4), 0);
        android.widget.ImageView image = new android.widget.ImageView(this);
        image.setImageResource(icon);
        line.addView(image, px(18), px(18));
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setSize(px(19), px(19));
        thumb.setColor(ACCENT);
        thumb.setStroke(px(4), 0xff404040);
        bar.setThumb(thumb);
        bar.setThumbOffset(px(10));
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        bar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff999999));
        bar.setPadding(px(16), 0, px(12), 0);
        line.addView(bar, new LinearLayout.LayoutParams(0, px(48), 1));
    }

    private void wifiPage() {
        message = text("", 14, MUTED);
        action(R.string.qs_scan, this::scanWifi);
        action(R.string.qs_wifi_power, () -> settings(Build.VERSION.SDK_INT >= 29 ? Settings.Panel.ACTION_WIFI : Settings.ACTION_WIFI_SETTINGS));
        wifiList = column();
        action(R.string.qs_advanced, () -> settings(Settings.ACTION_WIFI_SETTINGS));
    }

    private void scanWifi() {
        if (wifi == null) { toast(R.string.qs_no_radio); return; }
        if (!ensure(locationPermissions(), this::scanWifi, R.string.qs_location_reason)) return;
        if (!locationEnabled()) { refresh(); return; }
        try {
            if (!wifi.isWifiEnabled()) { toast(R.string.qs_wifi_off); return; }
            boolean started = wifi.startScan();
            wifiMessage = started ? R.string.qs_scanning : R.string.qs_wifi_cached;
            main.removeCallbacks(wifiTimeout);
            if (started) main.postDelayed(wifiTimeout, 15000);
            refresh();
        } catch (SecurityException e) { toast(R.string.qs_permission_denied); refresh(); }
    }

    private final Runnable wifiTimeout = () -> { wifiMessage = R.string.qs_wifi_cached; refresh(); };

    private void updateWifi() {
        if (wifiList == null) return;
        wifiList.removeAllViews();
        if (wifi == null) { message.setText(R.string.qs_no_radio); return; }
        if (!wifi.isWifiEnabled()) { message.setText(R.string.qs_wifi_off); return; }
        if (!allowed(Manifest.permission.ACCESS_FINE_LOCATION)) { message.setText(R.string.qs_location_reason); return; }
        if (!locationEnabled()) {
            message.setText(R.string.qs_location_off);
            action(wifiList, R.string.qs_location_settings, () -> settings(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            return;
        }
        message.setText(wifiMessage);
        try {
            List<ScanResult> results = WirelessNetworks.visible(wifi.getScanResults());
            String current = ssid();
            if (results.isEmpty()) label(wifiList, getString(R.string.qs_wifi_empty));
            for (ScanResult result : results) {
                String kind = securityName(WirelessNetworks.security(result.capabilities));
                String signal = getString(R.string.qs_signal, WifiManager.calculateSignalLevel(result.level, 5) + 1);
                String detail = result.SSID.equals(current) ? getString(R.string.qs_connected) + " · " : "";
                action(wifiList, result.SSID + "\n" + detail + kind + " · " + signal, () -> chooseNetwork(result));
            }
        } catch (SecurityException e) { message.setText(R.string.qs_permission_denied); }
    }

    private String securityName(WirelessNetworks.Security type) {
        switch (type) {
            case WPA2: return "WPA2";
            case WPA3: return "WPA3";
            case OWE: return getString(R.string.qs_enhanced_open);
            case UNSUPPORTED: return getString(R.string.qs_wifi_advanced);
            default: return getString(R.string.qs_open);
        }
    }

    private void chooseNetwork(ScanResult result) {
        WirelessNetworks.Security kind = WirelessNetworks.security(result.capabilities);
        if (Build.VERSION.SDK_INT < 29 || kind == WirelessNetworks.Security.UNSUPPORTED
                || (kind == WirelessNetworks.Security.WPA3 && !wifi.isWpa3SaeSupported())
                || (kind == WirelessNetworks.Security.OWE && !wifi.isEnhancedOpenSupported())) {
            new AlertDialog.Builder(this).setTitle(result.SSID).setMessage(R.string.qs_wifi_advanced_note)
                    .setPositiveButton(R.string.qs_advanced, (d,w) -> settings(Settings.ACTION_WIFI_SETTINGS))
                    .setNegativeButton(android.R.string.cancel, null).show();
            return;
        }
        boolean secured = kind == WirelessNetworks.Security.WPA2 || kind == WirelessNetworks.Security.WPA3;
        EditText password = new EditText(this);
        password.setSingleLine(true);
        password.setHint(R.string.qs_password);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(result.SSID)
                .setMessage(secured ? R.string.qs_wifi_password_note : R.string.qs_wifi_open_note)
                .setPositiveButton(R.string.qs_connect, null).setNegativeButton(android.R.string.cancel, null).create();
        if (secured) dialog.setView(password, dp(24), dp(8), dp(24), 0);
        if (secured) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d -> password.setText(""));
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                WifiNetworkSuggestion.Builder builder = new WifiNetworkSuggestion.Builder().setSsid(result.SSID);
                if (kind == WirelessNetworks.Security.WPA2) builder.setWpa2Passphrase(password.getText().toString());
                else if (kind == WirelessNetworks.Security.WPA3) builder.setWpa3Passphrase(password.getText().toString());
                else if (kind == WirelessNetworks.Security.OWE) builder.setIsEnhancedOpen(true);
                ArrayList<WifiNetworkSuggestion> configs = new ArrayList<>();
                configs.add(builder.build());
                if (Build.VERSION.SDK_INT >= 30) {
                    Intent intent = new Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                            .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, configs);
                    startActivityForResult(intent, ADD_WIFI);
                } else {
                    int status = wifi.addNetworkSuggestions(configs);
                    toast(status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS ? R.string.qs_wifi_suggested : R.string.qs_connection_failed);
                }
                dialog.dismiss();
            } catch (IllegalArgumentException e) { password.setError(getString(R.string.qs_bad_password)); }
            catch (ActivityNotFoundException | SecurityException e) { toast(R.string.qs_connection_failed); }
        });
    }

    private void bluetoothPage() {
        message = text("", 14, MUTED);
        action(R.string.qs_scan, this::scanBluetooth);
        action(R.string.qs_bluetooth_enable, () -> {
            if (!ensure(bluetoothPermissions(), () -> enableBluetooth(), R.string.qs_bluetooth_reason)) return;
            enableBluetooth();
        });
        text(getString(R.string.qs_bluetooth_note), 13, MUTED);
        bluetoothList = column();
        action(R.string.qs_advanced, () -> settings(Settings.ACTION_BLUETOOTH_SETTINGS));
    }

    private void enableBluetooth() {
        if (bluetooth == null) { toast(R.string.qs_no_radio); return; }
        try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BLUETOOTH); }
        catch (ActivityNotFoundException | SecurityException e) { toast(R.string.qs_unavailable); }
    }

    private void scanBluetooth() {
        if (bluetooth == null) { toast(R.string.qs_no_radio); return; }
        if (!ensure(bluetoothPermissions(), this::scanBluetooth, R.string.qs_bluetooth_reason)) return;
        if (Build.VERSION.SDK_INT < 31 && !locationEnabled()) { refresh(); return; }
        try {
            if (!bluetooth.isEnabled()) { toast(R.string.qs_bluetooth_off); return; }
            stopDiscovery();
            devices.clear();
            deviceNames.clear();
            ownDiscovery = !bluetooth.isDiscovering() && bluetooth.startDiscovery();
            leScanner = bluetooth.getBluetoothLeScanner();
            if (leScanner != null) leScanner.startScan(bleResults);
            searching = ownDiscovery || bluetooth.isDiscovering() || leScanner != null;
            main.postDelayed(stopScan, 15000);
            if (!searching) toast(R.string.qs_scan_failed);
        } catch (RuntimeException e) { stopDiscovery(); toast(R.string.qs_scan_failed); }
        refresh();
    }

    private final ScanCallback bleResults = new ScanCallback() {
        @Override public void onScanResult(int type, android.bluetooth.le.ScanResult result) {
            main.post(() -> {
                if (!searching) return;
                ScanRecord record = result.getScanRecord();
                int count = devices.size(), named = deviceNames.size();
                remember(result.getDevice(), record == null ? null : record.getDeviceName());
                if (count != devices.size() || named != deviceNames.size()) updateBluetooth();
            });
        }
        @Override public void onScanFailed(int code) { main.post(() -> { leScanner = null; toast(R.string.qs_scan_failed); }); }
    };

    private void remember(BluetoothDevice device, String name) {
        if (device == null || devices.size() >= 100) return;
        try {
            devices.put(device.getAddress(), device);
            if (name != null && !name.isEmpty()) deviceNames.put(device.getAddress(), name);
        } catch (SecurityException ignored) { }
    }

    private final Runnable stopScan = () -> { stopDiscovery(); refresh(); };

    private void stopDiscovery() {
        main.removeCallbacks(stopScan);
        try {
            if (ownDiscovery && bluetooth != null && allowedScan()) bluetooth.cancelDiscovery();
            if (leScanner != null && allowedScan()) leScanner.stopScan(bleResults);
        } catch (RuntimeException ignored) { }
        ownDiscovery = searching = false;
        leScanner = null;
    }

    private void updateBluetooth() {
        if (bluetoothList == null) return;
        bluetoothList.removeAllViews();
        if (bluetooth == null) { message.setText(R.string.qs_no_radio); return; }
        if (Build.VERSION.SDK_INT >= 31 && !allowed(Manifest.permission.BLUETOOTH_CONNECT)) {
            message.setText(R.string.qs_bluetooth_reason);
            return;
        }
        try {
            if (!bluetooth.isEnabled()) { message.setText(R.string.qs_bluetooth_off); return; }
            message.setText(searching ? R.string.qs_scanning : R.string.qs_bluetooth_hint);
            if (Build.VERSION.SDK_INT < 31 && !locationEnabled()) {
                message.setText(R.string.qs_location_off);
                action(bluetoothList, R.string.qs_location_settings, () -> settings(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
            }
            for (BluetoothDevice device : bluetooth.getBondedDevices()) remember(device, null);
            if (devices.isEmpty()) label(bluetoothList, getString(R.string.qs_bluetooth_empty));
            List<BluetoothDevice> sorted = new ArrayList<>(devices.values());
            sorted.sort((a,b) -> Integer.compare(b.getBondState(), a.getBondState()));
            for (BluetoothDevice device : sorted) {
                String name = device.getName();
                if (name == null || name.isEmpty()) name = deviceNames.get(device.getAddress());
                if (name == null || name.isEmpty()) name = device.getAddress();
                int state = device.getBondState();
                int detail = state == BluetoothDevice.BOND_BONDED ? R.string.qs_paired
                        : state == BluetoothDevice.BOND_BONDING ? R.string.qs_pairing : R.string.qs_pair;
                action(bluetoothList, name + "\n" + getString(detail), () -> {
                    if (state == BluetoothDevice.BOND_BONDED) settings(Settings.ACTION_BLUETOOTH_SETTINGS);
                    else if (state != BluetoothDevice.BOND_BONDING) pair(device);
                });
            }
        } catch (SecurityException e) { message.setText(R.string.qs_permission_denied); }
    }

    private void pair(BluetoothDevice device) {
        if (!ensure(bluetoothPermissions(), () -> pair(device), R.string.qs_bluetooth_reason)) return;
        stopDiscovery();
        try { if (!device.createBond()) toast(R.string.qs_connection_failed); }
        catch (SecurityException e) { toast(R.string.qs_permission_denied); }
        refresh();
    }

    private static final int VPN_APPROVAL = 74;

    private void vpnPage() {
        vpnStatus = text("", 16, INK);
        if (Build.VERSION.SDK_INT >= 30 && getPackageManager().hasSystemFeature(PackageManager.FEATURE_IPSEC_TUNNELS)
                && getSystemService(android.net.VpnManager.class) != null) {
            text(getString(R.string.qs_scope), 14, MUTED);
            action(R.string.qs_add_vpn, this::configureVpn);
            action(R.string.qs_reconnect, () -> new AlertDialog.Builder(this).setMessage(R.string.qs_scope)
                    .setPositiveButton(R.string.qs_connect, (d,w) -> startVpn())
                    .setNegativeButton(android.R.string.cancel, null).show());
            action(R.string.qs_disconnect, () -> {
                try { getSystemService(android.net.VpnManager.class).stopProvisionedVpnProfile(); }
                catch (RuntimeException e) { toast(R.string.qs_vpn_failed); }
            });
            action(R.string.qs_forget, () -> new AlertDialog.Builder(this).setMessage(R.string.qs_forget)
                    .setPositiveButton(android.R.string.ok, (d,w) -> {
                        try { getSystemService(android.net.VpnManager.class).deleteProvisionedVpnProfile(); }
                        catch (RuntimeException e) { toast(R.string.qs_vpn_failed); }
                    }).setNegativeButton(android.R.string.cancel, null).show());
        }
        text(getString(R.string.qs_vpn_note), 14, MUTED);
        action(R.string.qs_vpn_manage, () -> settings(Settings.ACTION_VPN_SETTINGS));
        text(getString(R.string.qs_vpn_limits), 13, MUTED);
    }

    private EditText field(LinearLayout form, int hint, boolean secret) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        form.addView(input);
        return input;
    }

    private void configureVpn() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), 0, dp(20), dp(10));
        label(form, getString(R.string.qs_scope));
        EditText server = field(form, R.string.qs_server, false);
        EditText identity = field(form, R.string.qs_identity, false);
        EditText user = field(form, R.string.qs_user, false);
        EditText password = field(form, R.string.qs_vpn_password, true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.qs_add_vpn).setView(scroll)
                .setPositiveButton(R.string.qs_connect, null).setNegativeButton(android.R.string.cancel, null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d -> password.setText(""));
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String host = server.getText().toString().trim(), id = identity.getText().toString().trim();
            String username = user.getText().toString().trim();
            if (host.isEmpty() || id.isEmpty() || username.isEmpty() || password.length() == 0) {
                toast(R.string.qs_required);
                return;
            }
            try {
                android.net.Ikev2VpnProfile profile = new android.net.Ikev2VpnProfile.Builder(host, id)
                        .setAuthUsernamePassword(username, password.getText().toString(), null).build();
                Intent consent = getSystemService(android.net.VpnManager.class).provisionVpnProfile(profile);
                dialog.dismiss();
                if (consent == null) startVpn();
                else startActivityForResult(consent, VPN_APPROVAL);
            } catch (RuntimeException e) { toast(R.string.qs_vpn_failed); }
        });
    }

    private void startVpn() {
        try {
            android.net.VpnManager manager = getSystemService(android.net.VpnManager.class);
            if (Build.VERSION.SDK_INT >= 33) manager.startProvisionedVpnProfileSession();
            else manager.startProvisionedVpnProfile();
            toast(R.string.qs_connecting);
        } catch (RuntimeException e) { toast(R.string.qs_vpn_failed); }
    }

    private boolean vpnActive() {
        NetworkCapabilities caps = connections.getNetworkCapabilities(connections.getActiveNetwork());
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
    }

    private void refresh() {
        if (isDestroyed() || body == null) return;
        if (wifiTile != null) {
            boolean on = wifi != null && wifi.isWifiEnabled();
            String ssid = ssidCaption = ssid();
            wifiTile.setText(getString(R.string.qs_wifi) + "\n" + (ssid.isEmpty() ? getString(on ? R.string.qs_on : R.string.qs_off) : ssid));
            selected(wifiTile, on);
            boolean bt = false;
            try { bt = bluetooth != null && (Build.VERSION.SDK_INT < 31 || allowed(Manifest.permission.BLUETOOTH_CONNECT)) && bluetooth.isEnabled(); }
            catch (SecurityException ignored) { }
            bluetoothTile.setText(getString(R.string.qs_bluetooth) + "\n" + getString(bluetooth == null ? R.string.qs_no_radio
                    : Build.VERSION.SDK_INT >= 31 && !allowed(Manifest.permission.BLUETOOTH_CONNECT) ? R.string.qs_view_devices : bt ? R.string.qs_on : R.string.qs_off));
            selected(bluetoothTile, bt);
            boolean vpn = vpnActive();
            vpnTile.setText(getString(R.string.qs_vpn) + "\n" + getString(vpn ? R.string.qs_connected : R.string.qs_not_connected));
            selected(vpnTile, vpn);
            selected(airplaneTile, Settings.Global.getInt(getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0);
        }
        if (vpnStatus != null) vpnStatus.setText(vpnActive() ? R.string.qs_vpn_active : R.string.qs_vpn_inactive);
        if (volume != null && !volume.isPressed()) volume.setProgress(audio.getStreamVolume(AudioManager.STREAM_MUSIC));
        if (battery != null) {
            Intent state = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int scale = state == null ? -1 : state.getIntExtra("scale", -1);
            int level = state == null ? -1 : state.getIntExtra("level", -1);
            battery.setVisibility(scale > 0 && level >= 0 ? View.VISIBLE : View.INVISIBLE);
            if (scale > 0 && level >= 0) {
                battery.setText(java.text.NumberFormat.getPercentInstance().format(level / (double) scale));
                battery.setContentDescription(getString(R.string.qs_battery, level * 100 / scale));
            }
        }
        updateWifi();
        updateBluetooth();
    }

    private String ssid() {
        if (wifi == null || !allowed(Manifest.permission.ACCESS_FINE_LOCATION)) return "";
        try {
            WifiInfo info = wifi.getConnectionInfo();
            String name = info == null ? null : info.getSSID();
            if (name == null || name.equals(WifiManager.UNKNOWN_SSID)) return "";
            return name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"") ? name.substring(1, name.length() - 1) : name;
        } catch (SecurityException e) { return ""; }
    }

    private String[] locationPermissions() {
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
    }

    private String[] bluetoothPermissions() {
        return Build.VERSION.SDK_INT >= 31 ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT} : locationPermissions();
    }

    private boolean allowed(String permission) { return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED; }
    private boolean allowedScan() { return allowed(Build.VERSION.SDK_INT >= 31 ? Manifest.permission.BLUETOOTH_SCAN : Manifest.permission.ACCESS_FINE_LOCATION); }
    private boolean locationEnabled() {
        LocationManager location = getSystemService(LocationManager.class);
        return location != null && location.isLocationEnabled();
    }

    private boolean ensure(String[] permissions, Runnable next, int reason) {
        List<String> missing = new ArrayList<>();
        boolean deniedPermanently = false;
        for (String p : permissions) {
            if (allowed(p)) continue;
            missing.add(p);
            if (getSharedPreferences("app", MODE_PRIVATE).getBoolean("asked_" + p, false)
                    && !shouldShowRequestPermissionRationale(p)) deniedPermanently = true;
        }
        if (missing.isEmpty()) return true;
        if (deniedPermanently) { permissionSettings(); return false; }
        // Explain precise location for Wi-Fi and Nearby devices for Bluetooth before every new request.
        new AlertDialog.Builder(this).setTitle(R.string.qs_permissions).setMessage(reason)
                .setNegativeButton(android.R.string.cancel, null).setPositiveButton(R.string.qs_continue, (d,w) -> {
                    pending = next;
                    for (String p : missing) getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("asked_" + p, true).apply();
                    requestPermissions(permissions, PERMISSIONS);
                }).show();
        return false;
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != PERMISSIONS) return;
        Runnable next = pending;
        pending = null;
        boolean granted = results.length > 0 && Arrays.stream(results).allMatch(r -> r == PackageManager.PERMISSION_GRANTED);
        if (granted && next != null) next.run();
        else {
            boolean permanent = false;
            for (String p : permissions) if (!allowed(p) && !shouldShowRequestPermissionRationale(p)) permanent = true;
            if (permanent) permissionSettings();
            else toast(R.string.qs_permission_denied);
        }
        refresh();
    }

    private void permissionSettings() {
        new AlertDialog.Builder(this).setTitle(R.string.qs_permissions).setMessage(R.string.qs_permission_denied)
                .setPositiveButton(R.string.qs_app_settings, (d,w) -> {
                    Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                    launchSettings(intent);
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == VPN_APPROVAL && result == RESULT_OK) startVpn();
        if (request == ADD_WIFI && result == RESULT_OK) {
            ArrayList<Integer> codes = data == null ? null : data.getIntegerArrayListExtra(Settings.EXTRA_WIFI_NETWORK_RESULT_LIST);
            boolean saved = codes != null && !codes.isEmpty() && codes.stream().allMatch(c -> c == Settings.ADD_WIFI_RESULT_SUCCESS || c == Settings.ADD_WIFI_RESULT_ALREADY_EXISTS);
            toast(saved ? R.string.qs_wifi_saved : R.string.qs_connection_failed);
        }
        refresh();
    }

    private void settings(String action) { launchSettings(new Intent(action)); }
    private void launchSettings(Intent intent) {
        try { startActivity(intent); }
        catch (ActivityNotFoundException | SecurityException e) { toast(R.string.qs_unavailable); }
    }

    static float brightness(Context c) { return c.getSharedPreferences("app", MODE_PRIVATE).getFloat("windows_brightness", -1); }
    static void applyBrightness(Window window, float value) {
        if (window == null) return;
        WindowManager.LayoutParams at = window.getAttributes();
        at.screenBrightness = value;
        window.setAttributes(at);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private GradientDrawable background(int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), 0xff484848);
        return bg;
    }
    private void selected(Button b, boolean on) {
        b.setSelected(on);
        b.invalidate();
    }

    private final class Tile extends Button {
        private final android.graphics.drawable.Drawable icon;
        private final android.graphics.Paint ink = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final boolean detail;
        Tile(int label, int image, Runnable click) {
            super(QuickSettingsActivity.this);
            icon = getDrawable(image).mutate();
            detail = label != R.string.qs_airplane;
            setBackground(null);
            setAllCaps(false);
            setText(label);
            setOnClickListener(v -> click.run());
            setPointerIcon(scroll.getPointerIcon());
            setFocusable(true);
            setPadding(0,0,0,0);
        }
        @Override protected void onDraw(android.graphics.Canvas c) {
            float mid = getWidth()/2f;
            boolean highlight = isHovered() || isPressed() || isFocused();
            ink.setStyle(android.graphics.Paint.Style.FILL);
            ink.setColor(isSelected() ? (highlight ? 0xff75d1ff : ACCENT) : (highlight ? 0xff404040 : 0xff303030));
            c.drawRoundRect(1,1,getWidth()-1,px(49),px(5),px(5),ink);
            ink.setStyle(android.graphics.Paint.Style.STROKE);
            ink.setStrokeWidth(Math.max(1,scale));
            ink.setColor(isFocused() ? INK : 0x22ffffff);
            c.drawRoundRect(1,1,getWidth()-1,px(49),px(5),px(5),ink);
            int color = isSelected() ? 0xff071c27 : INK;
            icon.setTint(color);
            int x = Math.round(mid) - px(detail ? 17 : 9);
            icon.setBounds(x,px(16),x+px(18),px(34));
            icon.draw(c);
            if (detail) {
                ink.setColor(color);
                ink.setStrokeWidth(Math.max(1,scale*1.25f));
                c.drawLine(mid+px(9),px(21),mid+px(13),px(25),ink);
                c.drawLine(mid+px(13),px(25),mid+px(9),px(29),ink);
            }
            ink.setStyle(android.graphics.Paint.Style.FILL);
            ink.setTextAlign(android.graphics.Paint.Align.CENTER);
            ink.setColor(INK);
            ink.setTextSize(px(12));
            String[] lines = getText().toString().split("\n", 2);
            String caption = this == wifiTile && lines.length > 1 && !ssidCaption.isEmpty() ? ssidCaption : lines[0];
            float width = ink.measureText(caption);
            if (width > getWidth()) caption = caption.substring(0,ink.breakText(caption,true,getWidth()-px(14),null)) + "…";
            c.drawText(caption,mid,px(68),ink);
        }
    }
    private String ssidCaption = "";

    private TextView text(String value, int size, int color) {
        TextView t = new TextView(this);
        t.setText(value);
        type(t, size);
        t.setTextColor(color);
        t.setPadding(0, dp(7), 0, dp(7));
        body.addView(t);
        return t;
    }
    private void label(LinearLayout parent, String value) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextColor(MUTED);
        t.setPadding(dp(6), dp(10), dp(6), dp(10));
        parent.addView(t);
    }
    private LinearLayout column() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        body.addView(col, new LinearLayout.LayoutParams(-1, -2));
        return col;
    }
    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setBaselineAligned(false);
        body.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }
    private Button tile(LinearLayout row, int label, int icon, Runnable click) {
        Button button = new Tile(label, icon, click);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(0, px(81), 1);
        at.setMargins(px(5), px(6), px(5), px(6));
        row.addView(button, at);
        selected(button, false);
        return button;
    }
    private Button button(String text, Runnable click) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(INK);
        type(b, 14);
        b.setMinHeight(px(40));
        b.setPadding(px(10), px(6), px(10), px(6));
        b.setBackgroundTintList(null);
        b.setBackground(background(0xff333333));
        b.setOnClickListener(v -> click.run());
        return b;
    }
    private void action(int label, Runnable click) { action(body, label, click); }
    private void action(LinearLayout parent, int label, Runnable click) { action(parent, getString(label), click); }
    private void action(LinearLayout parent, String label, Runnable click) {
        Button b = button(label, click);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-1, -2);
        at.setMargins(0, dp(4), 0, dp(4));
        parent.addView(b, at);
    }
    private void rule() {
        View v = new View(this);
        v.setBackgroundColor(0xff363636);
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-1, px(1));
        at.setMargins(-px(18), px(10), -px(18), px(9));
        body.addView(v, at);
    }
    private void toast(int text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }
    private abstract static class Slider implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar bar) { }
        @Override public void onStopTrackingTouch(SeekBar bar) { }
    }
}
