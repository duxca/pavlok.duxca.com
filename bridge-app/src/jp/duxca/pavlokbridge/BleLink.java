package jp.duxca.pavlokbridge;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Maintains a BLE connection to the Pavlok 2 and serializes GATT operations.
 * Subscribes only to shock characteristic (0x1003) notifications. It never
 * subscribes to alarm notifications or writes any other CCCD (see DESIGN.md).
 *
 * The target device is not hardcoded: its BLE address and advertised name
 * are read at runtime from device.txt in the app-specific external files
 * dir (the same location and delivery pattern as relay-token.txt; see
 * RelayClient). Format: line 1 = BLE address, line 2 = device name.
 * If the file is missing or unreadable, no connection is attempted and
 * the reason is logged. The configured values themselves are never logged.
 */
@SuppressLint("MissingPermission")
final class BleLink {
    private static final String TAG = "PavlokBridge/BLE";
    private static final String DEVICE_FILE_NAME = "device.txt";
    private static final UUID CCCD_UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    interface Listener {
        void onStateChanged();
    }

    private final Context ctx;
    private final BluetoothAdapter adapter;
    private final File deviceFile;
    private volatile String configAddress;
    private volatile String configName;
    private volatile String discoveredAddress;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinkedBlockingQueue<Op> queue = new LinkedBlockingQueue<>();
    private volatile boolean running = false;
    private Thread worker;

    volatile Listener listener;
    volatile String state = "idle";
    volatile boolean servicesReady = false;
    volatile Integer batteryPercent = null;
    volatile long batteryReadAtMs = 0;
    volatile String lastWriteSummary = null;
    volatile String gattTree = "";
    volatile boolean shockNotifySubscribed = false;
    volatile String shockNotifyState = "not-requested";
    volatile int shockNotifyGattStatus = -1;
    volatile long shockNotifyUpdatedAtMs = 0;
    volatile String lastShockNotificationHex = null;
    volatile long lastShockNotificationAtMs = 0;
    volatile int shockNotificationCount = 0;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic chVibrate, chBeep, chShock, chBattery;
    private Op pendingOp;
    private int consecutiveFailures = 0;
    private long reconnectDelayMs = 3000;

    BleLink(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm != null ? bm.getAdapter() : null;
        File dir = ctx.getExternalFilesDir(null);
        this.deviceFile = dir != null ? new File(dir, DEVICE_FILE_NAME) : null;
    }

    /**
     * (Re)reads device.txt. On success stores the address/name and returns
     * true. On any failure clears the stored config, logs only the reason
     * (never the file contents), and returns false.
     */
    private boolean loadDeviceConfig() {
        if (deviceFile == null) {
            Log.w(TAG, "device config unavailable: external files dir not available");
            configAddress = null;
            configName = null;
            return false;
        }
        String address;
        String name;
        try (FileInputStream in = new FileInputStream(deviceFile);
             BufferedReader r = new BufferedReader(
                 new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String l1 = r.readLine();
            String l2 = r.readLine();
            address = l1 == null ? "" : l1.trim();
            name = l2 == null ? "" : l2.trim();
        } catch (IOException e) {
            Log.w(TAG, "device config unreadable (" + DEVICE_FILE_NAME + "): "
                + e.getClass().getSimpleName());
            configAddress = null;
            configName = null;
            return false;
        }
        if (address.isEmpty() || name.isEmpty()) {
            Log.w(TAG, "device config incomplete (" + DEVICE_FILE_NAME
                + "): expected line 1 = BLE address, line 2 = device name");
            configAddress = null;
            configName = null;
            return false;
        }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            Log.w(TAG, "device config invalid (" + DEVICE_FILE_NAME
                + "): line 1 is not a valid BLE address");
            configAddress = null;
            configName = null;
            return false;
        }
        configAddress = address;
        configName = name;
        return true;
    }

    /** Address currently targeted: scan-discovered this run, else the configured one. */
    String mac() {
        String d = discoveredAddress;
        return d != null ? d : configAddress;
    }

