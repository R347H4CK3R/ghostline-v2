"""Real APK, emulator-only UI smoke; a fictional local HTTP/SSE worker, no models."""
import http.server
import json
import re
import struct
import subprocess
import threading
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.dell.rsv"
TOKEN = "ghostline-fictional-test-token"
JOB = "a" * 32
VIDEO = "https://youtu.be/abcdefghijk"  # never accessed externally
HOST_PORT = 18765


def adb(*args, timeout=25, binary=False):
    p = subprocess.run(["adb", *args], check=True, capture_output=True, timeout=timeout)
    return p.stdout if binary else p.stdout.decode("utf-8", "replace")


def check(ok, message):
    if not ok:
        raise AssertionError(message)
    print("PASS:", message, flush=True)


def ui():
    adb("shell", "uiautomator", "dump", "/sdcard/ghostline-smoke.xml")
    root = ET.fromstring(adb("shell", "cat", "/sdcard/ghostline-smoke.xml"))
    return root


def labels(root):
    return [(n.get("text", ""), n.get("content-desc", "")) for n in root.iter("node")]


def node_for(root, label):
    for n in root.iter("node"):
        if label in (n.get("text"), n.get("content-desc")):
            return n
    return None


def wait_label(label, seconds=20):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        root = ui()
        n = node_for(root, label)
        if n is not None:
            return root, n
        time.sleep(.3)
    raise AssertionError("Expected UI label not found: " + label)


def tap_node(node):
    a, b, c, d = map(int, re.findall(r"\d+", node.get("bounds", "")))
    adb("shell", "input", "tap", str((a + c) // 2), str((b + d) // 2))


def tap_label(label):
    _, node = wait_label(label)
    tap_node(node)


def start_enabled():
    root, leaf = wait_label("Start voice review")
    parents = {child: parent for parent in root.iter() for child in parent}
    n = leaf
    while n is not None:
        if n.get("clickable") == "true" or n.get("class") == "android.widget.Button":
            return n.get("enabled") == "true"
        n = parents.get(n)
    return leaf.get("enabled") == "true"


def field(index, value, clear=False):
    root = ui()
    fields = [n for n in root.iter("node") if n.get("class") == "android.widget.EditText"]
    if len(fields) != 3:
        raise AssertionError(f"Expected three connection fields, found {len(fields)}")
    tap_node(fields[index])
    if clear:
        adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
        adb("shell", "input", "keyevent", *(["KEYCODE_DEL"] * 64))
    adb("shell", "input", "text", value.replace(" ", "%s"))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(.25)


def check_theme():
    data = adb("exec-out", "screencap", binary=True)
    width, height, fmt = struct.unpack_from("<III", data)
    offset = len(data) - width * height * 4
    if not (fmt in (1, 2) and offset in (12, 16) and width > 100 and height > 100):
        raise AssertionError("Unexpected screenshot format")
    pixels = memoryview(data)[offset:]
    dark = red = count = 0
    for i in range(0, len(pixels), 64):
        r, g, b = pixels[i:i + 3]
        count += 1
        dark += r < 35 and g < 35 and b < 45
        red += r > 180 and g < 100 and b < 135
    check(dark / count > .45 and red > 50, "rendered dark UI has electric-red pixels")


class Fixture(http.server.BaseHTTPRequestHandler):
    preview = threading.Event()
    decision = threading.Event()
    submitted = threading.Event()
    error = None

    def log_message(self, *args):
        pass  # no headers or request content in CI logs

    def authorized(self):
        if self.headers.get("Authorization") != "Bearer " + TOKEN:
            self.send_error(401)
            Fixture.error = "fixture token mismatch"
            return False
        return True

    def reply(self, value, mime="application/json"):
        body = json.dumps(value).encode() if mime == "application/json" else value
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        if not self.authorized():
            return
        size = int(self.headers.get("Content-Length", "0"))
        if not 0 < size < 4096:
            self.send_error(400)
            return
        body = json.loads(self.rfile.read(size))
        if self.path == "/jobs" and body == {"url": VIDEO}:
            Fixture.submitted.set()
            self.reply({"job_id": JOB})
        elif self.path == f"/jobs/{JOB}/voices/voice_1/review" and body.get("verified") is False:
            self.reply({"status": "ok"})
            Fixture.decision.set()
        else:
            Fixture.error = "unexpected fixture POST"
            self.send_error(400)

    def do_GET(self):
        if not self.authorized():
            return
        if self.path == f"/jobs/{JOB}/voices/voice_1/preview":
            Fixture.preview.set()
            self.reply(b"\0" * 240000, "application/octet-stream")  # 5 sec silent PCM16
            return
        if self.path != f"/jobs/{JOB}/events":
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()

        def event(number, kind, value):
            value["timestamp"] = "2027-01-01T00:00:00Z"
            self.wfile.write(f"id: {number}\nevent: {kind}\ndata: {json.dumps(value)}\n\n".encode())
            self.wfile.flush()

        try:
            event(1, "progress", {"stage": "Synthetic review preparation", "percent": 40})
            event(2, "review", {"speakers": ["voice_1"]})
            deadline = time.monotonic() + 85
            while not Fixture.decision.wait(3):
                if time.monotonic() >= deadline:
                    Fixture.error = "fixture review timed out"
                    return
                self.wfile.write(b": keepalive\n\n")
                self.wfile.flush()
            event(3, "reviewed", {"speaker": "voice_1", "verified": False, "name": "Voice 1"})
            event(4, "done", {"status": "completed", "packages": []})
        except (BrokenPipeError, ConnectionResetError):
            pass


def main():
    server = http.server.ThreadingHTTPServer(("127.0.0.1", HOST_PORT), Fixture)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        adb("reverse", "tcp:8000", f"tcp:{HOST_PORT}")
        adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.MainActivity")
        wait_label("Set up a voice training job")
        wait_label("Ghostline")
        check(PACKAGE in adb("shell", "dumpsys", "activity", "activities"), "installed Ghostline launches")
        check_theme()
        check(not start_enabled(), "Start disabled with empty connection")
        field(0, "http://example.invalid:8000")
        field(1, TOKEN)
        field(2, VIDEO)
        check(not start_enabled(), "public worker address rejected")
        field(0, "http://127.0.0.1:8000", clear=True)
        field(1, "bad token", clear=True)
        check(not start_enabled(), "malformed bearer token rejected")
        field(1, TOKEN, clear=True)
        check(start_enabled(), "valid loopback connection and video enable Start")
        tap_label("Start voice review")
        check(Fixture.submitted.wait(15), "real app POST reached loopback fixture")
        wait_label("Review voices")
        wait_label("Speaker 1")
        wait_label("Verify for training")
        check(True, "speaker review controls visible")
        tap_label("Play sample")
        check(Fixture.preview.wait(10), "real app requests fictional PCM preview")
        # Do not claim audible quality; the emulator deliberately has no host sound.
        wait_label("Play sample", seconds=18)
        tap_label("Skip this voice")
        check(Fixture.decision.wait(15), "real app submits skip review to the loopback worker")
        wait_label("Completed")
        wait_label("Back to setup")
        check(Fixture.error is None, "SSE job completes without fixture protocol error")
        tap_label("Back to setup")
        wait_label("Set up a voice training job")
        check(True, "main setup reopens after synthetic job completion")
    finally:
        adb("reverse", "--remove", "tcp:8000")
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
