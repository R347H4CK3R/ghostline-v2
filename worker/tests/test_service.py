import asyncio
import hashlib
import json
import tempfile
import time
import zipfile
import io
import unittest
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient

import main
from pipeline.rsv_compiler import verify_rsv

# Exercise the real child process and ffmpeg without network access or model downloads.
SYNTHETIC = """
import os, sys
from pathlib import Path
from unittest.mock import patch
from pipeline import ingest
from pipeline.__main__ import main
import pipeline.__main__ as pipeline_main
pipeline_main.group = lambda *args: {"voice_1": None, "voice_2": None}
os.environ.pop('HF_TOKEN', None)
os.environ['SINGLE_SPEAKER'] = '1'
from types import SimpleNamespace
class FakeModel:
    def get_state_for_audio_prompt(self, path):
        assert path.read_bytes()[:4] == b'RIFF'
        return b'test-profile'
sys.modules['pocket_tts'] = SimpleNamespace(export_model_state=lambda state, path: Path(path).write_bytes(state))
import pipeline.voice
pipeline.voice.load = FakeModel
os.environ['DEVICE'] = 'cpu'
original = ingest.run
def local(*args):
    if 'yt_dlp' in args:
        original('ffmpeg', '-loglevel', 'error', '-f', 'lavfi', '-i', 'color=size=160x120',
                 '-f', 'lavfi', '-i', 'sine=frequency=400', '-t', '2', 'source.mkv')
        Path('path.txt').write_text('source.mkv')
    else:
        original(*args)
ingest.run = local
with patch('pipeline.separation.importlib.util.find_spec', return_value=None):
    main(sys.argv[1])
"""


