package com.sdk.esc;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.location.LocationManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.text.TextUtils;

import java.util.concurrent.atomic.AtomicBoolean;

/** Reads the SSID of the Wi-Fi network currently used by the app. */
public final class WifiNetworkInfo {
    private static final Object CACHE_LOCK = new Object();
    private static final long CACHE_DURATION_MS = 20_000L;
    private static final AtomicBoolean permissionRequestAddedThisProcess = new AtomicBoolean(false);
    private static long cachedAtMs;
    private static Result cachedResult = new Result("", "unavailable");

    private WifiNetworkInfo() { }

    public static final class Result {
        public final String ssid;
        public final String status;

        private Result(String ssid, String status) {
            this.ssid = ssid;
            this.status = status;
        }
    }

    public static Result getConnectedNetwork(Context context) {
        synchronized (CACHE_LOCK) {
            long now = System.currentTimeMillis();
            if (now - cachedAtMs < CACHE_DURATION_MS) return cachedResult;
            cachedResult = readConnectedNetwork(context);
            cachedAtMs = now;
            return cachedResult;
        }
    }

    public static void invalidateCache() {
        synchronized (CACHE_LOCK) {
            cachedAtMs = 0L;
        }
    }

    /** Adds this optional permission to an existing Activity permission request once. */
    public static boolean appendPermissionIfNeeded(Activity activity, java.util.List<String> permissions) {
        if (activity == null || activity.isFinishing() || permissions == null
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
        String permission = getRuntimePermission();
        if (activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return false;

        if (!permissionRequestAddedThisProcess.compareAndSet(false, true)) return false;
        permissions.add(permission);
        return true;
    }

    private static String getRuntimePermission() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? Manifest.permission.NEARBY_WIFI_DEVICES
                : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    private static Result readConnectedNetwork(Context context) {
        if (context == null) return new Result("", "unavailable");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && context.checkSelfPermission(getRuntimePermission()) != PackageManager.PERMISSION_GRANTED) {
            return new Result("", "permission_denied");
        }

        try {
            ConnectivityManager connectivity =
                    (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                boolean wifiConnected = false;
                for (Network network : connectivity.getAllNetworks()) {
                    NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
                    if (capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        wifiConnected = true;
                        break;
                    }
                }
                if (!wifiConnected) {
                    Network active = connectivity.getActiveNetwork();
                    NetworkCapabilities capabilities = active != null
                            ? connectivity.getNetworkCapabilities(active) : null;
                    return new Result("", capabilities == null ? "not_connected" : "not_wifi");
                }
            } else if (connectivity != null) {
                NetworkInfo wifiNetwork = connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
                if (wifiNetwork == null || !wifiNetwork.isConnected()) {
                    NetworkInfo active = connectivity.getActiveNetworkInfo();
                    return new Result("", active == null ? "not_connected" : "not_wifi");
                }
            }

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && !isLocationEnabled(context)) {
                return new Result("", "location_disabled");
            }

            WifiManager wifi = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            WifiInfo wifiInfo = wifi != null ? wifi.getConnectionInfo() : null;
            if (wifiInfo == null) return new Result("", "unavailable");

            String ssid = wifiInfo.getSSID();
            if (ssid == null || TextUtils.isEmpty(ssid.trim())) return new Result("", "unavailable");
            ssid = ssid.trim();
            if (WifiManager.UNKNOWN_SSID.equalsIgnoreCase(ssid)
                    || "<unknown ssid>".equalsIgnoreCase(ssid)) {
                return new Result("", "unavailable");
            }
            if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
                ssid = ssid.substring(1, ssid.length() - 1).trim();
            }
            return TextUtils.isEmpty(ssid)
                    ? new Result("", "unavailable")
                    : new Result(ssid, "available");
        } catch (SecurityException e) {
            return new Result("", "permission_denied");
        } catch (Exception e) {
            return new Result("", "unavailable");
        }
    }

    private static boolean isLocationEnabled(Context context) {
        LocationManager location = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (location == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return location.isLocationEnabled();
        try {
            return location.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || location.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception ignored) {
            return false;
        }
    }
}
