"""Install a checksum-pinned Applio backend and only the RVC assets used here."""
import hashlib
import shutil
import tempfile
import tarfile
import urllib.request
import zipfile
from pathlib import Path

REVISION = "62862ca7f0b4e29333058b73ac9d30c644e26899"
BASE = Path(__file__).resolve().parent / ".applio"
ENGINE = BASE / ("Applio-" + REVISION)
ASSETS = {
    "embedders/contentvec/config.json": "2ddde063b795d38d9051a7215a092fecf4cfe148b54251e38de51d88d356898b",
    "embedders/contentvec/pytorch_model.bin": "d8dd400e054ddf4e6be75dab5a2549db748cc99e756a097c496c099f65a4854e",
    "predictors/rmvpe.pt": "6d62215f4306e3ca278246188607209f09af3dc77ed4232efdd069798c4ec193",
    "pretrained_v2/f0G40k.pth": "3b2c44035e782c4b14ddc0bede9e2f4a724d025cd073f736d4f43708453adfcb",
    "pretrained_v2/f0D40k.pth": "6b6ab091e70801b28e3f41f335f2fc5f3f35c75b39ae2628d419644ec2b0fa09",
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def fetch(url, dest, expected):
    if dest.is_file() and digest(dest) == expected:
        return
    print("Downloading", dest.name, flush=True)
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest.parent) as temp:
        part = Path(temp) / "download"
        with urllib.request.urlopen(url, timeout=180) as src, part.open("wb") as out:
            shutil.copyfileobj(src, out, 1024 * 1024)
        if digest(part) != expected:
            raise ValueError(f"Checksum mismatch for {dest.name}")
        part.replace(dest)


def prepare_speakers():
    url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/"
    temp = BASE / "speakers.tar.bz2"
    fetch(url + "speaker-segmentation-models/sherpa-onnx-reverb-diarization-v1.tar.bz2",
          temp, "615761e980be1688da0ef81618c056134d63aa55ea0a5f1494c47393b9398eab")
    with tarfile.open(temp) as archive:
        for member in ["model.onnx", "LICENSE"]:
            stream = archive.extractfile("sherpa-onnx-reverb-diarization-v1/" + member)
            (BASE / ("reverb-" + member)).write_bytes(stream.read())
    fetch(url + "speaker-recongition-models/3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx",
          BASE / "campplus.onnx", "98daf9bcf1c8abf3db374fec4c27a5eda7c58705bb3f180d057b085a72a88bb5")


def prepare():
    prepare_speakers()
    archive = BASE / "engine.zip"
    fetch(f"https://codeload.github.com/IAHispano/Applio/zip/{REVISION}", archive,
          "efd642afad36644d74c72964cef62f1c5acc6eb4aa8b24edee98871b769a0d77")
    with zipfile.ZipFile(archive) as package:
        package.extractall(BASE)
    for key, expected in ASSETS.items():
        destination = ENGINE / "models" / key.replace("pretrained_v2", "pretraineds/rvc/hifi-gan")
        fetch("https://huggingface.co/IAHispano/Applio/resolve/main/Resources/" + key,
              destination, expected)
    print("RVC trainer and pretrained models ready.")


if __name__ == "__main__":
    prepare()
