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
    settings = dotenv_values(CONFIG)
    if not settings.get("API_TOKEN"):
        set_key(CONFIG, "API_TOKEN", secrets.token_urlsafe(24), quote_mode="never")


def preflight():
    for tool, flag in (("deno", "--version"), ("ffmpeg", "-version"), ("ffprobe", "-version")):
        subprocess.run([tool, flag], check=True, stdout=subprocess.DEVNULL)
    import cv2
    import torch
    import torchaudio
    import sherpa_onnx
    import yt_dlp
    import demucs
    import tempfile
    from demucs.audio import save_audio
    with tempfile.TemporaryDirectory() as tmp:
        save_audio(torch.zeros(2, 4410), str(Path(tmp) / "vocals.wav"), samplerate=44100)
    import main
    print("Worker dependencies loaded. Torch", torch.__version__)


def models():
    load_dotenv(CONFIG, override=True)
    from prepare_rvc import prepare_speakers
    print("Preparing local speaker detection...", flush=True)
    prepare_speakers()
    print("Preparing vocal separation...", flush=True)
    from demucs.pretrained import get_model
    get_model("htdemucs")


def serve(address):
    if ipaddress.ip_address(address) not in ipaddress.ip_network("100.64.0.0/10"):
        raise ValueError("A Tailscale IPv4 address is required")
    load_dotenv(CONFIG, override=True)
    if not os.getenv("API_TOKEN"):
        raise ValueError("Missing Android API token")
    os.environ["RVC_PYTHON"] = str(ROOT / ".trainer/Scripts/python.exe")
    import uvicorn
    print("Ghostline v2 | Leave this window open. Press Ctrl+C to stop.", flush=True)
    uvicorn.run("main:app", host=address, port=8000, workers=1)


if __name__ == "__main__":
    os.chdir(ROOT)
    command = sys.argv[1]
    if command == "serve":
        serve(sys.argv[2])
    else:
        {"configure": configure, "preflight": preflight, "models": models}[command]()
