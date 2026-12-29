package org.client.scrcpy;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;

import java.io.Closeable;

/**
 * Best-effort low-latency Wi-Fi lock used only during a direct LAN session.
 */
public final class LanWifiLock implements Closeable {
    private final WifiManager.WifiLock wifiLock;

    private LanWifiLock(WifiManager.WifiLock wifiLock) {
        this.wifiLock = wifiLock;
    }

    public static LanWifiLock acquire(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return new LanWifiLock(null);
        }
        WifiManager.WifiLock lock = null;
        try {
            Context appContext = context.getApplicationContext();
            if (appContext == null) {
                appContext = context;
            }
            ConnectivityManager connectivity = (ConnectivityManager) appContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = connectivity == null ? null : connectivity.getActiveNetwork();
            NetworkCapabilities capabilities = connectivity == null || active == null
                    ? null : connectivity.getNetworkCapabilities(active);
            if (capabilities == null
                    || !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return new LanWifiLock(null);
            }
            WifiManager wifi = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) {
                return new LanWifiLock(null);
            }
            lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "scrcpy-lan");
            lock.setReferenceCounted(false);
            lock.acquire();
            return new LanWifiLock(lock);
        } catch (Exception ignored) {
            if (lock != null) {
                try {
                    lock.release();
                } catch (Exception ignoredRelease) {
                }
            }
            return new LanWifiLock(null);
        }
    }

    @Override
    public void close() {
        if (wifiLock == null) {
            return;
        }
        try {
            if (wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
        }
    }
}
