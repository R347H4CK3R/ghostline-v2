import io
import tempfile
import unittest
import wave
import zipfile
from pathlib import Path
from unittest.mock import patch

import numpy as np

from pipeline.rsv_compiler import CharacterStem, compile_rsv, read_profile, verify_rsv
from pipeline.voice import chunks, speak, validate_pcm


class VoiceTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        audio = root / "guest.wav"
        with wave.open(str(audio), "wb") as out:
            out.setparams((1, 2, 24000, 0, "NONE", ""))
            out.writeframes(b"\x00\x10" * 24000)
        state = root / "guest.safetensors"
        state.write_bytes(b"example-state")
        self.path = compile_rsv([CharacterStem("guest", audio, state)], root / "job.rsv",
                                {"job_id": "123"})

    def test_checksum(self):
        self.assertTrue(verify_rsv(self.path))
        self.assertEqual(read_profile(self.path, "guest"), b"example-state")
        with zipfile.ZipFile(self.path) as archive:
            files = {name: archive.read(name) for name in archive.namelist()}
        files["profiles/guest.safetensors"] = b"replacement"
        with self.path.open("wb") as stream:
            stream.write(b"RSV1\0")
            with zipfile.ZipFile(stream, "w") as archive:
                for name, payload in files.items():
                    archive.writestr(name, payload)
        self.assertFalse(verify_rsv(self.path))
        with self.assertRaises(ValueError):
            read_profile(self.path, "guest")

    def test_chunked_pcm(self):
        words = "This is a private test. " * 20
        self.assertEqual(" ".join(chunks(words)), words.strip())
        with patch("pipeline.voice.load") as load:
            model = load.return_value
            model.sample_rate = 24000
            samples = model.generate_audio.return_value
            samples.detach.return_value.cpu.return_value.numpy.return_value = np.ones(2400) * .1
            result = speak(self.path, "guest", words)
            self.assertEqual(model.generate_audio.call_count, len(list(chunks(words))))
            with wave.open(io.BytesIO(result)) as out:
                self.assertEqual(out.getframerate(), 24000)
                self.assertEqual(out.getnframes(), 2400 * model.generate_audio.call_count)

    def test_reject_silence_and_clipping(self):
        for sample in (b"\x00\x00", b"\xff\x7f"):
            with self.assertRaises(ValueError):
                validate_pcm(sample * 24000)
