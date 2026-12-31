"""RSV1 is a prefixed ZIP with uncompressed PCM members."""
import hashlib
import io
import json
import re
import shutil
import tempfile
import wave
import zipfile
from dataclasses import dataclass
from pathlib import Path

MAGIC = b"RSV1\x00"


@dataclass(frozen=True)
class CharacterStem:
    name: str
    path: Path
    profile: Path | None = None


ENGINE = "pocket-tts-4.0.1/english"


def profile_info(name, stream):
    return {"engine": ENGINE, "file": f"profiles/{name}.safetensors",
            "sha256": hashlib.file_digest(stream, "sha256").hexdigest()}


def speakers(path):
    with zipfile.ZipFile(path) as archive:
        return [e["name"] for e in json.loads(archive.read("manifest.json"))["characters"]
                if "profile" in e]


def read_profile(path, speaker):
    with zipfile.ZipFile(path) as archive:
        entries = json.loads(archive.read("manifest.json"))["characters"]
        info = next(e["profile"] for e in entries if e["name"] == speaker)
        data = archive.read(info["file"])
        if not data or info != profile_info(speaker, io.BytesIO(data)):
            raise ValueError("Profile integrity or version check failed")
        return data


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
                if stem.profile:
                    if not re.fullmatch(r"[\w-]+", stem.name) or not stem.profile.stat().st_size:
                        raise ValueError("Invalid voice profile")
                    with stem.profile.open("rb") as stream:
                        info = profile_info(stem.name, stream)
                    if info["file"] in archive.namelist():
                        raise ValueError("Repeated speaker")
                    characters[-1]["profile"] = info
                    archive.write(stem.profile, info["file"])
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
                    if "profile" in entry:
                        info = entry.pop("profile")
                        voice = info["file"]
                        if voice in expected or not re.fullmatch(r"profiles/[\w-]+\.safetensors", voice):
                            return False
                        expected.add(voice)
                        with archive.open(voice) as stream:
                            if not stream.read(1):
                                return False
                            stream.seek(0)
                            if info != profile_info(entry["name"], stream):
                                return False
                    if "display_name" in entry and not entry.pop("display_name").strip():
                        return False
                    with archive.open(member) as stream:
                        if entry != dict(name=entry["name"], file=member, **describe(stream)):
                            return False
                return bool(entries) and len(expected) == len(archive.namelist())
    except Exception:
        return False


def save_selection(source: Path, destination: Path, names: dict[str, str]):
    """Publish only the selected members after checking their original hashes."""
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent) as temp:
        candidate = Path(temp) / "selected.rsv"
        with zipfile.ZipFile(source) as src, candidate.open("wb") as raw:
            manifest = json.loads(src.read("manifest.json"))
            entries = [e for e in manifest["characters"] if e["name"] in names]
            if not entries or len(entries) != len(names):
                raise ValueError("Unknown voice selection")
            manifest["characters"] = entries
            raw.write(MAGIC)
            with zipfile.ZipFile(raw, "w") as dest:
                for entry in entries:
                    entry["display_name"] = names[entry["name"]]
                    for member in [entry["file"], entry["profile"]["file"]]:
                        with src.open(member) as data, dest.open(member, "w", force_zip64=True) as out:
                            shutil.copyfileobj(data, out, 1024 * 1024)
                dest.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False).encode())
        if not verify_rsv(candidate):
            raise ValueError("Selected export failed verification")
        candidate.replace(destination)


def saved_info(path):
    with zipfile.ZipFile(path) as archive:
        entry = json.loads(archive.read("manifest.json"))["characters"][0]
        return dict(voice_id=path.stem, speaker=entry["name"], name=entry["display_name"])
