import os
import struct
import tempfile
import unittest
import wave
from contextlib import chdir
from pathlib import Path
from unittest.mock import patch

from pipeline.ingest import ffmpeg
from pipeline.diarization import solo_turns
from pipeline.wav_exporter import export


class StemTest(unittest.TestCase):
    def test_overlap_never_conditions_both_voices(self):
        self.assertEqual(solo_turns({"a": [(0, 3)], "b": [(2, 4)]}),
                         {"a": [(0, 2)], "b": [(3, 4)]})

    def test_two_turns_preserve_timeline(self):
        with (tempfile.TemporaryDirectory() as tmp, chdir(tmp),
              patch.dict(os.environ, OUTPUT_CHANNELS="2", OUTPUT_SAMPLE_RATE="16000",
                         TRIM_SILENCE="0")):
            ffmpeg("-loglevel", "error", "-f", "lavfi", "-i", "sine=frequency=500:duration=2", "input.wav")
            stems = export(Path("input.wav"), {"one": [(0, .95)], "two": [(1.05, 2)]})
            for i, stem in enumerate(stems):
                with wave.open(str(stem.path), "rb") as stream:
                    self.assertEqual(stream.getnchannels(), 2)
                    self.assertEqual(stream.getframerate(), 16000)
                    self.assertAlmostEqual(stream.getnframes(), 32000, delta=200)
                    for second in (0, 1):
                        stream.setpos(second * 16000 + 4000)
                        samples = struct.unpack("<8000h", stream.readframes(4000))
                        self.assertEqual(max(samples) > 100, i == second)
