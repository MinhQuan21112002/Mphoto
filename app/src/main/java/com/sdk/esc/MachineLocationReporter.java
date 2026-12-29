package com.sdk.esc;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

import io.socket.client.Socket;

/** Gửi vị trí máy lên server (web xem trên bản đồ). Không có quyền / tắt Vị trí thì bỏ qua. */
public final class MachineLocationReporter {
    private static final String TAG = "MachineLocation";
    private static final long REPEAT_MS = 30 * 60 * 1000L;
    private static final long FIX_TIMEOUT_MS = 60_000L;
    private static final AtomicBoolean permissionRequested = new AtomicBoolean(false);
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static Runnable repeat;
    private static LocationListener activeListener;

    private MachineLocationReporter() { }

    /** Thêm quyền vị trí vào lượt xin quyền sẵn có của Activity (một lần mỗi lần mở app). */
    public static boolean appendPermissionIfNeeded(Activity activity, java.util.List<String> permissions) {
        if (activity == null || activity.isFinishing() || permissions == null
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.M || hasPermission(activity)) return false;
        if (!permissionRequested.compareAndSet(false, true)) return false;
        // Android 12+ bắt buộc xin COARSE cùng FINE. Android < 13 có thể FINE đã được thêm cho Wi-Fi.
        if (!permissions.contains(Manifest.permission.ACCESS_FINE_LOCATION)) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        return true;
    }

    private static boolean hasPermission(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Gửi ngay rồi lặp lại mỗi 30 phút. Gọi lại được nhiều lần (reconnect). */
    public static void start(Context context, Socket socket, String machineCode) {
        if (context == null || socket == null || machineCode == null || machineCode.isEmpty()) return;
        Context app = context.getApplicationContext();
        handler.post(() -> {
            if (repeat != null) handler.removeCallbacks(repeat);
            repeat = new Runnable() {
                @Override
                public void run() {
                    reportOnce(app, socket, machineCode);
                    handler.postDelayed(this, REPEAT_MS);
                }
            };
            repeat.run();
        });
    }

    private static void reportOnce(Context context, Socket socket, String machineCode) {
        if (!socket.connected() || !hasPermission(context)) return;
        LocationManager manager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (manager == null) return;
        try {
            if (activeListener != null) manager.removeUpdates(activeListener);

            Location last = null;
            for (String provider : manager.getProviders(true)) {
                Location candidate = manager.getLastKnownLocation(provider);
                if (candidate != null && (last == null || candidate.getTime() > last.getTime())) last = candidate;
            }
            if (last != null) emit(socket, machineCode, last);

            // Xin một lần định vị mới; lấy được thì gửi đè.
            LocationListener listener = new LocationListener() {
                @Override
                public void onLocationChanged(Location location) {
                    emit(socket, machineCode, location);
                    try { manager.removeUpdates(this); } catch (Exception ignored) { }
                }
                @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
                @Override public void onProviderEnabled(String provider) { }
                @Override public void onProviderDisabled(String provider) { }
            };
            activeListener = listener;
            String provider = manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                    ? LocationManager.NETWORK_PROVIDER
                    : manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ? LocationManager.GPS_PROVIDER : null;
            if (provider == null) return;
            manager.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper());
            handler.postDelayed(() -> {
                try { manager.removeUpdates(listener); } catch (Exception ignored) { }
            }, FIX_TIMEOUT_MS);
        } catch (Exception e) {
            // SecurityException / máy không có provider — bỏ qua, không ảnh hưởng app.
            Log.w(TAG, "report failed: " + e.getMessage());
        }
    }

    private static void emit(Socket socket, String machineCode, Location location) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("machineCode", machineCode);
            payload.put("lat", location.getLatitude());
            payload.put("lng", location.getLongitude());
            if (location.hasAccuracy()) payload.put("accuracy", (double) location.getAccuracy());
            socket.emit("machine-location", payload);
        } catch (Exception e) {
            Log.w(TAG, "emit failed: " + e.getMessage());
        }
    }
}
