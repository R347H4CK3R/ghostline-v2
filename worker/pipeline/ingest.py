import json
import math
import os
import subprocess
import sys
from pathlib import Path


def run(*args):
    print("+", *args, flush=True)
    subprocess.run(args, check=True)


def ffmpeg(*args):
    run("ffmpeg", "-nostdin", "-hide_banner", "-y", *args)


def ingest(url):
    max_seconds = int(os.getenv("MAX_SOURCE_SECONDS", "3600"))
    max_bytes = int(os.getenv("MAX_SOURCE_BYTES", str(1024 * 1024 * 1024)))
    if not 1 <= max_seconds <= 14400 or not 1024 <= max_bytes <= 8 * 1024 * 1024 * 1024:
        raise ValueError("Invalid source duration or size limit")
    run(sys.executable, "-m", "yt_dlp", "--ignore-config", "--no-playlist",
        "--no-live-from-start", "--match-filter", f"!is_live & duration <= {max_seconds}",
        "--max-filesize", str(max_bytes), "--newline",
        "-f", "bv*[height<=720]+ba/b[height<=720]/b", "--print-to-file",
        "after_move:%(filepath)s", "path.txt", "--no-simulate", "--progress",
        "-o", "source.%(ext)s", "--", url)
    source = Path(Path("path.txt").read_text().strip())
    if (source.is_symlink() or not source.is_file() or source.resolve().parent != Path.cwd().resolve() or
            not source.name.startswith("source.") or source.stat().st_size > max_bytes):
        raise ValueError("Downloaded source file is missing, unsafe or exceeds the size limit")
    meta = json.loads(subprocess.check_output([
        "ffprobe", "-v", "error", "-show_entries", "format=duration,format_name",
        "-of", "json", str(source)]))["format"]
    try:
        duration = float(meta.get("duration", 0))
    except (ValueError, TypeError):
        duration = 0
    if not math.isfinite(duration) or not 0 < duration <= max_seconds:
        raise ValueError("Source duration unavailable or exceeds the configured limit")
    ffmpeg("-i", str(source), "-map", "0:a:0", "-ar", "44100", "-ac", "2",
           "mix.wav", "-map", "0:v:0", "-c:v", "copy", "video.mkv")
    return meta
