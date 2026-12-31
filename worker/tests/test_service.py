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

        async def fake(executable, flag, module_flag, module, url, *args, **kwargs):
            if module_flag.endswith("train_rvc.py"):
                self.assertEqual(module, "voice_1")
                self.assertEqual(args, ("My guest",))
                self.assertTrue((Path(kwargs["cwd"]) / "stems/voice_1/speech.wav").exists())
                self.assertFalse((Path(kwargs["cwd"]) / "stems/voice_2").exists())
                with zipfile.ZipFile(url, "w") as archive:
                    archive.writestr("guest.pth", b"mock weights")
                    archive.writestr("guest.index", b"mock index")
                    archive.comment = json.dumps(dict(name=args[0])).encode()
                import sys
                return await launch(sys.executable, "-c", "print('mock training')", **kwargs)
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
            self.assertEqual(client.get(path).json()["packages"], [])
            self.assertEqual(client.get("/voices").json(), [])
            url = path + "/voices/voice_1"
            self.assertGreater(len(client.get(url + "/preview").content), 48000)
            self.assertEqual(client.post(url + "/review", json={"verified": True, "name": " "}).status_code, 422)
            choice = {"verified": True, "name": "  My guest  "}
            saved = client.post(url + "/review", json=choice).json()
            self.assertEqual(saved["name"], "My guest")
            self.assertEqual(client.post(url + "/review", json=choice).json(), saved)
            self.assertEqual(client.get("/voices").json(), [])
            self.assertEqual(client.get(path).json()["packages"], [])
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
            self.assertEqual(done["packages"], client.get(path).json()["packages"])
            self.assertEqual(len(done["packages"]), 1)
            package = done["packages"][0]
            self.assertEqual(package["name"], "My guest")
            folder = Path(tmp) / job
            self.assertEqual(client.delete(path).status_code, 200)
            self.assertFalse(folder.exists())
            self.assertEqual(client.get("/voices").json()[0]["name"], "My guest")
            permanent = "/voices/" + package["voice_id"] + "/rvc"
            data = client.get(permanent).content
            self.assertEqual(hashlib.sha256(data).hexdigest(), package["sha256"])
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                self.assertEqual(sorted(archive.namelist()), ["guest.index", "guest.pth"])
            client.headers.pop("Authorization")
            self.assertEqual(client.get("/voices").status_code, 401)
            self.assertEqual(client.get(permanent).status_code, 401)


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


class TrainingPlanTest(unittest.TestCase):
    def test_adaptive_epochs(self):
        from pipeline.train_rvc import epoch_count
        self.assertEqual(epoch_count(100, 19, 1, 2000), 100)
        self.assertEqual(epoch_count(100, 110, 1, 2000), 25)
        self.assertEqual(epoch_count(100, 100, 2, 2000), 40)
        self.assertEqual(epoch_count(100, 110, 1, 0), 100)
        self.assertEqual(epoch_count(1, 5, 2, 2000), 1)

    def test_epoch_progress(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(main, "ROOT", Path(tmp)):
            job = main.Job()
            job.training_stage = (36, 57, "Training guest (1/3)")
            job.training_progress("Training RVC v2 for 100 epochs")
            job.training_progress("voice_6_face_40 | epoch=44 | step=836 | time=22:12:04")
            self.assertEqual(job.progress, 45)
            self.assertIn("epoch 44/100", job.events[-1])
