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
from contextlib import asynccontextmanager, suppress
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from dotenv import load_dotenv
from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import FileResponse, StreamingResponse
from pydantic import BaseModel, Field
from fastapi.responses import Response

from pipeline.rsv_compiler import speakers
from pipeline.voice import speak

BASE = Path(__file__).resolve().parent
load_dotenv(BASE / ".env")
ROOT = BASE / "jobs"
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
        self.output = self.folder / "export/output.rsv"
        self.events = []
        self.changed = asyncio.Event()
        self.status = "running"
        self.progress = 0
        self.speakers = []
        self.error = self.finished = None
        self.task = None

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
            if self.status != "running":
                break
            self.changed.clear()
            try:
                await asyncio.wait_for(self.changed.wait(), 12)
            except TimeoutError:
                yield ": keepalive\n\n"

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
                elif line:
                    self.emit("log", level=level, message=line)
        if pending:
            self.emit("log", level=level, message=pending)

    async def run(self, url):
        try:
            async with slot:
                env = dict(os.environ, PYTHONPATH=str(BASE), PYTHONIOENCODING="utf-8")
                env.pop("API_TOKEN", None)
                launch = asyncio.create_task(asyncio.create_subprocess_exec(
                    sys.executable, "-u", "-m", "pipeline", url, cwd=self.folder,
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
                await asyncio.to_thread(self.clean)
                digest = await asyncio.to_thread(self.checksum)
                self.speakers = speakers(self.output)
                if not self.speakers:
                    raise ValueError("Export has no voice profiles")
                size = self.output.stat().st_size
                self.progress = 100
                self.status = "completed"
                self.emit("progress", stage="Ready", percent=100)
                self.emit("done", status=self.status, rsv_filename=self.output.name,
                          size_bytes=size, sha256=digest, speakers=self.speakers)
        except Exception as exc:
            self.fail(str(exc))
        finally:
            self.finished = time.time()

    def clean(self):
        for path in self.folder.iterdir():
            if path.name != "export":
                shutil.rmtree(path) if path.is_dir() else path.unlink()

    def checksum(self):
        with self.output.open("rb") as stream:
            return hashlib.file_digest(stream, "sha256").hexdigest()


jobs = {}
slot = asyncio.Semaphore(1)


async def remove(job):
    jobs.pop(job.id, None)
    job.task.cancel()
    with suppress(asyncio.CancelledError):
        await job.task
    if job.status == "running":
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
            if job.status == "running":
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
                rsv_ready=job.status == "completed", error=job.error, speakers=job.speakers)


@app.get("/jobs/{id}/rsv")
async def download(job=Depends(lookup)):
    if job.status != "completed":
        raise HTTPException(409, "Export unavailable")
    return FileResponse(job.output, filename="output.rsv", media_type="application/octet-stream")


@app.delete("/jobs/{id}")
async def delete(job=Depends(lookup)):
    await remove(job)
    return {"status": "deleted"}


class Speech(BaseModel):
    speaker: str = Field(min_length=1, max_length=128)
    text: str = Field(min_length=1, max_length=2000)


@app.post("/jobs/{id}/speak")
async def synthesize(data: Speech, job=Depends(lookup)):
    if job.status != "completed":
        raise HTTPException(409, "Profiles unavailable")
    if data.speaker not in job.speakers:
        raise HTTPException(404, "Unknown speaker")
    if not data.text.strip() or any(len(word) > 180 for word in data.text.split()):
        raise HTTPException(422, "Supply words of at most 180 characters")
    async with slot:
        if job.id not in jobs:
            raise HTTPException(404, "Job expired")
        try:
            audio = await asyncio.to_thread(speak, job.output, data.speaker, data.text)
        except (ValueError, RuntimeError, OSError) as exc:
            raise HTTPException(500, "Speech generation failed. Check model access and profile.") from exc
    return Response(audio, media_type="audio/wav", headers={
        "Cache-Control": "no-store",
        "Content-Disposition": 'attachment; filename="synthetic-speech.wav"'})
