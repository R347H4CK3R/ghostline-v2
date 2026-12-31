import importlib.util
import subprocess
import sys
from pathlib import Path
from .ingest import ffmpeg, run


def separate(device):
    if importlib.util.find_spec("demucs"):
        try:
            run(sys.executable, "-m", "demucs", "-d", device, "--two-stems",
                "vocals", "-n", "htdemucs", "mix.wav")
            result = Path("separated/htdemucs/mix/vocals.wav")
            if result.is_file():
                return result
        except subprocess.CalledProcessError as exc:
            print(exc)
    print("Demucs unavailable. Using speech-band filter (background may remain).")
    ffmpeg("-i", "mix.wav", "-af", "highpass=f=90,lowpass=f=10000", "vocals.wav")
    return Path("vocals.wav")
