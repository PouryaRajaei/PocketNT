package com.pocketnt.app;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.*;
import android.os.*;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.List;

/** Only the shell renders the panel. Keep credentials, permissions and OS approval dialogs on the phone. */
final class DesktopQuickSettings {
    private final Context app;
    private final Session session;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WifiManager wifi;
    private final BluetoothAdapter bt;
    private final AudioManager audio;
    private final ConnectivityManager network;
    private final List<ScanResult> networks = new ArrayList<>();
    private final List<BluetoothDevice> devices = new ArrayList<>();
    private int page = -1;
    private boolean discovering, registered;
    private String notice = "";

    DesktopQuickSettings(Context c, Session owner) {
        app = c;
        session = owner;
        wifi = c.getSystemService(WifiManager.class);
        BluetoothManager manager = c.getSystemService(BluetoothManager.class);
        bt = manager == null ? null : manager.getAdapter();
        audio = c.getSystemService(AudioManager.class);
        network = c.getSystemService(ConnectivityManager.class);
    }

    private boolean granted(String p) { return app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    private boolean nearby() { return Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT); }
    private boolean scanAllowed() {
        return Build.VERSION.SDK_INT >= 31 ? granted(Manifest.permission.BLUETOOTH_SCAN) : granted(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (page == 2 && BluetoothDevice.ACTION_FOUND.equals(i.getAction())) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null && !devices.contains(d) && devices.size() < 30) devices.add(d);
            } else if (page == 2 && BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(i.getAction())) {
                discovering = false;
                notice = "";
            } else if (page == 1 && WifiManager.SCAN_RESULTS_AVAILABLE_ACTION.equals(i.getAction())) {
                networks.clear();
                notice = "";
            }
            update();
        }
    };

    void close() {
        main.removeCallbacksAndMessages(null);
        if (registered) app.unregisterReceiver(receiver);
        registered = false;
        try { if (discovering && scanAllowed()) bt.cancelDiscovery(); } catch (RuntimeException ignored) { }
        discovering = false;
        networks.clear();
        devices.clear();
        page = -1;
        notice = "";
        if (session.link() != null) session.link().quickState("");
    }

    void command(String message) {
        if (session.link() == null) return;
        try {
            String[] fields = message.split(":");
            if (fields.length != 2) return;
            int action = Integer.parseInt(fields[0]), value = Integer.parseInt(fields[1]);
            if (action == 99) { close(); return; }
            if (action >= 0 && action <= 6) {
                close();
                page = action;
                if (page == 1 || page == 2) {
                    IntentFilter f = new IntentFilter();
                    if (page == 1) f.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
                    else {
                        f.addAction(BluetoothDevice.ACTION_FOUND);
                        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
                        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
                    }
                    if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
                    else app.registerReceiver(receiver, f);
                    registered = true;
                }
            } else if (page < 0) return;
            else if (action == 10 && page == 0 && value <= 100) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)*value/100f), 0);
            } else if (action == 11 && page == 0 && value <= 100) {
                float b = Math.max(.05f, value / 100f);
                app.getSharedPreferences("app", 0).edit().putFloat("windows_brightness", b).apply();
                session.brightnessChanged(b);
            } else if (action == 12) {
                if (value <= 3) session.phoneSettings(value, null, false);
                else if (value <= 6) {
                    String[] actions = {Settings.ACTION_AIRPLANE_MODE_SETTINGS, Settings.ACTION_ACCESSIBILITY_SETTINGS, Settings.ACTION_DISPLAY_SETTINGS};
                    app.startActivity(new Intent(actions[value-4]).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                }
                notice = "Continue on phone";
            } else if (action == 13 && value == page) {
                notice = "";
                if (page == 1 && wifi != null && granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
                    networks.clear();
                    notice = wifi.startScan() ? "Scanning…" : "Recent results";
                } else if (page == 2 && bt != null && nearby() && scanAllowed() && bt.isEnabled() && !bt.isDiscovering()) {
                    devices.clear();
                    discovering = bt.startDiscovery();
                    notice = discovering ? "Scanning…" : "Scan unavailable";
                }
            } else if (action == 14 && value >= 0) {
                if (page == 1 && value < networks.size()) {
                    session.phoneSettings(1, networks.get(value), false);
                    notice = "Enter credentials on phone";
                } else if (page == 2 && value < devices.size() && nearby()) {
                    BluetoothDevice device = devices.get(value);
                    if (device.getBondState() == BluetoothDevice.BOND_NONE) {
                        if (discovering) bt.cancelDiscovery();
                        notice = device.createBond() ? "Confirm pairing on phone" : "Cannot pair";
                    } else session.phoneSettings(2, null, false);
                } else if (page == 3 && value == 0) {
                    session.phoneSettings(3, null, true);
                    notice = "Enter credentials on phone";
                }
            }
        } catch (RuntimeException e) { notice = "Unavailable · check phone permissions"; }
        update();
    }

    private final Runnable tick = this::update;
    private static String safe(String value) {
        if (value == null) return "";
        return value.replaceAll("[\\p{Cntrl}\\p{Cf}]", " ").substring(0, Math.min(42, value.length()));
    }

    private void update() {
        main.removeCallbacks(tick);
        Link link = session.link();
        if (link == null || page < 0) return;
        try {
            NetworkCapabilities caps = network.getNetworkCapabilities(network.getActiveNetwork());
            boolean vpn = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
            boolean wireless = wifi != null && wifi.isWifiEnabled();
            boolean bluetooth = bt != null && nearby() && bt.isEnabled();
            int flags = (wireless ? 1 : 0) | (bluetooth ? 2 : 0) | (vpn ? 4 : 0)
                    | (Settings.Global.getInt(app.getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 0 ? 8 : 0);
            float light = QuickSettingsActivity.brightness(app);
            if (light < 0) light = Settings.System.getInt(app.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 150)/255f;
            int volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)*100/Math.max(1,audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            String ssid = "", status = "";
            List<String> rows = new ArrayList<>();
            boolean location = granted(Manifest.permission.ACCESS_FINE_LOCATION);
            if (wireless && location) {
                WifiInfo info = wifi.getConnectionInfo();
                if (info != null && info.getSSID() != null && !WifiManager.UNKNOWN_SSID.equals(info.getSSID()))
                    ssid = info.getSSID().replaceAll("^\"|\"$", "");
            }
            if (page == 1) {
                status = !wireless ? "Wi-Fi off" : !location ? "Allow precise location on phone" : "Nearby networks · Refresh to scan";
                if (wireless && location) {
                    if (networks.isEmpty()) networks.addAll(WirelessNetworks.visible(wifi.getScanResults()));
                    for (ScanResult r : networks) rows.add((r.SSID.equals(ssid) ? "✓ " : "") + r.SSID + " · " + WirelessNetworks.security(r.capabilities));
                } else networks.clear();
            } else if (page == 2) {
                status = !nearby() || !scanAllowed() ? "Allow nearby devices on phone" : !bluetooth ? "Bluetooth off" : "Paired devices · Refresh to scan";
                if (bluetooth) {
                    for (BluetoothDevice d : bt.getBondedDevices()) if (!devices.contains(d)) devices.add(d);
                    for (BluetoothDevice d : devices) {
                        String name = d.getName();
                        rows.add((name == null ? d.getAddress() : name) + (d.getBondState() == BluetoothDevice.BOND_BONDED ? " · Paired" : " · Pair"));
                    }
                } else devices.clear();
            } else if (page == 3) {
                status = vpn ? "VPN connected" : "VPN not connected";
                if (Build.VERSION.SDK_INT >= 30 && app.getPackageManager().hasSystemFeature(PackageManager.FEATURE_IPSEC_TUNNELS))
                    rows.add("Set up IKEv2 securely on phone");
            } else if (page == 4) status = (flags & 8) != 0 ? "Airplane mode on" : "Airplane mode off";
            else if (page == 5) status = "System accessibility settings";
            else if (page == 6) status = "System display settings";
            StringBuilder data = new StringBuilder(page+"\t"+flags+"\t"+Math.round(light*100)+"\t"+volume+"\t"+safe(ssid)+"\t"+(notice.isEmpty() ? status : notice));
            for (String row : rows) {
                if (data.length() > 1250) break;
                data.append('\t').append(safe(row));
            }
            link.quickState(data.toString());
        } catch (RuntimeException e) {
            link.quickState(page+"\t0\t50\t0\t\tUnavailable · check phone permissions");
        }
        main.postDelayed(tick, 2000);
    }
}
