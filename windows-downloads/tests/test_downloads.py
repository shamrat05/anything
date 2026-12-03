"""Exercise the Windows client against a small, controlled local HTTP server."""

import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import threading
import time
from urllib.parse import urlsplit


PAYLOAD = bytes(range(256)) * (6 * 1024 * 1024 // 256)
HASH = hashlib.sha256(PAYLOAD).hexdigest()
RANGES = []
TEST_SCRIPT = Path(__file__).with_name("Test-Queue.ps1")


class Fixture(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format_string, *args):
        pass

    def do_HEAD(self):
        self.serve_file(False)

    def do_GET(self):
        self.serve_file(True)

    def serve_file(self, send_body):
        path = urlsplit(self.path).path
        if path not in {"/slow.bin", "/quick.bin"}:
            self.send_error(404)
            return
        start, end = 0, len(PAYLOAD) - 1
        requested = self.headers.get("Range")
        if requested:
            match = re.fullmatch(r"bytes=(\d+)-(\d*)", requested)
            if not match:
                self.send_error(416)
                return
            start = int(match[1])
            if match[2]:
                end = min(int(match[2]), end)
            if end < start:
                self.send_error(416)
                return
        if send_body:
            RANGES.append((self.path, start))
        self.send_response(206 if requested else 200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Connection", "close")
        self.send_header("ETag", '"anything-windows-test-v1"')
        self.send_header("Last-Modified", "Sun, 01 Jan 2023 00:00:00 GMT")
        if requested:
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(PAYLOAD)}")
        self.end_headers()
        self.close_connection = True
        if send_body:
            try:
                for offset in range(start, end + 1, 32 * 1024):
                    chunk = PAYLOAD[offset : min(offset + 32 * 1024, end + 1)]
                    self.wfile.write(chunk)
                    if path == "/slow.bin":
                        time.sleep(0.05)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass


def run_windows_tests(test_gui):
    powershell = shutil.which("powershell.exe")
    if powershell is None:
        raise SystemExit("Windows PowerShell is required to run these tests.")
    with tempfile.TemporaryDirectory(prefix="anything-downloads-test-") as test_dir:
        with ThreadingHTTPServer(("127.0.0.1", 0), Fixture) as server:
            thread = threading.Thread(target=server.serve_forever)
            thread.start()

            def run_phase(phase):
                subprocess.run(
                    [
                        powershell, "-NoProfile", "-STA", "-File", str(TEST_SCRIPT),
                        "-Phase", phase, "-TestRoot", test_dir,
                        "-BaseUrl", f"http://127.0.0.1:{server.server_port}",
                        "-ExpectedHash", HASH,
                    ],
                    check=True,
                    timeout=90,
                )

            try:
                phases = ["Start", "Resume"]
                if test_gui:
                    phases.append("Gui")
                for phase in phases:
                    run_phase(phase)
                assert any(
                    path == "/slow.bin?verify=literal" and start > 0
                    for path, start in RANGES
                ), f"Expected a resumed byte-range request with the exact query, got {RANGES}"
                print("PASS the server received the original query and a nonzero resumed byte range")
            finally:
                try:
                    run_phase("Cleanup")
                finally:
                    server.shutdown()
                    thread.join()


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gui", action="store_true", help="Also test the window from the active Windows desktop.")
    run_windows_tests(parser.parse_args().gui)
