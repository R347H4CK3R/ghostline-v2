import json
import subprocess
import sys
from pathlib import Path


def run(*args):
    print("+", *args, flush=True)
    subprocess.run(args, check=True)


def ffmpeg(*args):
    run("ffmpeg", "-nostdin", "-hide_banner", "-y", *args)


def ingest(url):
    run(sys.executable, "-m", "yt_dlp", "--ignore-config", "--no-playlist",
        "--no-live-from-start", "--match-filter", "!is_live", "--newline",
        "-f", "bv*[height<=720]+ba/b[height<=720]/b", "--print-to-file",
        "after_move:%(filepath)s", "path.txt", "--no-simulate", "--progress",
        "-o", "source.%(ext)s", "--", url)
    source = Path("path.txt").read_text().strip()
    ffmpeg("-i", source, "-map", "0:a:0", "-ar", "44100", "-ac", "2",
           "mix.wav", "-map", "0:v:0", "-c:v", "copy", "video.mkv")
    return json.loads(subprocess.check_output([
        "ffprobe", "-v", "error", "-show_entries", "format=duration,format_name",
        "-of", "json", source]))["format"]
