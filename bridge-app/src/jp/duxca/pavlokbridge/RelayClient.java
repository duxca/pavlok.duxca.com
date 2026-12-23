package jp.duxca.pavlokbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Long-poll client for the self-hosted relay server (https://pavlok.duxca.com).
 *
 * The subscribe token lives in relay-token.txt in the app-specific external
 * files dir (same delivery pattern as token.txt, written there via rish).
 * It is re-read on every poll cycle so it can be replaced without reinstalling,
 * and it is never logged. Commands are deduplicated by a persisted seq
 * watermark: rewound or duplicate seqs and expired commands are discarded
 * without execution and without ack. Executed commands (ping and stimuli)
 * are reported back with POST /ack.
 */
final class RelayClient {
    private static final String TAG = "PavlokBridge/Relay";
    private static final String BASE_URL = "https://pavlok.duxca.com";
    private static final String USER_AGENT = "pavlok-bridge/0.2.2";
    private static final String PREF_LAST_SEQ = "relay_last_seq";

    private final Context ctx;
    private final BleLink ble;
    private final File tokenFile;
    private volatile boolean running = false;
    private Thread thread;

    volatile String state = "stopped";
    volatile long lastPollAtMs = 0;
    volatile long lastReceivedSeq = -1;
    volatile long lastReceivedAtMs = 0;
    volatile long lastAckSeq = -1;
    volatile long lastAckAtMs = 0;
    volatile long lastPingAtMs = 0;
    volatile int discardedDuplicate = 0;
    volatile int discardedExpired = 0;
    volatile String lastCommandSummary = null;
    volatile String lastError = null;

    RelayClient(Context ctx, BleLink ble) {
        this.ctx = ctx.getApplicationContext();
        this.ble = ble;
        File dir = ctx.getExternalFilesDir(null);
        this.tokenFile = dir != null ? new File(dir, "relay-token.txt") : null;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        state = "starting";
        thread = new Thread(this::loop, "relay-poll");
        thread.setDaemon(true);
        thread.start();
    }

    synchronized void stop() {
        running = false;
        state = "stopped";
        if (thread != null) thread.interrupt();
    }

    private long lastProcessedSeq() {
        SharedPreferences p = ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE);
        return p.getLong(PREF_LAST_SEQ, -1);
    }

    private void setLastProcessedSeq(long seq) {
        ctx.getSharedPreferences("bridge", Context.MODE_PRIVATE)
            .edit().putLong(PREF_LAST_SEQ, seq).apply();
    }

    /** Reads the subscribe token from the external file; null if absent. Never logged. */
    private String readToken() {
        if (tokenFile == null) return null;
        try (FileInputStream in = new FileInputStream(tokenFile);
             BufferedReader r = new BufferedReader(
                 new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line = r.readLine();
            if (line == null) return null;
            String t = line.trim();
            return t.isEmpty() ? null : t;
        } catch (IOException e) {
            return null;
        }
    }

    private void loop() {
        long backoffMs = 5000;
        while (running) {
            String token = readToken();
            if (token == null) {
                state = "no-token";
                if (!sleep(15000)) return;
                continue;
            }
            try {
                lastPollAtMs = System.currentTimeMillis();
                PollResult res = pollOnce(token);
                if (res.code == 204) {
                    state = "polling";
                    lastError = null;
                    backoffMs = 5000;
                } else if (res.code == 200 && res.command != null) {
                    state = "polling";
                    lastError = null;
                    backoffMs = 5000;
                    handleCommand(res.command, token);
                } else if (res.code == 401) {
                    state = "unauthorized";
                    lastError = "poll returned 401";
                    if (!sleep(60000)) return;
                } else {
                    state = "http-error";
                    lastError = "poll returned " + res.code;
                    if (!sleep(backoffMs)) return;
                    backoffMs = Math.min(backoffMs * 2, 60000);
                }
            } catch (IOException e) {
                state = "io-error";
                lastError = e.getClass().getSimpleName();
                Log.w(TAG, "poll failed: " + e);
                if (!sleep(backoffMs)) return;
                backoffMs = Math.min(backoffMs * 2, 60000);
            } catch (Exception e) {
                state = "error";
                lastError = e.getClass().getSimpleName();
                Log.w(TAG, "poll loop error: " + e);
                if (!sleep(backoffMs)) return;
                backoffMs = Math.min(backoffMs * 2, 60000);
            }
        }
    }

    private boolean sleep(long ms) {
        try { Thread.sleep(ms); return running; }
        catch (InterruptedException e) { return false; }
    }

    private static final class PollResult {
        final int code;
        final JSONObject command;
        PollResult(int code, JSONObject command) { this.code = code; this.command = command; }
    }

    private PollResult pollOnce(String token) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(BASE_URL + "/poll").openConnection();
        try {
            c.setRequestMethod("GET");
            c.setConnectTimeout(15000);
            // Server holds the poll up to 50 s; allow generous margin.
            c.setReadTimeout(75000);
            c.setRequestProperty("User-Agent", USER_AGENT);
            c.setRequestProperty("Authorization", "Bearer " + token);
            int code = c.getResponseCode();
            if (code != 200) return new PollResult(code, null);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            try {
                return new PollResult(200, new JSONObject(sb.toString()));
            } catch (JSONException e) {
                Log.w(TAG, "poll returned unparseable body");
                return new PollResult(-1, null);
            }
        } finally {
            c.disconnect();
        }
    }

    private void handleCommand(JSONObject cmd, String token) {
        long seq = cmd.optLong("seq", -1);
        String type = cmd.optString("type", "");
        long expiresAt = cmd.optLong("expires_at", 0);
        if (seq < 0) {
            Log.w(TAG, "command without valid seq discarded");
            return;
        }
        lastReceivedSeq = seq;
        lastReceivedAtMs = System.currentTimeMillis();

        if (seq <= lastProcessedSeq()) {
            discardedDuplicate++;
            lastCommandSummary = "discarded duplicate/rewound seq " + seq;
            Log.i(TAG, "discarded duplicate/rewound seq " + seq);
            return;
        }
        if (expiresAt <= System.currentTimeMillis()) {
            discardedExpired++;
            setLastProcessedSeq(seq);
            lastCommandSummary = "discarded expired seq " + seq;
            Log.i(TAG, "discarded expired seq " + seq);
            return;
        }

        boolean ok;
        String detail;
        if ("ping".equals(type)) {
            lastPingAtMs = System.currentTimeMillis();
            ok = true;
            detail = "ping";
        } else if ("zap".equals(type) || "vibrate".equals(type) || "beep".equals(type)) {
            int value = cmd.optInt("value", -1);
            int count = cmd.optInt("count", 1);
            if (value < 1 || value > 100) {
                ok = false; detail = "value must be 1..100";
            } else if (count < 1 || count > 7) {
                ok = false; detail = "count must be 1..7";
            } else if (!ble.servicesReady) {
                ok = false; detail = "not connected";
            } else {
                byte[] payload = "zap".equals(type)
                    ? Payloads.zap(value, count)
                    : Payloads.vibrateOrBeep(value, count, 0.65, 0.65);
                int status;
                try { status = ble.writeStimulus(type, payload); }
                catch (InterruptedException e) { status = -1; }
                ok = status == 0;
                detail = "gatt " + status;
            }
        } else {
            ok = false;
            detail = "unknown type";
        }

        setLastProcessedSeq(seq);
        lastCommandSummary = type + " seq " + seq + " -> " + (ok ? "ok" : detail);
        Log.i(TAG, "command " + lastCommandSummary);
        ack(token, seq, ok, detail);
    }

    private void ack(String token, long seq, boolean ok, String detail) {
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject();
            body.put("seq", seq);
            body.put("ok", ok);
            body.put("detail", detail);
            byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
            c = (HttpURLConnection) new URL(BASE_URL + "/ack").openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", USER_AGENT);
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            try (OutputStream out = c.getOutputStream()) { out.write(data); }
            int code = c.getResponseCode();
            if (code == 200) {
                lastAckSeq = seq;
                lastAckAtMs = System.currentTimeMillis();
            } else {
                Log.w(TAG, "ack for seq " + seq + " returned " + code);
            }
        } catch (Exception e) {
            // The command already ran; a lost ack must not trigger re-execution.
            // The persisted seq watermark makes any redelivery a duplicate.
            Log.w(TAG, "ack for seq " + seq + " failed: " + e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    JSONObject statusJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("state", state);
        o.put("tokenConfigured", readToken() != null);
        if (lastPollAtMs > 0) o.put("lastPollAtMs", lastPollAtMs);
        o.put("lastReceivedSeq", lastReceivedSeq);
        if (lastReceivedAtMs > 0) o.put("lastReceivedAtMs", lastReceivedAtMs);
        o.put("lastProcessedSeq", lastProcessedSeq());
        o.put("lastAckSeq", lastAckSeq);
        if (lastAckAtMs > 0) o.put("lastAckAtMs", lastAckAtMs);
        if (lastPingAtMs > 0) o.put("lastPingAtMs", lastPingAtMs);
        o.put("discardedDuplicate", discardedDuplicate);
        o.put("discardedExpired", discardedExpired);
        o.put("lastCommand", lastCommandSummary == null ? JSONObject.NULL : lastCommandSummary);
        o.put("lastError", lastError == null ? JSONObject.NULL : lastError);
        return o;
    }
}
