import os
from pathlib import Path

from .ingest import ffmpeg
from dataclasses import dataclass


@dataclass
class CharacterStem:
    name: str
    path: Path


def export(audio, groups):
    Path("stems").mkdir()
    stems = []
    for name, turns in groups.items():
        filters = []
        if turns:
            # Evaluate on short frames so the timeline stays aligned across speakers.
            gate = "+".join(f"between(t,{a:.5f},{b:.5f})" for a, b in turns)
            filters.extend(["asetnsamples=n=441:p=0", f"volume='{gate}':eval=frame"])
        if os.getenv("TRIM_SILENCE") == "1":
            filters.append("silenceremove=start_periods=1:start_threshold=-50dB:"
                           "stop_periods=-1:stop_duration=0.25:stop_threshold=-50dB")
        filters.append("loudnorm=I=-16:TP=-1.5:LRA=11")
        Path("filters.txt").write_text(",".join(filters))
        path = Path("stems") / name / "speech.wav"
        path.parent.mkdir()
        channels = os.getenv("OUTPUT_CHANNELS", "1")
        if channels not in ("1", "2"):
            raise ValueError("OUTPUT_CHANNELS must be 1 or 2")
        ffmpeg("-i", audio, "-filter_script:a", "filters.txt", "-ar",
               os.getenv("OUTPUT_SAMPLE_RATE", "44100"), "-ac", channels,
               "-c:a", "pcm_s16le", path)
        stems.append(CharacterStem(name, path))
    return stems
