import os
import sys
from pathlib import Path

from .diarization import group
from .ingest import ingest, ffmpeg
from .separation import separate
from .wav_exporter import export
import wave


def stage(percent, label):
    print(f"@progress {percent} {label}", flush=True)


def main(url):
    stage(5, "Ingest")
    ingest(url)
    device = os.getenv("DEVICE", "auto")
    if device == "auto":
        try:
            import torch
            device = "cuda" if torch.cuda.is_available() else "cpu"
        except ImportError:
            device = "cpu"
    if device not in {"cpu", "cuda"}:
        raise ValueError("Invalid DEVICE")
    stage(12, "Vocal separation")
    audio = separate(device)
    stage(22, "Speaker identification")
    groups = group(audio, device)
    max_tracks = max(1, int(os.getenv("MAX_TRACKS", "24")))
    if len(groups) > max_tracks:
        raise ValueError(f"Too many speaker tracks (limit {max_tracks}); use a shorter recording.")
    stage(30, "Preparing speaker samples")
    os.environ.update(TRIM_SILENCE="1", OUTPUT_CHANNELS="1", OUTPUT_SAMPLE_RATE="40000")
    stems = export(audio, groups)
    Path("previews").mkdir()
    for stem in stems:
        with wave.open(str(stem.path), "rb") as stream:
            duration = stream.getnframes() / stream.getframerate()
        if duration < 1:
            print(stem.name, "has less than a second of speech, omitting it")
            continue
        print(stem.name, round(duration, 1), "seconds of audio")
        if duration < 300:
            print("Short sample. Several minutes of clean speech are recommended for RVC.")
        ffmpeg("-i", stem.path, "-t", "10", "-ar", "24000", "-ac", "1",
               "-f", "s16le", Path("previews") / (stem.name + ".pcm"))


if __name__ == "__main__":
    main(sys.argv[1])
