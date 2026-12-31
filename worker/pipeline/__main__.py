import os
import sys
from pathlib import Path

from .diarization import group
from .ingest import ingest
from .rsv_compiler import compile_rsv, verify_rsv
from .separation import separate
from .wav_exporter import export
from .voice import profiles


def stage(percent, label):
    print(f"@progress {percent} {label}", flush=True)


def main(url):
    stage(5, "Ingest")
    metadata = ingest(url)
    device = os.getenv("DEVICE", "auto")
    if device == "auto":
        try:
            import torch
            device = "cuda" if torch.cuda.is_available() else "cpu"
        except ImportError:
            device = "cpu"
    if device not in {"cpu", "cuda"}:
        raise ValueError("Invalid DEVICE")
    stage(30, "Vocal separation")
    audio = separate(device)
    stage(55, "Speaker identification")
    groups = group(audio, device)
    stage(75, "Exporting stems")
    stems = export(audio, groups)
    stage(84, "Cloning voices")
    stems = profiles(stems)
    stage(90, "Compiling RSV")
    path = compile_rsv(stems, Path("export/candidates.rsv"), {
        "job_id": Path.cwd().name, "source_url": url, "source_metadata": metadata})
    stage(95, "Verifying RSV")
    if not verify_rsv(path):
        raise ValueError("RSV verification failed")


if __name__ == "__main__":
    main(sys.argv[1])
