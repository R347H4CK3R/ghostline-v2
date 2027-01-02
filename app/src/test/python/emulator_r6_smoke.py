"""Exact public R6 APK, disposable official emulator, fictional loopback jobs only.

No real videos, voices, models, user data, owner credentials or APK artifacts.
The production reviewed-wire hard gate remains false. This is legacy UI/transport
and fail-closed behavior, not native worker or acoustic quality qualification.
"""
import datetime as dt
import http.server
import json
import re
import subprocess
import threading
import time
import xml.etree.ElementTree as ET

PACKAGE = "dev.dell.rsv"
SERIAL = "emulator-5554"
TOKEN = "ghostline-fictional-r6-test-token"
VIDEO_A = "abcdefghijk"
VIDEO_B = "ZYXWVUTSRQP"
JOB_A = "a" * 32
JOB_B = "b" * 32
MODEL_A = "1" * 32
HASH_A = "2" * 64
FAKE_LABEL = "Voice 1"
DUMP = "/sdcard/ghostline-r6-smoke.xml"
STAMP = dt.datetime(2027, 1, 1, tzinfo=dt.timezone.utc)


def check(ok, message):
    if not ok:
        raise AssertionError(message)
    print("PASS:", message, flush=True)


def adb(*args, timeout=25):
    proc = subprocess.run(
        ["adb", "-s", SERIAL, *args],
        check=False, capture_output=True, timeout=timeout
    )
    if proc.returncode:
        raise AssertionError("ADB fixture operation failed: " + args[0])
    return proc.stdout.decode("utf-8", "replace")


def wait_for(predicate, message, seconds=20):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        result = predicate()
        if result:
            return result
        time.sleep(.3)
    raise AssertionError(message)


def ui():
    adb("shell", "uiautomator", "dump", DUMP)
    return ET.fromstring(adb("shell", "cat", DUMP))


def strings(root):
    return [str(n.get(k, "")) for n in root.iter("node") for k in ("text", "content-desc")]


def find(root, label, exact=True):
    for n in root.iter("node"):
        values = (n.get("text", ""), n.get("content-desc", ""))
        if any(label == x if exact else label in x for x in values):
            return n
    return None


def wait_label(label, seconds=20, exact=True):
    def locate():
        root = ui()
        node = find(root, label, exact)
        return (root, node) if node is not None else None
    return wait_for(locate, "Expected fixture UI label not found: " + label, seconds)


