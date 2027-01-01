import asyncio
import codecs
import hashlib
import hmac
import json
import os
import re
import shutil
import signal
import sys
import time
import uuid
import zipfile
from contextlib import asynccontextmanager, suppress
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from dotenv import load_dotenv
from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import FileResponse, StreamingResponse
from pydantic import BaseModel, Field
from fastapi.responses import Response



BASE = Path(__file__).resolve().parent
load_dotenv(BASE / ".env")
ROOT = BASE / "jobs"
LIBRARY = BASE / "voices"
TTL = max(1, int(os.getenv("JOB_TTL_SECONDS", "86400")))
TOKEN = os.getenv("API_TOKEN", "").strip()
MAX_ACTIVE_JOBS = max(1, int(os.getenv("MAX_ACTIVE_JOBS", "4")))
MAX_TRACKS = max(1, int(os.getenv("MAX_TRACKS", "24")))
MAX_LOG_EVENTS = 5000
MAX_LOG_LINE = 4096
MAX_RETAINED_JOBS = 32
MAX_PREVIEW_BYTES = 480000
MAX_PACKAGE_BYTES = 1024 * 1024 * 1024


def validate(url):
    try:
        parts = urlsplit(url.strip())
        host = parts.netloc.lower()
        video = None
        if host == "youtu.be":
            video = parts.path[1:]
        elif host in {"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com"}:
            if parts.path == "/watch":
                video = parse_qs(parts.query).get("v", [""])[0]
            elif parts.path.startswith(("/shorts/", "/live/", "/embed/")):
                video = parts.path.split("/", 2)[2]
        if parts.scheme in ("http", "https") and re.fullmatch(r"[\w-]{11}", video or "", re.ASCII):
            return "https://www.youtube.com/watch?v=" + video
    except ValueError:
        pass
    raise HTTPException(422, "Expected a YouTube video URL")


