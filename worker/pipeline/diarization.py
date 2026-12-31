"""Associate speaker clusters with visible faces using lower-face motion."""
import os
from collections import Counter, defaultdict

import cv2


def active_faces():
    detector = cv2.CascadeClassifier(cv2.data.haarcascades + "haarcascade_frontalface_default.xml")
    video = cv2.VideoCapture("video.mkv")
    step = max(1, round(video.get(cv2.CAP_PROP_FPS) / 4))
    tracks = {}
    serial = 0
    samples = []
    frame = 0
    try:
        while video.grab():
            frame += 1
            if frame % step:
                continue
            ok, image = video.retrieve()
            if not ok:
                continue
            gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
            scale = min(1, 480 / gray.shape[1])
            gray = cv2.resize(gray, None, fx=scale, fy=scale)
            current = {}
            scores = {}
            for x, y, w, h in detector.detectMultiScale(gray, 1.15, 4, minSize=(36, 36)):
                mouth = cv2.resize(gray[y+2*h//3:y+h, x+w//4:x+3*w//4], (32, 16))
                distances = {i: abs(x-a)+abs(y-b) for i, (a, b, _) in tracks.items()}
                if distances and min(distances.values()) < w * .6:
                    key = min(distances, key=distances.get)
                    previous = tracks.pop(key)[2]
                    scores[key] = cv2.absdiff(previous, mouth).mean()
                else:
                    serial += 1
                    key = serial
                current[key] = x, y, mouth
            tracks = current
            if scores and max(scores.values()) > 4:
                samples.append((video.get(cv2.CAP_PROP_POS_MSEC)/1000, max(scores, key=scores.get)))
    finally:
        video.release()
    return samples


def solo_turns(clusters):
    """Keep only intervals where exactly one distinct speaker is active."""
    edges = defaultdict(Counter)
    for speaker, ranges in clusters.items():
        for start, end in ranges:
            edges[start][speaker] += 1
            edges[end][speaker] -= 1
    active = Counter()
    solo = {speaker: [] for speaker in clusters}
    previous = 0
    for timestamp in sorted(edges):
        if len(active) == 1:
            speaker = next(iter(active))
            solo[speaker].append((previous, timestamp))
        active += edges[timestamp]
        previous = timestamp
    return solo


def group(audio, device):
    token = os.getenv("HF_TOKEN")
    if os.getenv("SINGLE_SPEAKER") == "1":
        print("Single-speaker mode: using the entire voice track.")
        return {"voice_1": None}
    if not token:
        raise ValueError("Set HF_TOKEN for speaker diarization and Pocket TTS.")
    import torch
    from pyannote.audio import Pipeline
    model = Pipeline.from_pretrained("pyannote/speaker-diarization-community-1", token=token)
    model.to(torch.device(device))
    turns = model(str(audio)).speaker_diarization
    faces = active_faces()
    clusters = defaultdict(list)
    votes = defaultdict(Counter)
    for turn, _, speaker in turns.itertracks(yield_label=True):
        clusters[speaker].append((turn.start, turn.end))
        votes[speaker].update(face for t, face in faces if turn.start <= t < turn.end)
    result = {}
    for i, (speaker, ranges) in enumerate(solo_turns(clusters).items(), 1):
        if not ranges:
            raise ValueError(f"{speaker} has no speech without overlap")
        match = votes[speaker].most_common(1)
        label = f"voice_{i}" + (f"_face_{match[0][0]}" if match else "")
        print(speaker, "->", label, len(ranges), "segments")
        result[label] = ranges
    if not result:
        raise ValueError("No speech detected")
    return result
