#!/usr/bin/env python3
"""Pavlok relay server: publish / long-poll command queue.

Stdlib only. Muse publishes a command with POST /publish; the bridge on
the phone long-polls GET /poll (held up to HOLD_SECONDS) and executes what
arrives. Commands carry a publisher-assigned seq and an expiry; expired
commands are dropped server-side and the bridge re-checks expiry itself.

Endpoints:
  POST /publish  (Bearer PUBLISH_TOKEN)   {seq,type,value,count,expires_at}
  GET  /poll     (Bearer SUBSCRIBE_TOKEN) -> one command JSON, or 204
  POST /ack      (Bearer SUBSCRIBE_TOKEN) {seq,ok,detail}
  GET  /state    (Bearer PUBLISH_TOKEN)   queue/delivery diagnostics

Config comes from the environment (systemd EnvironmentFile):
  PUBLISH_TOKEN, SUBSCRIBE_TOKEN (required), LISTEN_HOST, LISTEN_PORT.
Tokens are never logged.

Resource limits (F-01 / F-02), all overridable via environment:
  MAX_CONCURRENT_REQUESTS  (default 32)   - simultaneous in-flight requests
  SOCKET_TIMEOUT_SECONDS   (default 30)   - per socket read/write timeout
  MAX_POLL_WAITERS         (default 8)    - simultaneous long-poll waiters
  MAX_QUEUE_LENGTH         (default 100)  - max queued commands
  MAX_TTL_MS               (default 3600000, i.e. 1 hour) - max command TTL
  STATE_QUEUED_SEQS_LIMIT  (default 20)   - max queued_seqs returned by /state
"""

import hmac
import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOLD_SECONDS = 50.0
MAX_BODY = 8192
TYPES = {"ping", "zap", "vibrate", "beep"}


def _env_int(name, default):
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    try:
        value = int(raw)
    except ValueError:
        return default
    return value if value > 0 else default


def _env_float(name, default):
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    try:
        value = float(raw)
    except ValueError:
        return default
    return value if value > 0 else default


PUBLISH_TOKEN = os.environ.get("PUBLISH_TOKEN", "")
SUBSCRIBE_TOKEN = os.environ.get("SUBSCRIBE_TOKEN", "")
HOST = os.environ.get("LISTEN_HOST", "127.0.0.1")
PORT = int(os.environ.get("LISTEN_PORT", "17611"))

# F-01 limits
MAX_CONCURRENT_REQUESTS = _env_int("MAX_CONCURRENT_REQUESTS", 32)
SOCKET_TIMEOUT_SECONDS = _env_float("SOCKET_TIMEOUT_SECONDS", 30.0)
MAX_POLL_WAITERS = _env_int("MAX_POLL_WAITERS", 8)

# F-02 limits
MAX_QUEUE_LENGTH = _env_int("MAX_QUEUE_LENGTH", 100)
MAX_TTL_MS = _env_int("MAX_TTL_MS", 3600 * 1000)
STATE_QUEUED_SEQS_LIMIT = _env_int("STATE_QUEUED_SEQS_LIMIT", 20)

_request_semaphore = threading.BoundedSemaphore(MAX_CONCURRENT_REQUESTS)
_poll_semaphore = threading.BoundedSemaphore(MAX_POLL_WAITERS)

cond = threading.Condition()
queue = []  # list of command dicts, oldest first
state = {
    "last_publish_at": None,
    "last_poll_at": None,
    "last_ack_seq": None,
    "last_ack_at": None,
    "last_ack_ok": None,
    "last_ack_detail": None,
    "published_total": 0,
    "delivered_total": 0,
    "expired_total": 0,
}


def now_ms():
    return int(time.time() * 1000)


def prune_expired_locked():
    keep = []
    for cmd in queue:
        if cmd["expires_at"] > now_ms():
            keep.append(cmd)
        else:
            state["expired_total"] += 1
    queue[:] = keep