class Job:
    def __init__(self):
        self.id = uuid.uuid4().hex
        self.folder = ROOT / self.id
        self.folder.mkdir(parents=True)
        self.packages = []
        self.decisions = {}
        self.review_lock = asyncio.Lock()
        self.review_done = asyncio.Event()
        self.events = []
        self.changed = asyncio.Event()
        self.status = "running"
        self.progress = 0
        self.speakers = []
        self.error = self.finished = None
        self.task = None
        self.training_stage = None
        self.epochs = 0
        self.log_count = 0
        self.log_truncated = False

    def emit(self, kind, **data):
        if kind == "log":
            if self.log_count >= MAX_LOG_EVENTS:
                if self.log_truncated:
                    return
                self.log_truncated = True
                data = {"level": "warning", "message": "Worker log truncated; progress and review events remain available."}
            else:
                self.log_count += 1
                message = str(data.get("message", ""))
                data["message"] = (message[:MAX_LOG_LINE - 1] + "…" if len(message) > MAX_LOG_LINE else message)
        data["timestamp"] = datetime.now(timezone.utc).isoformat(timespec="seconds")
        self.events.append(f"id: {len(self.events)+1}\nevent: {kind}\ndata: {json.dumps(data)}\n\n")
        self.changed.set()

    def fail(self, message):
        self.status = "failed"
        self.error = message
        self.emit("error", status=self.status, message=message)

    async def stream(self, offset):
        while True:
            while offset < len(self.events):
                yield self.events[offset]
                offset += 1
            if self.status not in {"running", "review"}:
                break
            self.changed.clear()
            try:
                await asyncio.wait_for(self.changed.wait(), 12)
            except TimeoutError:
                yield ": keepalive\n\n"

    def training_progress(self, line):
        plan = re.fullmatch(r"Training RVC v2 for (\d+) epochs", line)
        if plan:
            self.epochs = int(plan[1])
        completed = re.match(r"voice_\w+ \| epoch=(\d+) \| step=\d+ \| time=", line)
        if completed and self.epochs:
            epoch = min(int(completed[1]), self.epochs)
            start, end, label = self.training_stage
            percent = start + (end - start) * epoch // self.epochs
            if percent > self.progress or epoch in (1, self.epochs):
                self.progress = max(self.progress, percent)
                self.emit("progress", stage=f"{label} · epoch {epoch}/{self.epochs}", percent=self.progress)

    async def read(self, pipe, level):
        decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
        pending = ""
        clipped = False

        def flush():
            nonlocal pending, clipped
            line = pending + ("…" if clipped else "")
            was_clipped = clipped
            pending, clipped = "", False
            match = re.fullmatch(r"@progress (\d{1,2}) (.+)", line)
            if level == "stdout" and not was_clipped and match:
                self.progress = max(self.progress, int(match[1]))
                self.emit("progress", stage=match[2], percent=self.progress)
            elif line.strip():
                if level == "stdout" and self.training_stage:
                    self.training_progress(line)
                self.emit("log", level=level, message=line)

        def consume(text):
            nonlocal pending, clipped
            pieces = re.split(r"[\r\n]", text)
            for i, piece in enumerate(pieces):
                available = MAX_LOG_LINE - 1 - len(pending)
                if available < len(piece):
                    clipped = True
                pending += piece[:max(0, available)]
                if i < len(pieces) - 1:
                    flush()

        while block := await pipe.read(8192):
            consume(decoder.decode(block))
        consume(decoder.decode(b"", final=True))
        if pending:
            flush()

    async def execute(self, *command, training=False):
        env = dict(os.environ, PYTHONIOENCODING="utf-8")
        env.pop("API_TOKEN", None)
        if training:
            env.pop("HF_TOKEN", None)
            env.pop("PYTHONPATH", None)
        else:
            env["PYTHONPATH"] = str(BASE)
        launch = asyncio.create_task(asyncio.create_subprocess_exec(
            *command, cwd=self.folder,
            env=env, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
            start_new_session=os.name != "nt"))
        try:
            proc = await asyncio.shield(launch)
            await asyncio.gather(self.read(proc.stdout, "stdout"),
                                 self.read(proc.stderr, "stderr"))
            if await proc.wait():
                raise RuntimeError("Pipeline failed. See worker logs above.")
        finally:
            proc = await launch
            if proc.returncode is None:
                if os.name == "nt":
                    killer = await asyncio.create_subprocess_exec(
                        "taskkill", "/PID", str(proc.pid), "/T", "/F")
                    await killer.wait()
                else:
                    with suppress(ProcessLookupError):
                        os.killpg(proc.pid, signal.SIGKILL)
                await proc.communicate()

    async def train_voice(self, speaker, decision):
        trainer = BASE / ".trainer" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
        program = os.getenv("RVC_PYTHON") or str(trainer)
        archive = self.folder / "result.zip"
        await self.execute(program, "-u", str(BASE / "pipeline/train_rvc.py"), speaker,
                           str(archive), decision["name"], training=True)
        # An incomplete or malformed result must never be published.
        await asyncio.to_thread(package_info, archive)
        digest = await asyncio.to_thread(checksum, archive)
        LIBRARY.mkdir(parents=True, exist_ok=True)
        voice_id = uuid.uuid4().hex
        destination = LIBRARY / (voice_id + ".zip")
        archive.replace(destination)
        result = dict(speaker=speaker, name=decision["name"], voice_id=voice_id,
                      sha256=digest, size_bytes=destination.stat().st_size)
        self.packages.append(result)
        self.emit("trained", **result)

    async def run(self, url):
        try:
            async with slot:
                await self.execute(sys.executable, "-u", "-m", "pipeline", url)
                await asyncio.to_thread(self.clean, {"stems", "previews"})
            self.speakers = sorted(p.stem for p in (self.folder / "previews").glob("*.pcm"))
            if not self.speakers:
                raise ValueError("No usable voice samples")
            if len(self.speakers) > MAX_TRACKS:
                raise ValueError(f"Too many speaker tracks (limit {MAX_TRACKS}); use a shorter recording.")
            self.status = "review"
            self.finished = time.time()
            self.emit("review", speakers=self.speakers)
            await self.review_done.wait()
            self.finished = None
            self.status = "running"
            selected = [(k, v) for k, v in self.decisions.items() if v["verified"]]
            if not selected:
                raise ValueError("All voices skipped. No models trained.")
            self.emit("progress", stage="Queued for RVC training", percent=35)
            async with slot:
                for i, (speaker, decision) in enumerate(selected):
                    self.progress = 36 + i * 63 // len(selected)
                    label = f"Training {decision['name']} ({i+1}/{len(selected)})"
                    self.training_stage = (self.progress, 36 + (i+1) * 63 // len(selected), label)
                    self.epochs = 0
                    self.emit("progress", stage=label, percent=self.progress)
                    try:
                        await self.train_voice(speaker, decision)
                    except Exception as exc:
                        self.emit("log", level="error", message=f"{decision['name']} failed: {exc}")
                    finally:
                        for folder in (self.folder / "training", self.folder / "stems" / speaker):
                            if folder.exists():
                                await asyncio.to_thread(shutil.rmtree, folder)
            if len(self.packages) != len(selected):
                raise ValueError(f"Trained {len(self.packages)} of {len(selected)} voices. Check logs.")
            self.progress = 100
            self.status = "completed"
            self.emit("progress", stage="Ready", percent=100)
            self.emit("done", status=self.status, packages=self.packages)
        except Exception as exc:
            self.fail(str(exc))
        finally:
            self.finished = time.time()
            await asyncio.to_thread(self.clean, set())

    def clean(self, keep):
        for path in self.folder.iterdir():
            if path.name not in keep:
                shutil.rmtree(path) if path.is_dir() else path.unlink()


def checksum(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


jobs = {}
slot = asyncio.Semaphore(1)


async def remove(job):
    async with job.review_lock:
        await remove_locked(job)


async def remove_locked(job):
    jobs.pop(job.id, None)
    job.task.cancel()
    with suppress(asyncio.CancelledError):
        await job.task
    if job.status in {"running", "review"}:
        job.fail("Job deleted")
    if job.folder.exists():
        await asyncio.to_thread(shutil.rmtree, job.folder)


async def purge():
    while True:
        cutoff = time.time() - TTL
        for folder in list(ROOT.iterdir()):
            if not re.fullmatch("[a-f0-9]{32}", folder.name) or not folder.is_dir():
                continue
            try:
                job = jobs.get(folder.name)
                if job and job.finished and job.finished <= cutoff:
                    # A review decision can refresh the expiry while purge waits for the lock.
                    async with job.review_lock:
                        if jobs.get(job.id) is job and job.finished and job.finished <= cutoff:
                            await remove_locked(job)
                elif not job and folder.stat().st_mtime <= cutoff:
                    await asyncio.to_thread(shutil.rmtree, folder)
            except OSError as exc:
                print("Cleanup deferred:", exc)
        await asyncio.sleep(min(TTL, 30))


@asynccontextmanager
async def lifespan(app):
    if not TOKEN or len(TOKEN) > 1024 or not all("!" <= c <= "~" for c in TOKEN):
        raise RuntimeError("API_TOKEN must be configured before starting Ghostline.")
    ROOT.mkdir(exist_ok=True)
    timer = asyncio.create_task(purge())
    try:
        yield
    finally:
        timer.cancel()
        with suppress(asyncio.CancelledError):
            await timer
        for job in list(jobs.values()):
            if job.status in {"running", "review"}:
                await remove(job)


def authorize(authorization: str = Header("")):
    if not TOKEN or len(TOKEN) > 1024 or not all("!" <= c <= "~" for c in TOKEN):
        raise HTTPException(503, "Worker token is not configured")
    if not hmac.compare_digest(authorization.encode(), ("Bearer " + TOKEN).encode()):
        raise HTTPException(401, "Invalid token", headers={"WWW-Authenticate": "Bearer"})


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


@app.get("/health")
async def health():
    return {"status": "ok"}


class Input(BaseModel):
    url: str = Field(max_length=4096)


@app.post("/jobs", dependencies=[Depends(authorize)])
async def submit(data: Input):
    url = validate(data.url)
    if (sum(j.status in {"running", "review"} for j in jobs.values()) >= MAX_ACTIVE_JOBS or
            len(jobs) >= MAX_RETAINED_JOBS):
        raise HTTPException(429, "Worker queue is full; finish or delete an existing job first.")
    job = Job()
    jobs[job.id] = job
    job.emit("progress", stage="Queued", percent=0)
    job.task = asyncio.create_task(job.run(url))
    return {"job_id": job.id}


async def lookup(id: str, auth=Depends(authorize)):
    if id not in jobs:
        raise HTTPException(404, "Job expired or missing")
    return jobs[id]


@app.get("/jobs/{id}/events")
async def events(job=Depends(lookup), last_event_id: int = Header(0, ge=0)):
    if last_event_id > len(job.events):
        raise HTTPException(400, "Unknown event ID")
    return StreamingResponse(job.stream(last_event_id), media_type="text/event-stream",
                             headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"})


@app.get("/jobs/{id}")
async def snapshot(job=Depends(lookup)):
    return dict(status=job.status, progress=job.progress,
                packages=job.packages, error=job.error, speakers=job.speakers)


@app.delete("/jobs/{id}")
async def delete(job=Depends(lookup)):
    await remove(job)
    return {"status": "deleted"}


class Decision(BaseModel):
    verified: bool = Field(strict=True)
    name: str = Field(default="", max_length=64)


@app.get("/jobs/{id}/voices/{speaker}/preview")
async def preview(speaker: str, job=Depends(lookup)):
    async with job.review_lock:
        if job.status != "review" or speaker not in job.speakers or speaker in job.decisions:
            raise HTTPException(404, "Preview unavailable")
        # First ten seconds of the cleaned training audio, mono PCM16.
        path = job.folder / "previews" / (speaker + ".pcm")
        try:
            size = path.stat().st_size
            if path.is_symlink() or not 2 <= size <= MAX_PREVIEW_BYTES or size % 2:
                raise OSError("Invalid sample")
            with path.open("rb") as stream:
                data = stream.read(MAX_PREVIEW_BYTES + 1)
            if len(data) != size:
                raise OSError("Sample changed")
        except OSError:
            raise HTTPException(404, "Preview unavailable") from None
        return Response(data, media_type="application/octet-stream",
                        headers={"Cache-Control": "no-store"})


@app.post("/jobs/{id}/voices/{speaker}/review")
async def review(speaker: str, decision: Decision, job=Depends(lookup)):
    name = decision.name.strip() if decision.verified else ""
    if decision.verified and (not name or not name.isprintable()):
        raise HTTPException(422, "Enter a visible name")
    async with job.review_lock:
        if speaker in job.decisions:
            previous = job.decisions[speaker]
            if previous["name"] == name and previous["verified"] == decision.verified:
                return previous
            raise HTTPException(409, "Already reviewed")
        if job.status != "review" or speaker not in job.speakers:
            raise HTTPException(404, "Voice unavailable")
        result = dict(speaker=speaker, verified=decision.verified, name=name)
        if not decision.verified:
            await asyncio.to_thread(shutil.rmtree, job.folder / "stems" / speaker)
        job.decisions[speaker] = result
        (job.folder / "previews" / (speaker + ".pcm")).unlink(missing_ok=True)
        job.finished = time.time()
        job.emit("reviewed", **result)
        if len(job.decisions) == len(job.speakers):
            job.review_done.set()
        return result


def package_info(path):
    """Read local ZIP metadata without opening model weights or extracting anything."""
    if path.is_symlink() or not path.is_file() or path.stat().st_size > MAX_PACKAGE_BYTES:
        raise ValueError("Not a regular RVC archive")
    with zipfile.ZipFile(path) as archive:
        members = archive.infolist()
        if len(members) != 2 or {Path(m.filename).suffix for m in members} != {".pth", ".index"}:
            raise ValueError("Expected one checkpoint and one retrieval index")
        if sum(m.file_size for m in members) > MAX_PACKAGE_BYTES:
            raise ValueError("RVC package exceeds size limit")
        stems = set()
        for member in members:
            name = member.filename
            if (member.is_dir() or member.file_size <= 0 or member.flag_bits & 1 or
                    "/" in name or "\\" in name or ":" in name or not name.isprintable() or
                    len(name) > 128 or Path(name).name != name):
                raise ValueError("Invalid RVC archive member")
            stems.add(Path(name).stem)
        if len(stems) != 1:
            raise ValueError("Mismatched checkpoint and index")
        meta = json.loads(archive.comment)
        if (not isinstance(meta, dict) or not isinstance(meta.get("name"), str) or
                not meta["name"].strip() or not meta["name"].isprintable() or len(meta["name"]) > 64):
            raise ValueError("Invalid voice metadata")
        info = {"name": meta["name"]}
        epochs = meta.get("epochs")
        if type(epochs) is int and 1 <= epochs <= 10000:
            info["epochs"] = epochs
        return stems.pop(), info


@app.get("/voices", dependencies=[Depends(authorize)])
def library():
    result = []
    for path in sorted(LIBRARY.glob("*.zip")):
        if not re.fullmatch("[0-9a-f]{32}", path.stem):
            continue
        try:
            _, info = package_info(path)
        except (OSError, ValueError, zipfile.BadZipFile, UnicodeError):
            # A damaged local package cannot hide other saved voices.
            continue
        result.append(dict(voice_id=path.stem, **info))
    return result


@app.get("/voices/{voice_id}/rvc", dependencies=[Depends(authorize)])
async def saved_download(voice_id: str):
    if not re.fullmatch("[0-9a-f]{32}", voice_id):
        raise HTTPException(404, "Unknown RVC model")
    path = LIBRARY / (voice_id + ".zip")
    if not path.is_file():
        raise HTTPException(404, "Unknown RVC model")
    try:
        name, _ = await asyncio.to_thread(package_info, path)
    except (OSError, ValueError, zipfile.BadZipFile, UnicodeError):
        raise HTTPException(409, "Saved RVC package is unavailable or malformed") from None
    return FileResponse(path, filename=name + ".zip", media_type="application/zip")