def tap_node(node):
    bounds = list(map(int, re.findall(r"\d+", node.get("bounds", ""))))
    if len(bounds) != 4:
        raise AssertionError("Fixture control bounds unavailable")
    a, b, c, d = bounds
    adb("shell", "input", "tap", str((a + c) // 2), str((b + d) // 2))


def tap_label(label, seconds=20):
    _, node = wait_label(label, seconds)
    tap_node(node)


def enabled(label):
    root, leaf = wait_label(label)
    parents = {child: parent for parent in root.iter() for child in parent}
    n = leaf
    while n is not None:
        if n.get("clickable") == "true" or n.get("class") == "android.widget.Button":
            return n.get("enabled") == "true"
        n = parents.get(n)
    return leaf.get("enabled") == "true"


def edit_nodes(root):
    return [n for n in root.iter("node") if n.get("class") == "android.widget.EditText"]


def erase():
    adb("shell", "input", "keyevent", "KEYCODE_MOVE_END")
    adb("shell", "input", "keyevent", *(["KEYCODE_DEL"] * 96))


def input_text(value):
    adb("shell", "input", "text", value.replace(" ", "%s"))


def setup_field(index, value, clear=False, second_line=None):
    fields = edit_nodes(ui())
    if len(fields) != 3:
        raise AssertionError("Expected three setup fields")
    tap_node(fields[index])
    if clear:
        erase()
    input_text(value)
    if second_line is not None:
        adb("shell", "input", "keyevent", "KEYCODE_ENTER")
        input_text(second_line)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(.3)


def set_review_label(expected_default):
    root = ui()
    fields = edit_nodes(root)
    if len(fields) != 1:
        raise AssertionError("Expected one current review label field")
    check(any(expected_default in x for x in (fields[0].get("text", ""), fields[0].get("content-desc", ""))),
          "current video retains its own default anonymous voice")
    tap_node(fields[0])
    erase()
    input_text(FAKE_LABEL)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    wait_label(FAKE_LABEL)


def launch():
    adb("shell", "am", "start", "-W", "-n", PACKAGE + "/.MainActivity")


def fresh_setup(two=True, validate=False):
    check(adb("shell", "pm", "clear", PACKAGE).strip() == "Success",
          "disposable emulator fixture data reset only")
    launch()
    wait_label("Set up a voice training job")
    if validate:
        check(not enabled("Start video queue"), "empty connection rejected")
        setup_field(0, "http://example.invalid:8000")
        setup_field(1, TOKEN)
        setup_field(2, "https://youtu.be/" + VIDEO_A)
        check(not enabled("Start video queue"), "public worker address rejected")
        setup_field(0, "http://127.0.0.1:8000", clear=True)
        setup_field(1, "bad token", clear=True)
        check(not enabled("Start video queue"), "whitespace bearer token rejected")
        setup_field(1, TOKEN, clear=True)
        if two:
            setup_field(2, "https://youtu.be/" + VIDEO_A, clear=True,
                        second_line="https://youtu.be/" + VIDEO_A)
            check(not enabled("Start video queue"), "duplicate video IDs rejected")
            setup_field(2, "https://youtu.be/" + VIDEO_A, clear=True,
                        second_line="https://youtu.be/" + VIDEO_B)
    else:
        setup_field(0, "http://127.0.0.1:8000")
        setup_field(1, TOKEN)
        setup_field(2, "https://youtu.be/" + VIDEO_A,
                    second_line="https://youtu.be/" + VIDEO_B if two else None)
    if two:
        wait_label("2 video(s)", exact=False)
    check(enabled("Start video queue"), "distinct fictional local-fixture video queue enabled")
    tap_label("Start video queue")


class State:
    """No network destination except the loopback fixture; no actual trainer."""
    def __init__(self):
        self.cv = threading.Condition()
        self.events = {JOB_A: [], JOB_B: []}
        self.submitted = []
        self.previews = []
        self.decisions = []
        self.deletes = []
        self.allow_b = False
        self.closed = False
        self.error = None

    def fail(self, code):
        with self.cv:
            if self.error is None:
                self.error = code
            self.cv.notify_all()

    def emit(self, job, kind, data, stamp=None):
        with self.cv:
            value = dict(data)
            value["timestamp"] = (stamp or STAMP).isoformat().replace("+00:00", "Z")
            if kind == "done" and job == JOB_A:
                self.allow_b = True
            self.events[job].append((kind, value))
            self.cv.notify_all()

    def stop(self):
        with self.cv:
            self.closed = True
            self.cv.notify_all()

    def exact_list(self, name):
        with self.cv:
            return list(getattr(self, name))


def canonical(video):
    return "https://www.youtube.com/watch?v=" + video


class Fixture(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    @property
    def state(self):
        return self.server.state

    def log_message(self, *args):
        pass  # never print request headers/paths/body

    def reply(self, value, mime="application/json", code=200):
        body = json.dumps(value, separators=(",", ":")).encode() if mime == "application/json" else value
        self.send_response(code)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)
        self.close_connection = True

    def reject(self, reason, code=400):
        self.state.fail(reason)
        self.reply({"error": "fictional fixture mismatch"}, code=code)

    def authorized(self):
        if self.headers.get("Authorization") != "Bearer " + TOKEN:
            self.reject("fixture bearer mismatch", 401)
            return False
        return True

    def do_POST(self):
        if not self.authorized():
            return
        try:
            size = int(self.headers.get("Content-Length", "0"))
            if not 0 < size <= 4096:
                raise ValueError("size")
            body = json.loads(self.rfile.read(size))
        except (ValueError, UnicodeError):
            self.reject("invalid fictional POST envelope")
            return
        st = self.state
        if self.path == "/jobs":
            with st.cv:
                order = len(st.submitted)
                if order == 0 and body == {"url": canonical(VIDEO_A)}:
                    job = JOB_A
                elif order == 1 and st.allow_b and body == {"url": canonical(VIDEO_B)}:
                    job = JOB_B
                else:
                    self.reject("duplicate, unordered or unexpected fictional submission")
                    return
                st.submitted.append(job)
                st.cv.notify_all()
            self.reply({"job_id": job})
            return
        for job in (JOB_A, JOB_B):
            if self.path == f"/jobs/{job}/voices/voice_1/review":
                # Exact legacy request. Typed route is deliberately held in this APK.
                expected = {"name": FAKE_LABEL, "verified": job == JOB_A}
                with st.cv:
                    if body != expected or job not in st.submitted or job in st.decisions:
                        self.reject("wrong job/label/decision or duplicate fictional review")
                        return
                    st.decisions.append(job)
                    st.cv.notify_all()
                self.reply({"status": "ok"})
                return
        self.reject("unexpected fictional POST")

    def do_DELETE(self):
        if not self.authorized():
            return
        st = self.state
        with st.cv:
            if self.path != f"/jobs/{JOB_A}" or JOB_A not in st.submitted or st.deletes:
                self.reject("wrong or duplicate fictional cancellation")
                return
            st.deletes.append(JOB_A)
            st.cv.notify_all()
        # Transport ACK only: do not fabricate protected final termination/custody.
        self.reply({"status": "deleted"})

    def do_GET(self):
        if not self.authorized():
            return
        st = self.state
        for job in (JOB_A, JOB_B):
            if self.path == f"/jobs/{job}/voices/voice_1/preview":
                with st.cv:
                    if job not in st.submitted:
                        self.reject("preview received before corresponding submission")
                        return
                    st.previews.append(job)
                    st.cv.notify_all()
                self.reply(bytes(480000), "application/octet-stream")  # ten seconds silent PCM16
                return
            if self.path == f"/jobs/{job}/events":
                self.sse(job)
                return
        # If hard-false reviewed protocol made any request, that is a failure.
        self.reject("unexpected fictional GET; no capabilities or download/model route")

    def sse(self, job):
        st = self.state
        try:
            start = int(self.headers.get("Last-Event-ID", "0"))
        except ValueError:
            self.reject("invalid event replay cursor")
            return
        with st.cv:
            if job not in st.submitted or not 0 <= start <= len(st.events[job]):
                self.reject("wrong event job or cursor")
                return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        self.close_connection = True
        index = start
        deadline = time.monotonic() + 150
        try:
            while time.monotonic() < deadline:
                with st.cv:
                    if index >= len(st.events[job]) and not st.closed:
                        st.cv.wait(2)
                    if st.closed:
                        return
                    row = st.events[job][index] if index < len(st.events[job]) else None
                if row is None:
                    self.wfile.write(b": keepalive\n\n")
                    self.wfile.flush()
                    continue
                kind, value = row
                index += 1
                self.wfile.write(
                    f"id: {index}\nevent: {kind}\ndata: {json.dumps(value, ensure_ascii=False)}\n\n".encode("utf-8")
                )
                self.wfile.flush()
                if kind in ("done", "error"):
                    return
            st.fail("fictional SSE timed out")
        except (BrokenPipeError, ConnectionResetError):
            return  # expected when visibility/cancel retires the stream


class Server(http.server.ThreadingHTTPServer):
    daemon_threads = True


def run_case(case):
    state = State()
    server = Server(("127.0.0.1", 0), Fixture)
    server.state = state
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        adb("reverse", "tcp:8000", f"tcp:{server.server_port}")
        case(state)
        check(state.error is None, "fictional loopback protocol has no unexpected requests")
    finally:
        state.stop()
        try:
            adb("shell", "am", "force-stop", PACKAGE)
        finally:
            try:
                adb("reverse", "--remove", "tcp:8000")
            finally:
                server.shutdown()
                server.server_close()
                thread.join(3)


def wait_list(state, key, exact, label):
    wait_for(lambda: state.exact_list(key) == exact, label, 20)
    check(state.exact_list(key) == exact, label)


def reveal_b_review(label, expected_default=None, toward_top=True):
    """Bounded navigation of only fictional B's review pane; never dump raw UI."""
    wait_label("VIDEO 2/2 STATUS")
    wait_label("Review voices")
    # The queue and review share a LazyListState; queue item anchoring can
    # leave newly inserted review rows above the viewport.
    observed = {"heading": False, "voice": False, "default": False, "target": False}
    steps = 0
    for attempt in range(7):
        root = ui()
        check_context = (find(root, "VIDEO 2/2 STATUS") is not None
                         and find(root, "Review voices") is not None)
        if not check_context:
            raise AssertionError("Fictional B review context changed during navigation")
        heading = find(root, "Review speakers") is not None
        voice = find(root, "Detected voice 1") is not None
        fields = edit_nodes(root)
        default = (len(fields) == 1 and expected_default is not None
                   and any(expected_default in x for x in
                           (fields[0].get("text", ""), fields[0].get("content-desc", ""))))
        target = find(root, label) is not None
        for key, value in (("heading", heading), ("voice", voice),
                           ("default", default), ("target", target)):
            observed[key] = observed[key] or value
        if target and (expected_default is None or (voice and default)):
            print("B review navigation:"
                  f" steps={steps} heading={observed['heading']}"
                  f" voice={observed['voice']} default={observed['default']}"
                  f" target={observed['target']}", flush=True)
            return
        if attempt == 6:
            break
        # First 3 drags toward the likely direction, then up to 3 opposite.
        earlier = toward_top if attempt < 3 else not toward_top
        y1, y2 = (1200, 1900) if earlier else (1900, 1200)
        adb("shell", "input", "swipe", "500", str(y1), "500", str(y2), "450")
        steps += 1
    print("B review navigation exhausted:"
          f" steps={steps} heading={observed['heading']}"
          f" voice={observed['voice']} default={observed['default']}"
          f" target={observed['target']}", flush=True)
    raise AssertionError("Fictional B exact review control not found after bounded navigation")


def review(state, job, expected_default, approve):
    state.emit(job, "review", {"speakers": ["voice_1"]})
    wait_label("Review voices")
    if job == JOB_B:
        reveal_b_review("Detected voice 1", expected_default=expected_default)
    else:
        wait_label("Detected voice 1")
    set_review_label(expected_default)
    if job == JOB_B:
        reveal_b_review("Play sample", toward_top=False)
    tap_label("Play sample")
    wanted = [JOB_A] if job == JOB_A else [JOB_A, JOB_B]
    wait_list(state, "previews", wanted, "preview request bound to exact current fictional job")
    wait_label("Stop sample", seconds=10)
    wait_label("Play sample", seconds=18)
    if job == JOB_B:
        reveal_b_review("Skip this voice", toward_top=False)
    tap_label("Use this local voice" if approve else "Skip this voice")
    wait_list(state, "decisions", wanted, "explicit review request bound to exact current fictional job")
    state.emit(job, "reviewed", {"speaker": "voice_1", "verified": approve, "name": FAKE_LABEL if approve else ""})
    if job == JOB_B:
        reveal_b_review("Skipped")
    wait_label("Verified" if approve else "Skipped")


def fake_export(state):
    # Metadata only. No package body, model bytes, index or download.
    state.emit(JOB_A, "trained", {"speaker": "voice_1", "name": FAKE_LABEL,
                                "voice_id": MODEL_A, "sha256": HASH_A, "size_bytes": 12345})


def paced_eta(state):
    for n in range(1, 4):
        state.emit(JOB_A, "progress", {"stage": f"Training Voice 1 (1/2) · epoch {n}/20", "percent": 40+n},
                   STAMP + dt.timedelta(milliseconds=3000*n))
        if n < 3:
            time.sleep(3.2)
    wait_label("Current voice ETA: About 1 min left")
    check(True, "paced real SSE epochs produce conservative current-voice ETA")


def log_tail(state):
    tap_label("Full log")
    for n in range(1, 25):
        state.emit(JOB_A, "log", {"level": "info", "message": f"Synthetic log row {n:02}"})
    wait_label("Synthetic log row 24", exact=False)
    wait_label("Following live")
    # Reverse-layout tail: drag toward older rows. Require actual paused-follow UI.
    for _ in range(3):
        adb("shell", "input", "swipe", "500", "1050", "500", "1650", "500")
        time.sleep(.25)
        if find(ui(), "Reading earlier logs") is not None:
            break
    wait_label("Reading earlier logs")
    before = {x for x in strings(ui()) if "Synthetic log row" in x}
    check(bool(before), "manual earlier-log view retains visible synthetic rows")
    for n in range(25, 29):
        state.emit(JOB_A, "log", {"level": "info", "message": f"Synthetic log row {n:02}"})
    time.sleep(1)
    wait_label("Reading earlier logs")
    after = {x for x in strings(ui()) if "Synthetic log row" in x}
    check(bool(before & after), "new logs do not yank manually reading user to tail")
    tap_label("Summary")
    wait_label("Reading earlier logs")
    tap_label("Full log")
    wait_label("Reading earlier logs")
    check(True, "summary/full log switches preserve paused follow")
    tap_label("Queue & exports")
    tap_label("Return to live log")
    wait_label("Reading earlier logs")
    check(True, "queue pane switch preserves paused follow")
    tap_label("Jump to live")
    wait_label("Following live")
    wait_label("Synthetic log row 28", exact=False)
    check(True, "Jump to live explicitly resumes newest log")


def background_notification():
    tap_label("Run in background")
    # User-facing permission dialog in this disposable emulator; no shell permission grant.
    end = time.monotonic() + 8
    while time.monotonic() < end:
        node = find(ui(), "Allow")
        if node is not None:
            tap_node(node)
            break
        time.sleep(.25)
    time.sleep(1)
    # Permission may already be granted or supported via normal UI. No adb pm grant.
    status = adb("shell", "dumpsys", "package", PACKAGE)
    granted = bool(re.search(r"android\.permission\.POST_NOTIFICATIONS:\s+granted=true", status))
    check(granted, "API35 notification permission granted through normal emulator UI")
    adb("shell", "cmd", "statusbar", "expand-notifications")
    root, _ = wait_label("Ghostline · Video 1/2 · Training current voice", seconds=15)
    visible = " ".join(strings(root))
    check("Current voice ETA:" in visible or "About 1 min left" in visible,
          "ongoing notification contains sanitized current voice ETA")
    check(all(x not in visible for x in (TOKEN, JOB_A, JOB_B, VIDEO_A, VIDEO_B, FAKE_LABEL)),
          "notification omits fictional token/job/source/raw label")
    adb("shell", "cmd", "statusbar", "collapse")
    launch()
    wait_label("VIDEO 1/2 STATUS")
    check(True, "same exact active video resumes from background")


def normal_queue(state):
    fresh_setup(validate=True)
    wait_list(state, "submitted", [JOB_A], "only video A submitted initially")
    review(state, JOB_A, "Video 1 · Unknown voice 1", True)
    paced_eta(state)
    background_notification()
    log_tail(state)
    state.emit(JOB_A, "progress", {"stage": "Synthetic verification stage", "percent": 75})
    wait_label("Current voice ETA: Estimating…")
    check(True, "stage change clears stale ETA")
    fake_export(state)
    tap_label("Queue & exports")
    wait_label("1 exported package(s) from this source")
    check(state.exact_list("submitted") == [JOB_A], "B is not submitted merely because A exported")
    tap_label("Return to live log")
    state.emit(JOB_A, "done", {"status": "completed", "packages": [{"voice_id": MODEL_A}]})
    wait_list(state, "submitted", [JOB_A, JOB_B], "video B admitted only after A completes")
    wait_label("VIDEO 2/2 STATUS")
    review(state, JOB_B, "Video 2 · Unknown voice 1", False)
    state.emit(JOB_B, "error", {"message": "Synthetic skip; no model selected"})
    wait_label("Batch finished")
    wait_label("Queue: 1 complete · 0 partial · 1 failed · 0 cancelled · 2 total")
    check(state.exact_list("previews") == [JOB_A, JOB_B] and state.exact_list("decisions") == [JOB_A, JOB_B],
          "same visible slot/label across jobs never shares preview or review request")
    check(state.exact_list("submitted") == [JOB_A, JOB_B] and not state.exact_list("deletes"),
          "normal queue has no duplicate submission or cancellation")
    # Export metadata card remains visible somewhere in the retained terminal queue.
    for _ in range(5):
        if find(ui(), "Download RVC ZIP") is not None:
            break
        adb("shell", "input", "swipe", "500", "1650", "500", "1000", "450")
    wait_label("Download RVC ZIP")
    check(True, "A export metadata retained despite failed B; archive not downloaded")
    time.sleep(2)
    adb("shell", "cmd", "statusbar", "expand-notifications")
    shade = ui()
    check(not any(x.startswith("Ghostline ·") or x == "Background job status" for x in strings(shade)),
          "terminal batch removes ongoing progress notification")
    adb("shell", "cmd", "statusbar", "collapse")


def cancel_queue(state):
    fresh_setup()
    wait_list(state, "submitted", [JOB_A], "cancel scenario submits A only")
    review(state, JOB_A, "Video 1 · Unknown voice 1", True)
    state.emit(JOB_A, "progress", {"stage": "Synthetic verification stage", "percent": 90})
    fake_export(state)
    tap_label("Queue & exports")
    wait_label("1 exported package(s) from this source")
    tap_label("Cancel video")
    wait_label("Cancel this video?")
    tap_label("Confirm cancel")
    wait_list(state, "deletes", [JOB_A], "exact A cancellation transport acknowledged")
    wait_label("Batch paused")
    check(state.exact_list("submitted") == [JOB_A], "ACK alone does not admit B")
    wait_label("Video 1 · Active")
    wait_label("1 exported package(s) from this source")
    # Termination is unconfirmed; original job remains active/paused and export metadata intact.
    adb("shell", "am", "force-stop", PACKAGE)
    launch()
    wait_label("Batch paused")
    wait_label("1 exported package(s) from this source")
    time.sleep(2)
    check(state.exact_list("submitted") == [JOB_A] and state.exact_list("deletes") == [JOB_A],
          "stored pause survives restart; no repeat submit or cancel, A export stays")
    for _ in range(5):
        if find(ui(), "Video 2 · Queued") is not None:
            break
        adb("shell", "input", "swipe", "500", "1650", "500", "1000", "450")
    wait_label("Video 2 · Queued")
    check(True, "B remains separately queued without protected termination receipt")


def typed_held(state):
    fresh_setup()
    wait_list(state, "submitted", [JOB_A], "typed-gate scenario submits A only")
    # Safe fabricated typed hint; production R6 gate is false, no typed fallback.
    state.emit(JOB_A, "review", {
        "protocol": "ghostline-reviewed-voice-v1", "job_id": JOB_A,
        "manifest_sha": "3" * 64, "candidates": [{
            "slot": "voice_1", "rank": 1, "suggestion": "review_candidate",
            "clean": True, "nonoverlap": True, "training_eligible": True,
            "sample_sha": "4" * 64, "sample_frames": 40000, "sample_rate": 40000,
            "preview_sha": "5" * 64, "preview_frames": 24000, "preview_rate": 24000,
            "preview_bytes": 48000, "preview_derivation": "ffmpeg-first-10s-stem-s16le-mono-v1"
        }]
    })
    wait_label("Batch paused")
    check(find(ui(), "Use this local voice") is None, "unsupported typed projection not interpreted as legacy review")
    time.sleep(1)
    check(state.exact_list("submitted") == [JOB_A] and not state.exact_list("decisions")
          and not state.exact_list("previews"), "hard-held typed gate sends no review/preview or next submission")


def main():
    # Guard all operations to the exact disposable runner emulator.
    proc = subprocess.run(["adb", "devices"], check=True, capture_output=True, text=True, timeout=10)
    devices = [line.split() for line in proc.stdout.splitlines()[1:] if line.strip()]
    check(devices == [[SERIAL, "device"]], "only exact isolated emulator attached")
    check(adb("shell", "getprop", "ro.kernel.qemu").strip() == "1", "emulator hardware verified")
    check(adb("shell", "getprop", "ro.build.version.sdk").strip() == "35", "API35 verified")
    check(adb("shell", "getprop", "ro.product.cpu.abi").strip() == "x86_64", "x86_64 verified")
    run_case(normal_queue)
    run_case(cancel_queue)
    run_case(typed_held)
    print("PASS: exact production-gated R6 fictional loopback runtime smoke", flush=True)


if __name__ == "__main__":
    main()
