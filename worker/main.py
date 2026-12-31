import asyncio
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
TOKEN = os.getenv("API_TOKEN", "")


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

    def emit(self, kind, **data):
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
            self.progress = start + (end - start) * epoch // self.epochs
            self.emit("progress", stage=f"{label} · epoch {epoch}/{self.epochs}",
                      percent=self.progress)

    async def read(self, pipe, level):
        pending = ""
        while block := await pipe.read(8192):
            lines = re.split(r"[\r\n]", pending + block.decode(errors="replace"))
            pending = lines.pop()
            for line in lines:
                match = re.fullmatch(r"@progress (\d{1,2}) (.+)", line)
                if level == "stdout" and match:
                    self.progress = int(match[1])
                    self.emit("progress", stage=match[2], percent=self.progress)
                elif line.strip():
                    if level == "stdout" and self.training_stage:
                        self.training_progress(line)
                    self.emit("log", level=level, message=line)
        if pending:
            self.emit("log", level=level, message=pending)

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
                    await remove(job)
                elif not job and folder.stat().st_mtime <= cutoff:
                    await asyncio.to_thread(shutil.rmtree, folder)
            except OSError as exc:
                print("Cleanup deferred:", exc)
        await asyncio.sleep(min(TTL, 30))


@asynccontextmanager
async def lifespan(app):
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
    if TOKEN and not hmac.compare_digest(authorization.encode(), ("Bearer " + TOKEN).encode()):
        raise HTTPException(401, "Invalid token", headers={"WWW-Authenticate": "Bearer"})


app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


@app.get("/health")
async def health():
    return {"status": "ok"}


class Input(BaseModel):
    url: str


@app.post("/jobs", dependencies=[Depends(authorize)])
async def submit(data: Input):
    url = validate(data.url)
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
        data = (job.folder / "previews" / (speaker + ".pcm")).read_bytes()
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


@app.get("/voices", dependencies=[Depends(authorize)])
def library():
    result = []
    for path in sorted(LIBRARY.glob("*.zip")):
        with zipfile.ZipFile(path) as archive:
            result.append(dict(voice_id=path.stem, **json.loads(archive.comment)))
    return result


@app.get("/voices/{voice_id}/rvc", dependencies=[Depends(authorize)])
async def saved_download(voice_id: str):
    path = LIBRARY / (voice_id + ".zip")
    if not re.fullmatch("[0-9a-f]{32}", voice_id) or not path.is_file():
        raise HTTPException(404, "Unknown RVC model")
    with zipfile.ZipFile(path) as archive:
        name = Path(archive.namelist()[0]).stem
    return FileResponse(path, filename=name + ".zip", media_type="application/zip")
