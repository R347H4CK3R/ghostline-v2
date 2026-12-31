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

from pipeline.rsv_compiler import speakers, save_selection, saved_info
from pipeline.voice import speak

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
        self.output = self.folder / "export/output.rsv"
        self.candidates = self.folder / "export/candidates.rsv"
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
            self.speakers = speakers(self.candidates)
            if not self.speakers:
                raise ValueError("No voice profiles")
            self.status = "review"
            self.finished = time.time()
            self.emit("review", speakers=self.speakers)
            await self.review_done.wait()
            self.finished = None
            self.status = "running"
            self.emit("progress", stage="Packaging verified voices", percent=98)
            selected = {k: v["name"] for k, v in self.decisions.items() if v["verified"]}
            if not selected:
                self.candidates.unlink()
                raise ValueError("All voices skipped. No profiles saved.")
            await asyncio.to_thread(save_selection, self.candidates, self.output, selected)
            self.candidates.unlink()
            digest = await asyncio.to_thread(checksum, self.output)
            self.speakers = list(selected)
            self.progress = 100
            self.status = "completed"
            self.emit("progress", stage="Ready", percent=100)
            self.emit("done", status=self.status, rsv_filename=self.output.name,
                      size_bytes=self.output.stat().st_size, sha256=digest, speakers=self.speakers)
        except Exception as exc:
            self.fail(str(exc))
        finally:
            self.finished = time.time()

    def clean(self):
        for path in self.folder.iterdir():
            if path.name != "export":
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


class Utterance(BaseModel):
    text: str = Field(min_length=1, max_length=2000)


class Speech(Utterance):
    speaker: str = Field(min_length=1, max_length=128)


@app.post("/jobs/{id}/speak")
async def synthesize(data: Speech, job=Depends(lookup)):
    if job.status != "completed":
        raise HTTPException(409, "Profiles unavailable")
    if data.speaker not in job.speakers:
        raise HTTPException(404, "Unknown speaker")
    return await render(job.output, data.speaker, data, job)


async def render(path, speaker, data, job=None):
    if not data.text.strip() or any(len(word) > 180 for word in data.text.split()):
        raise HTTPException(422, "Supply words of at most 180 characters")
    async with slot:
        if job and job.id not in jobs:
            raise HTTPException(404, "Job expired")
        try:
            audio = await asyncio.to_thread(speak, path, speaker, data.text)
        except (ValueError, RuntimeError, OSError) as exc:
            raise HTTPException(500, "Speech generation failed. Check model access and profile.") from exc
    return Response(audio, media_type="audio/wav", headers={
        "Cache-Control": "no-store",
        "Content-Disposition": 'attachment; filename="synthetic-speech.wav"'})


class Decision(BaseModel):
    verified: bool = Field(strict=True)
    name: str = Field(default="", max_length=64)


@app.get("/jobs/{id}/voices/{speaker}/preview")
async def preview(speaker: str, job=Depends(lookup)):
    async with job.review_lock:
        if job.status != "review" or speaker not in job.speakers or speaker in job.decisions:
            raise HTTPException(404, "Preview unavailable")
        # The exact mono PCM16 reference supplied to the model, at most ten seconds.
        data = (job.folder / "export" / (speaker + ".pcm")).read_bytes()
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
        if decision.verified:
            voice_id = uuid.uuid4().hex
            await asyncio.to_thread(save_selection, job.candidates, LIBRARY / (voice_id + ".rsv"),
                                    {speaker: name})
            result["voice_id"] = voice_id
            result["sha256"] = await asyncio.to_thread(checksum, LIBRARY / (voice_id + ".rsv"))
        job.decisions[speaker] = result
        (job.folder / "export" / (speaker + ".pcm")).unlink(missing_ok=True)
        job.finished = time.time()
        job.emit("reviewed", **result)
        if len(job.decisions) == len(job.speakers):
            job.review_done.set()
        return result


@app.get("/voices", dependencies=[Depends(authorize)])
def library():
    return [saved_info(path) for path in sorted(LIBRARY.glob("*.rsv"))]


def saved_voice(voice_id: str, auth=Depends(authorize)):
    path = LIBRARY / (voice_id + ".rsv")
    if not re.fullmatch("[0-9a-f]{32}", voice_id) or not path.is_file():
        raise HTTPException(404, "Unknown saved voice")
    return path


@app.get("/voices/{voice_id}/rsv")
async def saved_download(path=Depends(saved_voice)):
    return FileResponse(path, filename=path.name, media_type="application/octet-stream")


@app.post("/voices/{voice_id}/speak")
async def saved_speech(data: Utterance, path=Depends(saved_voice)):
    return await render(path, saved_info(path)["speaker"], data)
