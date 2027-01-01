package com.pocketnt.app;

import android.net.wifi.ScanResult;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Group access points by network and authentication, keeping the strongest signal. */
final class WirelessNetworks {
    enum Security { OPEN, WPA2, WPA3, OWE, UNSUPPORTED }

    static Security security(String capabilities) {
        String c = capabilities == null ? "" : capabilities.toUpperCase(Locale.ROOT);
        if (c.contains("EAP") || c.contains("WEP") || c.contains("WAPI") || c.contains("DPP"))
            return Security.UNSUPPORTED;
        // A WPA2/WPA3 transition network accepts WPA2. Do not send its password to an open network.
        if (c.contains("PSK")) return c.contains("RSN") || c.contains("WPA2") ? Security.WPA2 : Security.UNSUPPORTED;
        if (c.contains("SAE")) return Security.WPA3;
        if (c.contains("OWE")) return Security.OWE;
        if (c.contains("RSN") || c.contains("WPA")) return Security.UNSUPPORTED;
        return Security.OPEN;
    }

    static List<ScanResult> visible(List<ScanResult> results) {
        Map<String, ScanResult> networks = new LinkedHashMap<>();
        for (ScanResult r : results) {
            if (r == null || r.SSID == null || r.SSID.isEmpty()) continue;
            String key = r.SSID + "\u0000" + security(r.capabilities);
            ScanResult previous = networks.get(key);
            if (previous == null || r.level > previous.level) networks.put(key, r);
        }
        List<ScanResult> sorted = new ArrayList<>(networks.values());
        sorted.sort(Comparator.comparingInt((ScanResult r) -> r.level).reversed().thenComparing(r -> r.SSID));
        return sorted;
    }
}
