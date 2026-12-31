"""RSV1 is a prefixed ZIP with uncompressed PCM members."""
import hashlib
import json
import re
import wave
import zipfile
from dataclasses import dataclass
from pathlib import Path

MAGIC = b"RSV1\x00"


@dataclass(frozen=True)
class CharacterStem:
    name: str
    path: Path


def describe(stream):
    digest = hashlib.file_digest(stream, "sha256").hexdigest()
    stream.seek(0)
    with wave.open(stream, "rb") as audio:
        rate = audio.getframerate()
        if not rate or not audio.getnframes():
            raise ValueError("Empty audio")
        return dict(duration=audio.getnframes() / rate, sample_rate=rate,
                    channels=audio.getnchannels(), sha256=digest)


def compile_rsv(stems: list[CharacterStem], out_path: Path, metadata: dict) -> Path:
    if not stems:
        raise ValueError("No stems")
    out_path.parent.mkdir(parents=True, exist_ok=True)
    characters = []
    with out_path.open("wb") as raw:
        raw.write(MAGIC)
        with zipfile.ZipFile(raw, "w") as archive:
            for stem in stems:
                member = "stems/" + stem.path.name
                if member in archive.namelist() or not re.fullmatch(r"stems/[\w-]+\.wav", member):
                    raise ValueError("Invalid or repeated stem name")
                with stem.path.open("rb") as stream:
                    characters.append(dict(name=stem.name, file=member, **describe(stream)))
                archive.write(stem.path, member)
            archive.writestr("manifest.json", json.dumps(
                {**metadata, "characters": characters}, ensure_ascii=False).encode())
    return out_path


def verify_rsv(path: Path) -> bool:
    try:
        with path.open("rb") as raw:
            if raw.read(len(MAGIC)) != MAGIC:
                return False
            with zipfile.ZipFile(raw) as archive:
                entries = json.loads(archive.read("manifest.json"))["characters"]
                expected = {"manifest.json"}
                for entry in entries:
                    member = entry["file"]
                    if member in expected or not re.fullmatch(r"stems/[\w-]+\.wav", member):
                        return False
                    expected.add(member)
                    with archive.open(member) as stream:
                        if entry != dict(name=entry["name"], file=member, **describe(stream)):
                            return False
                return bool(entries) and len(expected) == len(archive.namelist())
    except Exception:
        return False
