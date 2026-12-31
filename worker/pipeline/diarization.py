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


def group(audio, device):
    token = os.getenv("HF_TOKEN")
    if not token:
        print("No HF_TOKEN. Exporting one unassigned voice track.")
        return {"unassigned": None}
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
    for i, (speaker, ranges) in enumerate(clusters.items(), 1):
        match = votes[speaker].most_common(1)
        label = f"voice_{i}" + (f"_face_{match[0][0]}" if match else "")
        print(speaker, "->", label, len(ranges), "segments")
        result[label] = ranges
    if not result:
        raise ValueError("No speech detected")
    return result
