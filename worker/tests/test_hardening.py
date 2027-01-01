import asyncio
import json
import tempfile
import time
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient
from fastapi import HTTPException

import main
from pipeline import ingest


class PrivateWorkerTests(unittest.TestCase):
    def test_missing_token_fails_closed(self):
        with patch.object(main, 'TOKEN', ''):
            with self.assertRaises(HTTPException) as err:
                main.authorize('')
            self.assertEqual(err.exception.status_code, 503)
            with tempfile.TemporaryDirectory() as tmp, patch.object(main, 'ROOT', Path(tmp)):
                with self.assertRaisesRegex(RuntimeError, 'API_TOKEN'):
                    with TestClient(main.app):
                        pass

    def test_bounded_queue_before_workspace_creation(self):
        async def parked(job, url):
            await asyncio.Event().wait()
        with (tempfile.TemporaryDirectory() as tmp, patch.object(main, 'ROOT', Path(tmp)),
              patch.object(main, 'TOKEN', 'test'), patch.object(main, 'MAX_ACTIVE_JOBS', 1),
              patch.object(main, 'jobs', {}), patch.object(main.Job, 'run', parked),
              TestClient(main.app) as client):
            client.headers.update({'Authorization': 'Bearer test'})
            first = client.post('/jobs', json={'url': 'https://youtu.be/abcdefghijk'})
            self.assertEqual(first.status_code, 200)
            second = client.post('/jobs', json={'url': 'https://youtu.be/abcdefghijk'})
            self.assertEqual(second.status_code, 429)
            self.assertEqual(len(list(Path(tmp).iterdir())), 1)
            self.assertEqual(client.delete('/jobs/' + first.json()['job_id']).status_code, 200)

    def test_broken_saved_zip_does_not_break_library_or_download(self):
        with (tempfile.TemporaryDirectory() as tmp, patch.object(main, 'ROOT', Path(tmp) / 'jobs'),
              patch.object(main, 'LIBRARY', Path(tmp) / 'voices'), patch.object(main, 'TOKEN', 'test'),
              patch.object(main, 'jobs', {}), TestClient(main.app) as client):
            main.LIBRARY.mkdir()
            bad = '0' * 32
            good = '1' * 32
            (main.LIBRARY / (bad + '.zip')).write_bytes(b'corrupt')
            with zipfile.ZipFile(main.LIBRARY / (good + '.zip'), 'w') as archive:
                archive.writestr('RVC_voice.pth', b'weights')
                archive.writestr('RVC_voice.index', b'index')
                archive.comment = json.dumps({'name': 'My Voice', 'epochs': 100}).encode()
            # A local non-RVC archive with a plausible comment must not be offered.
            with zipfile.ZipFile(main.LIBRARY / ('2'*32+'.zip'), 'w') as archive:
                archive.writestr('../payload.exe', b'not a model')
                archive.comment = json.dumps({'name': 'Bad'}).encode()
            client.headers.update({'Authorization': 'Bearer test'})
            self.assertEqual([r['voice_id'] for r in client.get('/voices').json()], [good])
            self.assertEqual(client.get('/voices/' + bad + '/rvc').status_code, 409)
            self.assertEqual(client.get('/voices/' + good + '/rvc').status_code, 200)


class LogAndInputTests(unittest.IsolatedAsyncioTestCase):
    async def test_bounded_logs_and_incremental_utf8(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(main, 'ROOT', Path(tmp)), patch.object(main, 'MAX_LOG_EVENTS', 2):
            job = main.Job()
            stream = asyncio.StreamReader()
            stream.feed_data(b'A' * 12000 + b'\n' + '\u00e9'.encode()[:1])
            stream.feed_data('\u00e9'.encode()[1:] + b'\nthree\nfour\n')
            stream.feed_eof()
            await job.read(stream, 'stdout')
            data = [json.loads(s.split('data: ', 1)[1]) for s in job.events]
            self.assertLessEqual(len(data), 3) # 2 stored lines plus one truncation notice
            self.assertLessEqual(len(data[0]['message']), 4096)
            self.assertEqual(data[1]['message'], '\u00e9')
            self.assertIn('truncat', data[-1]['message'].lower())
            job.emit('done', status='completed')
            self.assertTrue(job.events[-1].startswith(f'id: {len(job.events)}\nevent: done'))

    async def test_expiry_rechecked_after_review_lock(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(main, 'ROOT', Path(tmp)), patch.object(main, 'jobs', {}):
            job = main.Job()
            main.jobs[job.id] = job
            job.finished = 1
            job.task = asyncio.create_task(asyncio.Event().wait())
            await job.review_lock.acquire()
            purge = asyncio.create_task(main.purge())
            try:
                await asyncio.sleep(.02)
                job.finished = time.time()
                job.review_lock.release()
                await asyncio.sleep(.05)
                self.assertIn(job.id, main.jobs)
            finally:
                purge.cancel()
                await asyncio.gather(purge, return_exceptions=True)
                await main.remove(job)


class IngestBoundsTests(unittest.TestCase):
    def test_reject_escape_and_overlong_before_ffmpeg(self):
        from contextlib import chdir
        with tempfile.TemporaryDirectory() as tmp, chdir(tmp):
            Path('source.mkv').write_bytes(b'abc')
            with (patch.object(ingest, 'run', side_effect=lambda *args: Path('path.txt').write_text('../escape.mkv')),
                  patch.object(ingest, 'ffmpeg') as ffmpeg):
                with self.assertRaisesRegex(ValueError, 'source file'):
                    ingest.ingest('https://youtu.be/abcdefghijk')
                ffmpeg.assert_not_called()
            with (patch.object(ingest, 'run', side_effect=lambda *args: Path('path.txt').write_text('source.mkv')),
                  patch.object(ingest.subprocess, 'check_output', return_value=b'{"format":{"duration":"999999"}}'),
                  patch.object(ingest, 'ffmpeg') as ffmpeg):
                with self.assertRaisesRegex(ValueError, 'duration'):
                    ingest.ingest('https://youtu.be/abcdefghijk')
                ffmpeg.assert_not_called()
