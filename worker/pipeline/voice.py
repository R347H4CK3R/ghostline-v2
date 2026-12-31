"""Local Pocket TTS conditioning and new-text synthesis."""
import io
import tempfile
import wave
from dataclasses import replace
from pathlib import Path

from .ingest import ffmpeg
from .rsv_compiler import read_profile


def load():
    from pocket_tts import TTSModel
    model = TTSModel.load_model(language="english")
    if not model.has_voice_cloning:
        raise RuntimeError("Accept kyutai/pocket-tts model terms and configure HF_TOKEN")
    return model


def validate_pcm(data):
    import numpy as np
    samples = np.frombuffer(data, dtype="<i2").astype(float) / 32768
    if not len(samples) or np.sqrt(np.mean(samples**2)) < .001:
        raise ValueError("Silent voice audio")
    if np.max(np.abs(samples)) >= .9999:
        raise ValueError("Clipped voice audio")


def profiles(stems):
    from pocket_tts import export_model_state
    model = load()
    result = []
    for stem in stems:
        print("Encoding voice", stem.name)
        reference = Path("reference.wav")
        ffmpeg("-i", stem.path, "-af",
               "silenceremove=start_periods=1:start_threshold=-45dB:"
               "stop_periods=-1:stop_duration=0.25:stop_threshold=-45dB:stop_silence=0.1",
               "-t", "10", "-ar", "24000", "-ac", "1", "-c:a", "pcm_s16le", reference)
        with wave.open(str(reference), "rb") as stream:
            if stream.getnframes() < 24000:
                raise ValueError(f"{stem.name}: need at least one second of clean speech")
            pcm = stream.readframes(stream.getnframes())
            validate_pcm(pcm)
            preview = Path("export") / (stem.name + ".pcm")
            preview.parent.mkdir(exist_ok=True)
            preview.write_bytes(pcm)
        dest = Path(stem.path.stem + ".safetensors")
        export_model_state(model.get_state_for_audio_prompt(reference), str(dest))
        result.append(replace(stem, profile=dest))
    return result


def chunks(text):
    part = ""
    for word in text.split():
        if len(word) > 180:
            raise ValueError("Word too long")
        if len(part) + len(word) + 1 > 180:
            yield part
            part = ""
        part = (part + " " + word).strip()
    if part:
        yield part


def speak(archive, speaker, text):
    import numpy as np
    parts = list(chunks(text))
    if not parts:
        raise ValueError("Empty text")
    with tempfile.TemporaryDirectory() as tmp:
        profile = Path(tmp) / "voice.safetensors"
        profile.write_bytes(read_profile(archive, speaker))
        model = load()
        state = model.get_state_for_audio_prompt(profile)
    out = io.BytesIO()
    with wave.open(out, "wb") as stream:
        stream.setparams((1, 2, model.sample_rate, 0, "NONE", ""))
        for part in parts:
            samples = model.generate_audio(state, part).detach().cpu().numpy().reshape(-1)
            if not len(samples) or not np.isfinite(samples).all():
                raise ValueError("Invalid generated audio")
            gain = .96 / max(1., float(np.max(np.abs(samples))))
            pcm = (samples * gain * 32767).astype("<i2").tobytes()
            validate_pcm(pcm)
            stream.writeframes(pcm)
    return out.getvalue()


if __name__ == "__main__":
    import argparse
    from dotenv import load_dotenv
    load_dotenv(Path(__file__).resolve().parents[1] / ".env")
    parser = argparse.ArgumentParser(description="Speak using an exported RSV profile")
    parser.add_argument("archive", type=Path)
    parser.add_argument("speaker")
    parser.add_argument("text")
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.write_bytes(speak(args.archive, args.speaker, args.text))