class ServiceTest(unittest.TestCase):
    def test_job(self):
        launch = asyncio.create_subprocess_exec

        async def fake(executable, flag, module_flag, module, url, **kwargs):
            return await launch(executable, flag, "-c", SYNTHETIC, url, **kwargs)

        with (tempfile.TemporaryDirectory() as tmp,
              patch.object(main, "ROOT", Path(tmp)),
              patch.object(main, "TOKEN", "test"),
              patch.object(main, "LIBRARY", Path(tmp) / "library"),
              patch.object(asyncio, "create_subprocess_exec", fake),
              TestClient(main.app) as client):
            self.assertEqual(client.get("/health").json(), {"status": "ok"})
            self.assertEqual(client.post("/jobs", json={"url": "x"}).status_code, 401)
            client.headers.update({"Authorization": "Bearer test"})
            self.assertEqual(client.post("/jobs", json={"url": "https://youtube.com.bad/watch?v=abcdefghijk"}).status_code, 422)
            job = client.post("/jobs", json={"url": "https://youtu.be/abcdefghijk"}).json()["job_id"]
            path = "/jobs/" + job
            deadline = time.monotonic() + 15
            while main.jobs[job].status == "running" and time.monotonic() < deadline:
                time.sleep(.025)
            self.assertEqual(main.jobs[job].status, "review", main.jobs[job].events[-5:])
            self.assertEqual(client.get(path + "/rsv").status_code, 409)
            self.assertEqual(client.get("/voices").json(), [])
            url = path + "/voices/voice_1"
            self.assertGreater(len(client.get(url + "/preview").content), 48000)
            self.assertEqual(client.post(url + "/review", json={"verified": True, "name": " "}).status_code, 422)
            choice = {"verified": True, "name": "  My guest  "}
            saved = client.post(url + "/review", json=choice).json()
            self.assertEqual(saved["name"], "My guest")
            self.assertEqual(client.post(url + "/review", json=choice).json(), saved)
            self.assertEqual(len(client.get("/voices").json()), 1)
            self.assertEqual(client.get(path + "/rsv").status_code, 409)
            self.assertEqual(client.post(path + "/voices/voice_2/review",
                                         json={"verified": False}).status_code, 200)
            events = client.get(path + "/events")
            self.assertEqual(events.headers["x-accel-buffering"], "no")
            frames = events.text.strip().split("\n\n")
            self.assertIn("event: done", frames[-1], events.text[-1500:])
            for number, frame in enumerate(frames, 1):
                self.assertTrue(frame.startswith(f"id: {number}\n"))
            replay = client.get(path + "/events", headers={"Last-Event-ID": str(len(frames)-1)})
            self.assertEqual(replay.text.strip(), frames[-1])
            done = json.loads(frames[-1].split("data: ")[1])
            self.assertTrue(client.get(path).json()["rsv_ready"])
            self.assertEqual(done["speakers"], ["voice_1"])
            speech = {"speaker": "voice_1", "text": "Testing a new sentence."}
            self.assertEqual(client.post(path + "/speak", json=dict(speech, speaker="../")).status_code, 404)
            from pipeline.rsv_compiler import read_profile
            def render(output, speaker, text):
                self.assertEqual(read_profile(output, speaker), b"test-profile")
                self.assertEqual(text, speech["text"])
                return b"RIFF"
            with patch.object(main, "speak", render):
                spoken = client.post(path + "/speak", json=speech)
                self.assertEqual(spoken.headers["content-type"], "audio/wav")
                self.assertEqual(spoken.content, b"RIFF")
            data = client.get(path + "/rsv").content
            self.assertEqual(hashlib.sha256(data).hexdigest(), done["sha256"])
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                entries = json.loads(archive.read("manifest.json"))["characters"]
                self.assertEqual([e["display_name"] for e in entries], ["My guest"])
                self.assertFalse(any("voice_2" in n for n in archive.namelist()))
            folder = Path(tmp) / job
            self.assertEqual(list(folder.iterdir()), [folder / "export"])
            self.assertTrue(verify_rsv(folder / "export/output.rsv"))
            self.assertEqual(client.delete(path).status_code, 200)
            self.assertFalse(folder.exists())
            permanent = "/voices/" + saved["voice_id"]
            individual = client.get(permanent + "/rsv").content
            self.assertEqual(saved["sha256"], hashlib.sha256(individual).hexdigest())
            with zipfile.ZipFile(io.BytesIO(individual)) as archive:
                self.assertEqual(json.loads(archive.read("manifest.json"))["characters"], entries)
                self.assertEqual(archive.read("profiles/voice_1.safetensors"), b"test-profile")
                self.assertFalse(any("voice_2" in n for n in archive.namelist()))
            with patch.object(main, "speak", render):
                self.assertEqual(client.post(permanent + "/speak", json={"text": speech["text"]}).content, b"RIFF")
            client.headers.pop("Authorization")
            self.assertEqual(client.get("/voices").status_code, 401)
            self.assertEqual(client.get(permanent + "/rsv").status_code, 401)


class LifecycleTest(unittest.IsolatedAsyncioTestCase):
    async def test_cancel_running(self):
        launch = asyncio.create_subprocess_exec
        started = asyncio.Event()
        child = None

        async def sleep(executable, *args, **kwargs):
            nonlocal child
            child = await launch(executable, "-c", "import time; time.sleep(60)", **kwargs)
            started.set()
            return child

        with (tempfile.TemporaryDirectory() as tmp,
              patch.object(main, "ROOT", Path(tmp)),
              patch.object(asyncio, "create_subprocess_exec", sleep)):
            job = main.Job()
            job.task = asyncio.create_task(job.run("unused"))
            await asyncio.wait_for(started.wait(), 5)
            await asyncio.wait_for(main.remove(job), 5)
            self.assertIsNotNone(child.returncode)
            self.assertFalse(job.folder.exists())
            self.assertIn("event: error", job.events[-1])

    async def test_expiry(self):
        with (tempfile.TemporaryDirectory() as tmp,
              patch.object(main, "ROOT", Path(tmp)), patch.object(main, "jobs", {})):
            job = main.Job()
            main.jobs[job.id] = job
            job.fail("failed job")
            job.finished = 1
            job.task = asyncio.create_task(asyncio.sleep(0))
            timer = asyncio.create_task(main.purge())
            try:
                async with asyncio.timeout(5):
                    while job.folder.exists():
                        await asyncio.sleep(.01)
                self.assertNotIn(job.id, main.jobs)
            finally:
                timer.cancel()
                await asyncio.gather(timer, return_exceptions=True)
