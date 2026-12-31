import hashlib
import json
import tempfile
import unittest
import wave
import zipfile
from pathlib import Path

from pipeline.rsv_compiler import CharacterStem, compile_rsv, verify_rsv


class ContainerTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.stems = []
        for name in ("alice", "bob"):
            path = root / (name + ".wav")
            with wave.open(str(path), "wb") as out:
                out.setparams((1, 2, 16000, 0, "NONE", ""))
                out.writeframes(b"\x01\x02" * 8000)
            self.stems.append(CharacterStem(name, path))
        self.path = compile_rsv(self.stems, root / "export/output.rsv",
                                {"job_id": "test", "source_url": "example"})

    def test_round_trip(self):
        self.assertTrue(verify_rsv(self.path))
        self.assertEqual(self.path.read_bytes()[:5], b"RSV1\x00")
        with zipfile.ZipFile(self.path) as archive:
            manifest = json.loads(archive.read("manifest.json"))
            self.assertEqual(manifest["job_id"], "test")
            for stem, entry in zip(self.stems, manifest["characters"], strict=True):
                payload = stem.path.read_bytes()
                self.assertEqual(entry["duration"], .5)
                self.assertEqual(entry["sample_rate"], 16000)
                self.assertEqual(entry["sha256"], hashlib.sha256(payload).hexdigest())
                extracted = archive.extract(entry["file"], self.path.parent)
                self.assertEqual(Path(extracted).read_bytes(), payload)

    def test_magic(self):
        with self.path.open("r+b") as file:
            file.write(b"RSV2")
        self.assertFalse(verify_rsv(self.path))

    def test_bad_checksum_with_valid_zip_crc(self):
        with zipfile.ZipFile(self.path) as archive:
            files = {name: archive.read(name) for name in archive.namelist()}
        files["stems/alice.wav"] = files["stems/alice.wav"][:-2] + b"XX"
        with self.path.open("wb") as stream:
            stream.write(b"RSV1\x00")
            with zipfile.ZipFile(stream, "w") as archive:
                for name, payload in files.items():
                    archive.writestr(name, payload)
        self.assertFalse(verify_rsv(self.path))
