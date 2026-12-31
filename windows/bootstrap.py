"""Installed beside main.py. Keep secret values off command lines."""
import ipaddress
import os
from pathlib import Path
import secrets
import subprocess
import sys

from dotenv import dotenv_values, load_dotenv, set_key

ROOT = Path(__file__).resolve().parent
CONFIG = ROOT / ".env"


def configure():
    if not CONFIG.exists():
        CONFIG.write_bytes((ROOT / ".env.example").read_bytes())
        set_key(CONFIG, "DEVICE", "cpu", quote_mode="never")
    settings = dotenv_values(CONFIG)
    if not settings.get("API_TOKEN"):
        set_key(CONFIG, "API_TOKEN", secrets.token_urlsafe(24), quote_mode="never")
    if token := os.environ.get("RSV_NEW_TOKEN"):
        set_key(CONFIG, "HF_TOKEN", token, quote_mode="never")


def preflight():
    for tool, flag in (("deno", "--version"), ("ffmpeg", "-version"), ("ffprobe", "-version")):
        subprocess.run([tool, flag], check=True, stdout=subprocess.DEVNULL)
    import cv2
    import torch
    import torchaudio
    import torchcodec
    import yt_dlp
    import demucs
    from pocket_tts import TTSModel
    from pyannote.audio import Pipeline
    import main
    print("Worker dependencies loaded. Torch", torch.__version__)


def models():
    load_dotenv(CONFIG, override=True)
    from pipeline.voice import load
    print("Preparing the Pocket TTS voice encoder...", flush=True)
    load()
    if os.environ.get("SINGLE_SPEAKER") != "1":
        from pyannote.audio import Pipeline
        print("Preparing speaker identification...", flush=True)
        model = Pipeline.from_pretrained("pyannote/speaker-diarization-community-1",
                                         token=os.environ["HF_TOKEN"])
        if model is None:
            raise RuntimeError("Speaker model access denied")
    print("Preparing vocal separation...", flush=True)
    from demucs.pretrained import get_model
    get_model("htdemucs")


def serve(address):
    if ipaddress.ip_address(address) not in ipaddress.ip_network("100.64.0.0/10"):
        raise ValueError("A Tailscale IPv4 address is required")
    load_dotenv(CONFIG, override=True)
    if not os.getenv("API_TOKEN"):
        raise ValueError("Missing Android API token")
    import uvicorn
    print("RSV Voice Worker | Leave this window open. Press Ctrl+C to stop.", flush=True)
    uvicorn.run("main:app", host=address, port=8000, workers=1)


if __name__ == "__main__":
    os.chdir(ROOT)
    command = sys.argv[1]
    if command == "serve":
        serve(sys.argv[2])
    else:
        {"configure": configure, "preflight": preflight, "models": models}[command]()
