package jp.duxca.pavlokbridge;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Minimal HTTP API on 127.0.0.1 only, token-authenticated.
 * Endpoints: GET /status, POST /stimulus {"type","value","count"}.
 */
final class HttpApi {
    private static final String TAG = "PavlokBridge/HTTP";
    static final int PORT = 17603;

    private final BleLink ble;
    private final RelayClient relay;
    private final byte[] tokenBytes;
    private final long startedAtMs = System.currentTimeMillis();
    private volatile boolean running = false;
    private ServerSocket server;

    HttpApi(BleLink ble, String token, RelayClient relay) {
        this.ble = ble;
        this.relay = relay;
        this.tokenBytes = token.getBytes(StandardCharsets.UTF_8);
    }

    void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::acceptLoop, "http-accept");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        running = false;
        if (server != null) {
            try { server.close(); } catch (IOException ignored) {}
            server = null;
        }
    }

    private void acceptLoop() {
        try {
            server = new ServerSocket(PORT, 8, InetAddress.getByName("127.0.0.1"));
            while (running) {
                Socket s = server.accept();
                Thread w = new Thread(() -> handle(s), "http-worker");
                w.setDaemon(true);
                w.start();
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "server socket failed: " + e);
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(10000);
            BufferedReader in = new BufferedReader(
                new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String requestLine = in.readLine();
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) { respond(sock, 400, err("bad request line")); return; }
            String method = parts[0], path = parts[1];

            String token = null;
            int contentLength = 0;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon < 0) continue;
                String name = line.substring(0, colon).trim().toLowerCase();
                String value = line.substring(colon + 1).trim();
                if (name.equals("x-bridge-token")) token = value;
                else if (name.equals("authorization") && value.toLowerCase().startsWith("bearer "))
                    token = value.substring(7).trim();
                else if (name.equals("content-length")) {
                    try { contentLength = Integer.parseInt(value); } catch (NumberFormatException ignored) {}
                }
            }
            if (token == null || !MessageDigest.isEqual(tokenBytes, token.getBytes(StandardCharsets.UTF_8))) {
                respond(sock, 401, err("unauthorized"));
                return;
            }

            if ("GET".equals(method) && "/status".equals(path)) {
                respond(sock, 200, statusJson());
            } else if ("POST".equals(method) && "/stimulus".equals(path)) {
                char[] buf = new char[Math.min(contentLength, 4096)];
                int read = 0;
                while (read < buf.length) {
                    int n = in.read(buf, read, buf.length - read);
                    if (n < 0) break;
                    read += n;
                }
                respond(sock, 200, stimulus(new String(buf, 0, read)));
            } else {
                respond(sock, 404, err("not found"));
            }
        } catch (Exception e) {
            Log.w(TAG, "request handling failed: " + e);
        }
    }

    private JSONObject statusJson() throws JSONException {
        // Refresh battery at most once a minute, inline (queue-serialized).
        if (ble.servicesReady && System.currentTimeMillis() - ble.batteryReadAtMs > 60000) {
            ble.readBattery();
        }
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("bleState", ble.state);
        o.put("connected", ble.servicesReady);
        o.put("mac", ble.mac());
        if (ble.batteryPercent != null) o.put("battery", ble.batteryPercent);
        o.put("shockNotifySubscribed", ble.shockNotifySubscribed);
        o.put("shockNotifyState", ble.shockNotifyState);
        o.put("shockNotifyGattStatus", ble.shockNotifyGattStatus);
        if (ble.shockNotifyUpdatedAtMs > 0) o.put("shockNotifyUpdatedAtMs", ble.shockNotifyUpdatedAtMs);
        o.put("shockNotificationCount", ble.shockNotificationCount);
        o.put("lastShockNotificationHex", ble.lastShockNotificationHex == null
            ? JSONObject.NULL : ble.lastShockNotificationHex);
        if (ble.lastShockNotificationAtMs > 0) {
            o.put("lastShockNotificationAtMs", ble.lastShockNotificationAtMs);
        }
        o.put("lastWrite", ble.lastWriteSummary == null ? JSONObject.NULL : ble.lastWriteSummary);
        o.put("relay", relay != null ? relay.statusJson() : JSONObject.NULL);
        o.put("uptimeSec", (System.currentTimeMillis() - startedAtMs) / 1000);
        return o;
    }

    private JSONObject stimulus(String body) throws JSONException {
        JSONObject req;
        try { req = new JSONObject(body); }
        catch (JSONException e) { return err("invalid json"); }
        String type = req.optString("type", "");
        int value = req.optInt("value", -1);
        int count = req.optInt("count", 1);
        if (!type.equals("zap") && !type.equals("vibrate") && !type.equals("beep")) {
            return err("type must be zap, vibrate or beep");
        }
        if (value < 1 || value > 100) return err("value must be 1..100");
        if (count < 1 || count > 7) return err("count must be 1..7");
        if (!ble.servicesReady) return err("not connected");

        byte[] payload = type.equals("zap")
            ? Payloads.zap(value, count)
            : Payloads.vibrateOrBeep(value, count, 0.65, 0.65);
        int status;
        try { status = ble.writeStimulus(type, payload); }
        catch (InterruptedException e) { return err("interrupted"); }
        JSONObject o = new JSONObject();
        o.put("ok", status == 0);
        o.put("type", type);
        o.put("value", value);
        o.put("count", count);
        o.put("payloadHex", Payloads.hex(payload));
        o.put("gattStatus", status);
        return o;
    }

    private static JSONObject err(String msg) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("error", msg);
        return o;
    }

    private void respond(Socket sock, int code, JSONObject body) throws IOException {
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " \r\n"
            + "Content-Type: application/json\r\n"
            + "Content-Length: " + data.length + "\r\n"
            + "Connection: close\r\n\r\n";
        OutputStream out = sock.getOutputStream();
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }
}
