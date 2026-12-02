#!/usr/bin/env python3
"""The media conformance fixtures over loopback HTTP, as the desktop runner's FixtureServer serves
them: byte ranges, /auth/<fixture> only with X-Nucleus-Token: conformance (403 otherwise), 404 for
anything else, and every request answered 503 while offline (GET /__offline/1, back with
/__offline/0: the offline scenarios).

    media-fixture-server.py <port> <fixtures directory>
"""
import os
import re
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.realpath(sys.argv[2])
OFFLINE = False
MIME = {
    "m4a": "audio/mp4", "mp3": "audio/mpeg", "flac": "audio/flac", "wav": "audio/wav",
    "wmv": "video/x-ms-wmv", "m3u8": "application/vnd.apple.mpegurl", "m4s": "video/iso.segment",
    "vtt": "text/vtt", "mpd": "application/dash+xml", "manifest": "application/octet-stream",
}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def empty(self, status):
        self.send_response(status)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def serve(self, body):
        global OFFLINE
        path = self.path.split("?", 1)[0].lstrip("/")
        if path.startswith("__offline/"):
            OFFLINE = path.endswith("1")
            return self.empty(200)
        if OFFLINE:
            return self.empty(503)
        if path.startswith("auth/"):
            if self.headers.get("X-Nucleus-Token") != "conformance":
                return self.empty(403)
            path = path[len("auth/"):]
        name = path
        if path == "manifest":
            name = {"sig=hls%2Ftest": "hls.m3u8", "sig=dash%2Ftest": "dash.mpd"}.get(self.path.partition("?")[2], path)
        file = os.path.realpath(os.path.join(ROOT, name))
        if not path or not file.startswith(ROOT + os.sep) or not os.path.isfile(file):
            return self.empty(404)
        length = os.path.getsize(file)
        start, end = 0, length - 1
        match = re.match(r"bytes=(\d+)-(\d*)", self.headers.get("Range", ""))
        if match:
            start = int(match.group(1))
            end = min(int(match.group(2)) if match.group(2) else length - 1, length - 1)
            self.send_response(206)
            self.send_header("Content-Range", f"bytes {start}-{end}/{length}")
        else:
            self.send_response(200)
        self.send_header("Content-Type", MIME.get(path.rsplit(".", 1)[-1].lower(), "video/mp4"))
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(max(0, end - start + 1)))
        self.end_headers()
        if body:
            with open(file, "rb") as f:
                f.seek(start)
                left = end - start + 1
                while left > 0:
                    chunk = f.read(min(65536, left))
                    if not chunk:
                        break
                    try:
                        self.wfile.write(chunk)
                    except (BrokenPipeError, ConnectionResetError):
                        return
                    left -= len(chunk)

    def do_GET(self):
        self.serve(True)

    def do_HEAD(self):
        self.serve(False)


ThreadingHTTPServer.daemon_threads = True
ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
