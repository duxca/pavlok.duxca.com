package jp.duxca.pavlokbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/** Foreground service holding the BLE link and the localhost HTTP API. */
public class BridgeService extends Service {
    private static final String TAG = "PavlokBridge/Svc";
    private static final String CHANNEL_ID = "bridge";
    static volatile BridgeService instance;

    private BleLink ble;
    private RelayClient relay;
    private HttpApi http;
    private String token;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    public static void start(Context ctx) {
        Intent i = new Intent(ctx, BridgeService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        token = loadOrCreateToken();
        ble = new BleLink(this);
        ble.listener = this::updateNotification;
        relay = new RelayClient(this, ble);
        http = new HttpApi(ble, token, relay);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, buildNotification("starting"),
            Build.VERSION.SDK_INT >= 29
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE : 0);
        acquireWakeLock();
        acquireWifiLock();
        ble.start();
        relay.start();
        http.start();
        updateNotification();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        releaseWifiLock();
        releaseWakeLock();
        if (http != null) http.stop();
        if (relay != null) relay.stop();
        if (ble != null) ble.stop();
        instance = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // Held for the whole service lifetime (v0.2.1): keeps the CPU runnable
    // with the screen off so the localhost API and the relay long poll keep
    // working through Doze, and may keep the process out of the ROM's bulk
    // background cleanup (unverified; see DESIGN.md). Non-reference-counted:
    // repeated onStartCommand calls must not stack holds.
    private void acquireWakeLock() {
        if (wakeLock == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PavlokBridge:service");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) {
            wakeLock.acquire();
            Log.i(TAG, "wake lock acquired");
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            Log.i(TAG, "wake lock released");
        }
    }

    // Held paired with the wake lock (v0.2.2, mirroring Termux's
    // termux-wake-lock): keeps Wi-Fi fully awake so the relay long poll is
    // not cut by Wi-Fi sleep. This is for poll reachability, not process
    // survival. Same single non-reference-counted hold as the wake lock.
    private void acquireWifiLock() {
        if (wifiLock == null) {
            WifiManager wm = (WifiManager) getApplicationContext()
                .getSystemService(WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "PavlokBridge:service");
            wifiLock.setReferenceCounted(false);
        }
        if (!wifiLock.isHeld()) {
            wifiLock.acquire();
            Log.i(TAG, "wifi lock acquired");
        }
    }

    private void releaseWifiLock() {
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
            Log.i(TAG, "wifi lock released");
        }
    }

    BleLink ble() { return ble; }

    private String loadOrCreateToken() {
        SharedPreferences p = getSharedPreferences("bridge", MODE_PRIVATE);
        String t = p.getString("token", null);
        if (t == null) {
            byte[] raw = new byte[24];
            new SecureRandom().nextBytes(raw);
            StringBuilder sb = new StringBuilder();
            for (byte b : raw) sb.append(String.format("%02x", b & 0xFF));
            t = sb.toString();
            p.edit().putString("token", t).apply();
        }
        // Mirror to the app-specific external dir so Termux / rish can read it.
        try {
            File dir = getExternalFilesDir(null);
            if (dir != null) {
                File f = new File(dir, "token.txt");
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write((t + "\n").getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "token file write failed: " + e);
        }
        return t;
    }

    private Notification buildNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Pavlok Bridge", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Pavlok Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .build();
    }

    private void updateNotification() {
        if (ble == null) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification("BLE: " + ble.state
            + (ble.batteryPercent != null ? " / battery " + ble.batteryPercent + "%" : "")));
    }
}
