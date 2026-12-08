#!/usr/bin/env python3
"""GpsTracker server: receives positions from the phone and serves the map dashboard.

Run locally:   python server.py            (listens on 0.0.0.0:8080)
Set token:     set GPSTOKEN=mysecret       (the app must send the same X-Token header)
Deploy on any free Python host (Render, PythonAnywhere, etc.) - it only uses the stdlib.
"""
import json
import os
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PORT = int(os.environ.get("PORT", "8080"))
TOKEN = os.environ.get("GPSTOKEN", "")
DATA_FILE = Path(__file__).with_name("data.json")
MAX_TRACK = 2000

state = {"track": [], "events": []}
if DATA_FILE.exists():
    try:
        state = json.loads(DATA_FILE.read_text())
    except Exception:
        pass


def save():
    try:
        DATA_FILE.write_text(json.dumps(state))
    except Exception:
        pass


class Handler(BaseHTTPRequestHandler):
    def _send(self, code, body, ctype="application/json"):
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(data)

    def _auth_ok(self):
        return not TOKEN or self.headers.get("X-Token") == TOKEN

    def do_POST(self):
        if self.path != "/api/location" or not self._auth_ok():
            return self._send(403, {"error": "forbidden"})
        length = int(self.headers.get("Content-Length", 0) or 0)
        try:
            item = json.loads(self.rfile.read(length) or b"{}")
        except Exception:
            return self._send(400, {"error": "bad json"})
        item["received"] = int(time.time() * 1000)
        if item.get("type") == "geofence":
            state["events"].append(item)
            state["events"] = state["events"][-500:]
        else:
            state["track"].append(item)
            state["track"] = state["track"][-MAX_TRACK:]
        save()
        self._send(200, {"ok": True})

    def do_GET(self):
        if self.path == "/" or self.path.startswith("/dashboard"):
            return self._send(200, (Path(__file__).with_name("dashboard.html")).read_bytes(), "text/html")
        if self.path == "/api/track":
            return self._send(200, state["track"])
        if self.path == "/api/events":
            return self._send(200, state["events"])
        if self.path == "/api/latest":
            return self._send(200, state["track"][-1] if state["track"] else {})
        if self.path == "/api/state":
            return self._send(200, state)
        self._send(404, {"error": "not found"})

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    print(f"GpsTracker server on http://0.0.0.0:{PORT}  (token {'set' if TOKEN else 'disabled'})")
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()
