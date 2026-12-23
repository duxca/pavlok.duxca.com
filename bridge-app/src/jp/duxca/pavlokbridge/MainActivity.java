package jp.duxca.pavlokbridge;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/** Minimal status screen: BLE state, battery, API endpoint, start/stop. */
public class MainActivity extends Activity {
    private TextView status;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        status = new TextView(this);
        status.setTextSize(16);
        root.addView(status);

        Button start = new Button(this);
        start.setText("Start bridge");
        start.setOnClickListener(v -> {
            ensurePermissions();
            BridgeService.start(this);
        });
        root.addView(start);

        Button reconnect = new Button(this);
        reconnect.setText("Reconnect BLE");
        reconnect.setOnClickListener(v -> {
            BridgeService svc = BridgeService.instance;
            if (svc != null && svc.ble() != null) svc.ble().reconnectNow();
        });
        root.addView(reconnect);

        Button stop = new Button(this);
        stop.setText("Stop bridge");
        stop.setOnClickListener(v -> stopService(new Intent(this, BridgeService.class)));
        root.addView(stop);

        setContentView(root);
        ensurePermissions();
        // Auto-start the bridge whenever the screen is opened. External callers
        // (adb shell etc.) cannot start the non-exported service directly, so
        // this is also the supported remote-start path: launch the activity.
        BridgeService.start(this);
    }

    private void ensurePermissions() {
        String[] perms;
        if (Build.VERSION.SDK_INT >= 33) {
            perms = new String[]{
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.POST_NOTIFICATIONS};
        } else {
            perms = new String[]{
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN};
        }
        boolean missing = false;
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing = true;
        }
        if (missing) requestPermissions(perms, 1);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(tick);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }

    private void refresh() {
        BridgeService svc = BridgeService.instance;
        StringBuilder sb = new StringBuilder();
        if (svc == null || svc.ble() == null) {
            sb.append("Bridge service: not running\n");
        } else {
            BleLink ble = svc.ble();
            sb.append("BLE: ").append(ble.state).append('\n');
            sb.append("Device: ").append(ble.mac()).append('\n');
            if (ble.batteryPercent != null) {
                sb.append("Battery: ").append(ble.batteryPercent).append("%\n");
            }
            if (ble.lastWriteSummary != null) {
                sb.append("Last write: ").append(ble.lastWriteSummary).append('\n');
            }
        }
        sb.append("\nAPI: http://127.0.0.1:").append(HttpApi.PORT).append("/status\n");
        File dir = getExternalFilesDir(null);
        sb.append("Token file: ").append(dir == null ? "(unavailable)"
            : new File(dir, "token.txt").getAbsolutePath()).append('\n');
        status.setText(sb.toString());
    }
}