def token_ok(header, expected):
    if not header or not expected:
        return False
    parts = header.split(" ", 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        return False
    return hmac.compare_digest(parts[1].strip(), expected)


class RelayHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    # Larger listen backlog so bursts are not dropped at TCP level before
    # the application can answer 503.
    request_queue_size = 128

    def get_request(self):
        conn, addr = super().get_request()
        # F-01: no connection may block forever on read/write.
        try:
            conn.settimeout(SOCKET_TIMEOUT_SECONDS)
        except OSError:
            pass
        return conn, addr


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        super().setup()
        try:
            self.connection.settimeout(SOCKET_TIMEOUT_SECONDS)
        except OSError:
            pass

    def handle_one_request(self):
        # F-01: cap simultaneous in-flight requests.
        if not _request_semaphore.acquire(blocking=False):
            self.close_connection = True
            try:
                # Best-effort 503; socket may already be unusable.
                data = json.dumps({"ok": False, "error": "too many requests"}).encode("utf-8")
                self.wfile.write(
                    b"HTTP/1.1 503 Service Unavailable\r\n"
                    b"Content-Type: application/json\r\n"
                    b"Content-Length: " + str(len(data)).encode("ascii") + b"\r\n"
                    b"Retry-After: 1\r\n"
                    b"Connection: close\r\n\r\n" + data
                )
                self.wfile.flush()
            except Exception:
                pass
            return
        try:
            super().handle_one_request()
        finally:
            _request_semaphore.release()

    def log_message(self, fmt, *args):
        # Method + path only; never headers (they carry tokens).
        import sys
        sys.stderr.write("%s %s\n" % (self.command, self.path))

    def _send_json(self, code, obj):
        data = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _send_empty(self, code):
        self.send_response(code)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def _read_json(self):
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            return None
        if length <= 0 or length > MAX_BODY:
            return None
        raw = self.rfile.read(length)
        try:
            return json.loads(raw.decode("utf-8"))
        except Exception:
            return None

    def do_POST(self):
        if self.path == "/publish":
            if not token_ok(self.headers.get("Authorization"), PUBLISH_TOKEN):
                return self._send_json(401, {"ok": False, "error": "unauthorized"})
            body = self._read_json()
            if not isinstance(body, dict):
                return self._send_json(400, {"ok": False, "error": "invalid json"})
            seq = body.get("seq")
            typ = body.get("type")
            exp = body.get("expires_at")
            if not isinstance(seq, int) or isinstance(seq, bool) or seq < 0:
                return self._send_json(400, {"ok": False, "error": "seq must be a non-negative integer"})
            if typ not in TYPES:
                return self._send_json(400, {"ok": False, "error": "unknown type"})
            if not isinstance(exp, (int, float)) or isinstance(exp, bool):
                return self._send_json(400, {"ok": False, "error": "expires_at must be epoch ms"})
            cmd = {"seq": seq, "type": typ, "expires_at": int(exp)}
            if typ != "ping":
                value = body.get("value")
                count = body.get("count", 1)
                if not isinstance(value, int) or isinstance(value, bool) or not (1 <= value <= 100):
                    return self._send_json(400, {"ok": False, "error": "value must be 1..100"})
                if not isinstance(count, int) or isinstance(count, bool) or not (1 <= count <= 7):
                    return self._send_json(400, {"ok": False, "error": "count must be 1..7"})
                cmd["value"] = value
                cmd["count"] = count
            now = now_ms()
            if cmd["expires_at"] <= now:
                return self._send_json(400, {"ok": False, "error": "already expired"})
            # F-02: cap TTL
            if cmd["expires_at"] > now + MAX_TTL_MS:
                return self._send_json(400, {"ok": False, "error": "ttl too large", "max_ttl_ms": MAX_TTL_MS})
            queue_full = False
            qlen = 0
            with cond:
                # F-02: prune expired on publish as well
                prune_expired_locked()
                # F-02: explicit rejection when full, never silently drop
                if len(queue) >= MAX_QUEUE_LENGTH:
                    queue_full = True
                    qlen = len(queue)
                else:
                    queue.append(cmd)
                    state["last_publish_at"] = now_ms()
                    state["published_total"] += 1
                    cond.notify_all()
            if queue_full:
                return self._send_json(503, {"ok": False, "error": "queue full", "queue_length": qlen, "max_queue_length": MAX_QUEUE_LENGTH})
            return self._send_json(200, {"ok": True, "queued": True, "seq": seq})
        if self.path == "/ack":
            if not token_ok(self.headers.get("Authorization"), SUBSCRIBE_TOKEN):
                return self._send_json(401, {"ok": False, "error": "unauthorized"})
            body = self._read_json()
            if not isinstance(body, dict) or not isinstance(body.get("seq"), int):
                return self._send_json(400, {"ok": False, "error": "seq required"})
            ok = body.get("ok")
            detail = body.get("detail")
            with cond:
                state["last_ack_seq"] = body["seq"]
                state["last_ack_at"] = now_ms()
                # Keep the execution result: an ack alone does not prove a
                # stimulus was delivered (e.g. BLE disconnected -> ok false).
                state["last_ack_ok"] = ok if isinstance(ok, bool) else None
                state["last_ack_detail"] = detail[:200] if isinstance(detail, str) else None
            return self._send_json(200, {"ok": True})
        return self._send_json(404, {"ok": False, "error": "not found"})

    def do_GET(self):
        if self.path == "/poll":
            if not token_ok(self.headers.get("Authorization"), SUBSCRIBE_TOKEN):
                return self._send_json(401, {"ok": False, "error": "unauthorized"})
            # F-01: cap simultaneous long-poll waiters
            if not _poll_semaphore.acquire(blocking=False):
                return self._send_json(503, {"ok": False, "error": "too many poll waiters", "max_poll_waiters": MAX_POLL_WAITERS})
            try:
                deadline = time.time() + HOLD_SECONDS
                with cond:
                    state["last_poll_at"] = now_ms()
                    while True:
                        prune_expired_locked()
                        if queue:
                            cmd = queue.pop(0)
                            state["delivered_total"] += 1
                            return self._send_json(200, cmd)
                        remaining = deadline - time.time()
                        if remaining <= 0:
                            return self._send_empty(204)
                        cond.wait(timeout=remaining)
            finally:
                _poll_semaphore.release()
        if self.path == "/state":
            if not token_ok(self.headers.get("Authorization"), PUBLISH_TOKEN):
                return self._send_json(401, {"ok": False, "error": "unauthorized"})
            with cond:
                prune_expired_locked()
                snapshot = dict(state)
                snapshot["queue_length"] = len(queue)
                # F-02: cap returned seqs; total is in queue_length
                snapshot["queued_seqs"] = [c["seq"] for c in queue[:STATE_QUEUED_SEQS_LIMIT]]
                snapshot["queued_seqs_truncated"] = len(queue) > STATE_QUEUED_SEQS_LIMIT
            snapshot["ok"] = True
            snapshot["now"] = now_ms()
            return self._send_json(200, snapshot)
        if self.path == "/healthz":
            return self._send_json(200, {"ok": True})
        return self._send_json(404, {"ok": False, "error": "not found"})


def main():
    if not PUBLISH_TOKEN or not SUBSCRIBE_TOKEN:
        raise SystemExit("PUBLISH_TOKEN and SUBSCRIBE_TOKEN must be set")
    if PUBLISH_TOKEN == SUBSCRIBE_TOKEN:
        raise SystemExit("publish and subscribe tokens must differ")
    server = RelayHTTPServer((HOST, PORT), Handler)
    import sys
    sys.stderr.write("pavlok-relay listening on %s:%d\n" % (HOST, PORT))
    server.serve_forever()


if __name__ == "__main__":
    main()
