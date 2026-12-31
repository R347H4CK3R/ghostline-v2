"""Run in the separate trainer environment. Never accept checkpoint uploads."""
import json
import os
import re
import subprocess
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from prepare_rvc import ENGINE


def check_pair(weights, index, epochs):
    import torch
    import faiss
    model = torch.load(weights, map_location="cpu", weights_only=True)
    if (model.get("version") != "v2" or not model.get("f0") or
            int(model.get("epoch", 0)) != epochs or int(model.get("step", 0)) < 1 or
            not model.get("config") or "emb_g.weight" not in model.get("weight", {})):
        raise ValueError("Missing or incomplete RVC v2 inference weights")
    for value in model["weight"].values():
        if not torch.isfinite(value).all():
            raise ValueError("Non-finite RVC weights")
    # Read from bytes so non-ASCII Windows account names also work with FAISS.
    import numpy as np
    features = faiss.deserialize_index(np.frombuffer(index.read_bytes(), dtype=np.uint8))
    if features.d != 768 or not features.is_trained or features.ntotal < 1:
        raise ValueError("Invalid or empty RVC v2 retrieval index")
    print(f"Validated epoch {epochs}, {model['step']} steps, {features.ntotal} index vectors")


def package(weights, index, destination, name, epochs):
    check_pair(weights, index, epochs)
    stem = re.sub(r"[^\w -]", "_", name).strip()[:48] or "voice"
    # A prefix also avoids Windows reserved names such as AUX.
    with zipfile.ZipFile(destination, "w") as archive:
        archive.write(weights, f"RVC_{stem}.pth")
        archive.write(index, f"RVC_{stem}.index")
        archive.comment = json.dumps({"name": name, "epochs": epochs}).encode()
    with zipfile.ZipFile(destination) as archive:
        if archive.testzip() is not None:
            raise ValueError("RVC ZIP verification failed")


def epoch_count(limit, clips, batch, target):
    """Approximate optimizer updates. Applio pads batches inside length buckets."""
    if target < 0:
        raise ValueError("RVC_TARGET_STEPS must be nonnegative")
    if not target:
        return limit
    steps = max(1, (clips + batch - 1) // batch)
    return min(limit, max(25, (target + steps - 1) // steps))


def train(speaker, destination, name):
    engine = Path(os.environ.get("APPLIO_ROOT", ENGINE)).resolve()
    if not (engine / "backend/architectures/rvc/train.py").exists():
        raise RuntimeError("Applio missing. Run prepare_rvc.py or Repair setup.")
    work = Path.cwd()
    dataset = work / "stems" / speaker
    exp = work / "training" / speaker
    exp.mkdir(parents=True)
    epochs = int(os.environ.get("RVC_EPOCHS", "100"))
    if not 1 <= epochs <= 10000:
        raise ValueError("RVC_EPOCHS must be between 1 and 10000")
    env = dict(os.environ, APPLIO_LOGS_DIR=str(exp.parent),
               APPLIO_CONFIG_DIR=str(work / "config"), PYTHONUNBUFFERED="1",
               OMP_NUM_THREADS=str(min(4, os.cpu_count() or 1)), OPENBLAS_NUM_THREADS="1")
    gpu = "-" if os.getenv("DEVICE") == "cpu" else "0"
    if gpu == "0":
        import torch
        if not torch.cuda.is_available():
            gpu = "-"

    def run(script, *args):
        subprocess.run([sys.executable, "-u", script, *map(str, args)],
                       cwd=engine, env=env, check=True)

    print("Preparing the RVC training set", flush=True)
    run("backend/train/preprocess/preprocess.py", exp, dataset, 40000, 1,
        "Automatic", False, 3.0, 0.3, "none")
    print("Extracting RMVPE pitch and ContentVec features", flush=True)
    run("backend/train/extract/extract.py", exp, "rmvpe", 1, gpu, 40000,
        "contentvec", "None", 2)
    run("backend/train/process/extract_index.py", exp, "Faiss")
    batch = 1 if gpu != "-" else 2
    clips = len((exp / "filelist.txt").read_bytes().splitlines())
    target = int(os.getenv("RVC_TARGET_STEPS", "2000"))
    epochs = epoch_count(epochs, clips, batch, target)
    print(f"Training plan: {clips} clips, batch size {batch}, {epochs} passes", flush=True)
    base = engine / "models/pretraineds/rvc/hifi-gan"
    print(f"Training RVC v2 for {epochs} epochs", flush=True)
    run("backend/architectures/rvc/train.py", speaker, epochs, epochs,
        base / "f0G40k.pth", base / "f0D40k.pth", gpu, batch, 40000,
        True, True, False, False, "HiFi-GAN", gpu != "-")
    matches = list(exp.glob(f"{speaker}_{epochs}e_*s.pth"))
    if len(matches) != 1:
        raise RuntimeError("Trainer did not produce the final inference checkpoint")
    package(matches[0], exp / f"{speaker}.index", destination, name, epochs)


if __name__ == "__main__":
    train(sys.argv[1], Path(sys.argv[2]), sys.argv[3])
