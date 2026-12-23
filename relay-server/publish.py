#!/usr/bin/env python3
"""Publish a command to the Pavlok relay server on duxca.

Usage:
  publish.py ping [--ttl 60]
  publish.py zap|vibrate|beep <value 1-100> [--count 1-7] [--ttl 60]
  publish.py state

Config: client.env next to this script (RELAY_URL, PUBLISH_TOKEN).
The seq counter persists in .seq next to this script so seqs never rewind.
Nothing here prints the token.
"""

import argparse
import json
import os
import sys
import time
import urllib.request
import urllib.error

HERE = os.path.dirname(os.path.abspath(__file__))
ENV_PATH = os.path.join(HERE, "client.env")
SEQ_PATH = os.path.join(HERE, ".seq")


def load_env():
    cfg = {}
    with open(ENV_PATH) as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            cfg[k.strip()] = v.strip()
    return cfg


def next_seq():
    try:
        with open(SEQ_PATH) as f:
            seq = int(f.read().strip() or "0")
    except Exception:
        seq = 0
    seq += 1
    tmp = SEQ_PATH + ".tmp"
    with open(tmp, "w") as f:
        f.write(str(seq))
    os.replace(tmp, SEQ_PATH)
    return seq


def request(cfg, method, path, body=None):
    url = cfg["RELAY_URL"].rstrip("/") + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    # Cloudflare in front of the relay blocks the default Python-urllib
    # user agent (error 1010); send an explicit one.
    req.add_header("User-Agent", "pavlok-relay-publish/1.0")
    req.add_header("Authorization", "Bearer " + cfg["PUBLISH_TOKEN"])
    if data is not None:
        req.add_header("Content-Type", "application/json")
    started = time.time()
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            payload = resp.read().decode("utf-8")
            return resp.status, payload, time.time() - started
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8"), time.time() - started


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("type", choices=["ping", "zap", "vibrate", "beep", "state"])
    ap.add_argument("value", nargs="?", type=int)
    ap.add_argument("--count", type=int, default=1)
    ap.add_argument("--ttl", type=int, default=60, help="seconds until the command expires")
    args = ap.parse_args()

    cfg = load_env()
    if args.type == "state":
        code, payload, elapsed = request(cfg, "GET", "/state")
        print("HTTP %d in %.2fs" % (code, elapsed))
        print(payload)
        return 0 if code == 200 else 1

    cmd = {"type": args.type}
    if args.type != "ping":
        if args.value is None or not (1 <= args.value <= 100):
            ap.error("value 1..100 is required for stimulus commands")
        cmd["value"] = args.value
        cmd["count"] = args.count
    cmd["seq"] = next_seq()
    cmd["expires_at"] = int(time.time() * 1000) + args.ttl * 1000

    code, payload, elapsed = request(cfg, "POST", "/publish", cmd)
    print("published seq=%d type=%s -> HTTP %d in %.2fs" % (cmd["seq"], args.type, code, elapsed))
    print(payload)
    return 0 if code == 200 else 1


if __name__ == "__main__":
    sys.exit(main())