    private String connectAddress() {
        String d = discoveredAddress;
        return d != null ? d : configAddress;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        worker = new Thread(this::workerLoop, "ble-worker");
        worker.setDaemon(true);
        worker.start();
        connect();
    }

    synchronized void stop() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
        queue.clear();
        if (worker != null) worker.interrupt();
        setState("stopped");
    }

    void reconnectNow() {
        consecutiveFailures = 0;
        reconnectDelayMs = 3000;
        if (gatt != null) {
            try { gatt.disconnect(); gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
        connect();
    }

    private void setState(String s) {
        state = s;
        Listener l = listener;
        if (l != null) l.onStateChanged();
    }

    // ----- connection management -----

    private void connect() {
        if (!running) return;
        if (adapter == null || !adapter.isEnabled()) {
            setState("bluetooth-off");
            scheduleReconnect();
            return;
        }
        if (!loadDeviceConfig()) {
            // No usable device config: do not attempt a connection and do
            // not schedule retries. Placing device.txt and restarting the
            // service (or triggering a manual reconnect) picks it up.
            setState("no-device-config");
            return;
        }
        setState("connecting");
        try {
            BluetoothDevice dev = adapter.getRemoteDevice(connectAddress());
            gatt = dev.connectGatt(ctx, false, callback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) throw new IllegalStateException("connectGatt returned null");
        } catch (Exception e) {
            Log.w(TAG, "connect failed: " + e);
            onConnectFailed();
        }
    }

    private void onConnectFailed() {
        servicesReady = false;
        consecutiveFailures++;
        if (consecutiveFailures >= 3) {
            scanForDevice();
        } else {
            scheduleReconnect();
        }
    }

    private void scheduleReconnect() {
        if (!running) return;
        long delay = reconnectDelayMs;
        reconnectDelayMs = Math.min(reconnectDelayMs * 2, 60000);
        handler.postDelayed(this::connect, delay);
    }

    private void scanForDevice() {
        if (!running || adapter == null) return;
        if (!loadDeviceConfig()) {
            setState("no-device-config");
            return;
        }
        setState("scanning");
        final String wantName = configName;
        final String wantAddress = configAddress;
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) { scheduleReconnect(); return; }
        ScanCallback cb = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult result) {
                BluetoothDevice d = result.getDevice();
                String name = d.getName();
                if (name == null && result.getScanRecord() != null) {
                    name = result.getScanRecord().getDeviceName();
                }
                if (wantName.equals(name) || wantAddress.equals(d.getAddress())) {
                    try { scanner.stopScan(this); } catch (Exception ignored) {}
                    discoveredAddress = d.getAddress();
                    consecutiveFailures = 0;
                    reconnectDelayMs = 3000;
                    handler.post(BleLink.this::connect);
                }
            }
            @Override public void onScanFailed(int errorCode) {
                handler.post(BleLink.this::scheduleReconnect);
            }
        };
        try {
            scanner.startScan(cb);
            handler.postDelayed(() -> {
                try { scanner.stopScan(cb); } catch (Exception ignored) {}
                if (running && !servicesReady && "scanning".equals(state)) scheduleReconnect();
            }, 15000);
        } catch (Exception e) {
            Log.w(TAG, "scan failed: " + e);
            scheduleReconnect();
        }
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setState("discovering");
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                try { g.close(); } catch (Exception ignored) {}
                if (gatt == g) gatt = null;
                servicesReady = false;
                batteryPercent = null;
                shockNotifySubscribed = false;
                shockNotifyState = "disconnected";
                shockNotifyGattStatus = -1;
                shockNotifyUpdatedAtMs = System.currentTimeMillis();
                failPending(new IllegalStateException("disconnected"));
                setState("disconnected");
                onConnectFailed();
            }
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) { g.disconnect(); return; }
            chVibrate = chBeep = chShock = chBattery = null;
            StringBuilder tree = new StringBuilder();
            for (BluetoothGattService svc : g.getServices()) {
                tree.append(svc.getUuid()).append('\n');
                for (BluetoothGattCharacteristic ch : svc.getCharacteristics()) {
                    tree.append("  ").append(ch.getUuid()).append('\n');
                    String shortId = shortId(ch.getUuid());
                    if (shortId == null) continue;
                    switch (shortId) {
                        case "1001": chVibrate = ch; break;
                        case "1002": chBeep = ch; break;
                        case "1003": chShock = ch; break;
                        case "2a19": chBattery = ch; break;
                        default: break;
                    }
                }
            }
            gattTree = tree.toString();
            servicesReady = chShock != null;
            shockNotifySubscribed = false;
            shockNotifyGattStatus = -1;
            shockNotifyUpdatedAtMs = System.currentTimeMillis();
            lastShockNotificationHex = null;
            lastShockNotificationAtMs = 0;
            shockNotificationCount = 0;
            if (chShock == null) {
                shockNotifyState = "unavailable";
            } else if ((chShock.getProperties()
                    & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) {
                shockNotifyState = "unsupported";
            } else {
                shockNotifyState = "pending";
                queue.offer(new Op(Op.SUBSCRIBE, chShock, null));
            }
            consecutiveFailures = 0;
            reconnectDelayMs = 3000;
            setState(servicesReady ? "connected" : "connected-no-shock-char");
            Log.i(TAG, "services discovered, shock char: " + (chShock != null));
        }

        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            Op op = pendingOp;
            if (op != null && op.kind == Op.WRITE) {
                op.status = status;
                op.latch.countDown();
            }
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            Op op = pendingOp;
            if (op != null && op.kind == Op.SUBSCRIBE
                    && CCCD_UUID.equals(descriptor.getUuid())
                    && op.ch != null
                    && descriptor.getCharacteristic().getUuid().equals(op.ch.getUuid())) {
                op.status = status;
                op.latch.countDown();
            }
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            recordShockNotification(ch, value);
        }

        // Legacy notification callback for API < 33 devices; harmless on newer ones.
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            recordShockNotification(ch, ch.getValue());
        }

        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value, int status) {
            Op op = pendingOp;
            if (op != null && op.kind == Op.READ) {
                op.status = status;
                op.value = value;
                op.latch.countDown();
            }
        }

        // Legacy read callback for API < 33 devices; harmless on newer ones.
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            Op op = pendingOp;
            if (op != null && op.kind == Op.READ) {
                op.status = status;
                op.value = ch.getValue();
                op.latch.countDown();
            }
        }
    };

    private void recordShockNotification(BluetoothGattCharacteristic ch, byte[] value) {
        if (ch == null || chShock == null || !ch.getUuid().equals(chShock.getUuid())) return;
        byte[] copy = value == null ? new byte[0] : value.clone();
        lastShockNotificationHex = Payloads.hex(copy);
        lastShockNotificationAtMs = System.currentTimeMillis();
        shockNotificationCount++;
        Log.i(TAG, "shock notification: " + lastShockNotificationHex);
        Listener l = listener;
        if (l != null) l.onStateChanged();
    }

    /** Extracts the short id ("1001", "2a19") from a Bluetooth-base UUID, or null. */
    private static String shortId(UUID uuid) {
        String s = uuid.toString().toLowerCase();
        if (!s.endsWith("-0000-1000-8000-00805f9b34fb")) return null;
        String head = s.substring(0, 8);
        if (head.startsWith("0000")) return head.substring(4);
        if (head.startsWith("156e")) return head.substring(4);
        return null;
    }

    // ----- serialized GATT operations -----

    private static final class Op {
        static final int WRITE = 1, READ = 2, SUBSCRIBE = 3;
        final int kind;
        final BluetoothGattCharacteristic ch;
        final byte[] data;
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile int status = -1;
        volatile byte[] value;
        Op(int kind, BluetoothGattCharacteristic ch, byte[] data) {
            this.kind = kind; this.ch = ch; this.data = data;
        }
    }

    private void failPending(Exception e) {
        Op op = pendingOp;
        if (op != null) { op.status = -999; op.latch.countDown(); }
    }

    private void workerLoop() {
        while (running) {
            Op op;
            try { op = queue.take(); }
            catch (InterruptedException e) { return; }
            pendingOp = op;
            try {
                BluetoothGatt g = gatt;
                if (g == null || !servicesReady) {
                    op.status = -998;
                } else if (op.kind == Op.WRITE) {
                    boolean started;
                    if (Build.VERSION.SDK_INT >= 33) {
                        int rc = g.writeCharacteristic(op.ch, op.data,
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                        started = (rc == BluetoothGatt.GATT_SUCCESS);
                    } else {
                        op.ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                        op.ch.setValue(op.data);
                        started = g.writeCharacteristic(op.ch);
                    }
                    if (!started) op.status = -997;
                    else if (!op.latch.await(5, TimeUnit.SECONDS)) op.status = -996;
                } else if (op.kind == Op.SUBSCRIBE) {
                    shockNotifyState = "pending";
                    shockNotifyUpdatedAtMs = System.currentTimeMillis();
                    if (op.ch != chShock) {
                        op.status = -993;
                    } else if (!g.setCharacteristicNotification(op.ch, true)) {
                        op.status = -990;
                    } else {
                        BluetoothGattDescriptor cccd = op.ch.getDescriptor(CCCD_UUID);
                        if (cccd == null) {
                            op.status = -989;
                        } else {
                            boolean started;
                            if (Build.VERSION.SDK_INT >= 33) {
                                int rc = g.writeDescriptor(cccd,
                                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                started = (rc == BluetoothGatt.GATT_SUCCESS);
                            } else {
                                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                                started = g.writeDescriptor(cccd);
                            }
                            if (!started) op.status = -988;
                            else if (!op.latch.await(5, TimeUnit.SECONDS)) op.status = -987;
                        }
                    }
                    shockNotifyGattStatus = op.status;
                    shockNotifySubscribed = op.status == BluetoothGatt.GATT_SUCCESS;
                    shockNotifyState = shockNotifySubscribed ? "subscribed" : "failed";
                    shockNotifyUpdatedAtMs = System.currentTimeMillis();
                    Log.i(TAG, "shock notification subscription: " + shockNotifyState
                        + " gatt " + op.status);
                } else { // READ
                    if (!g.readCharacteristic(op.ch)) op.status = -997;
                    else if (!op.latch.await(5, TimeUnit.SECONDS)) op.status = -996;
                }
            } catch (Exception e) {
                op.status = -995;
                Log.w(TAG, "gatt op failed: " + e);
            } finally {
                pendingOp = null;
                op.latch.countDown();
            }
        }
    }

    /** Writes bytes to the named stimulus characteristic; returns GATT status (0 = success). */
    int writeStimulus(String type, byte[] payload) throws InterruptedException {
        BluetoothGattCharacteristic ch;
        switch (type) {
            case "zap": ch = chShock; break;
            case "vibrate": ch = chVibrate; break;
            case "beep": ch = chBeep; break;
            default: return -994;
        }
        if (ch == null) return -993;
        Op op = new Op(Op.WRITE, ch, payload);
        queue.put(op);
        op.latch.await(8, TimeUnit.SECONDS);
        lastWriteSummary = type + " " + Payloads.hex(payload) + " -> gatt " + op.status;
        Listener l = listener;
        if (l != null) l.onStateChanged();
        return op.status;
    }

    /** Reads the battery characteristic through the same serialized queue. */
    Integer readBattery() {
        BluetoothGattCharacteristic ch = chBattery;
        if (ch == null || !servicesReady) return batteryPercent;
        Op op = new Op(Op.READ, ch, null);
        try {
            queue.put(op);
            op.latch.await(6, TimeUnit.SECONDS);
            if (op.status == BluetoothGatt.GATT_SUCCESS && op.value != null && op.value.length >= 1) {
                batteryPercent = op.value[0] & 0xFF;
                batteryReadAtMs = System.currentTimeMillis();
            }
        } catch (InterruptedException ignored) {}
        return batteryPercent;
    }
}
