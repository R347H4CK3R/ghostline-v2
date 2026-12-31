FROM python:3.12-slim
COPY --from=denoland/deno:bin-2.4.5 /deno /usr/local/bin/deno
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg ca-certificates \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /worker
COPY requirements.txt rvc-requirements.txt prepare_rvc.py .
RUN --mount=type=secret,id=ca_bundle,target=/etc/ssl/certs/ca-certificates.crt pip install --no-cache-dir --index-url https://download.pytorch.org/whl/cpu torch==2.8.0 torchaudio==2.8.0 && \
    pip install --no-cache-dir -r requirements.txt && useradd -m worker && mkdir jobs voices && chown worker jobs voices
RUN --mount=type=secret,id=ca_bundle,target=/etc/ssl/certs/ca-certificates.crt python -m venv .trainer && \
    .trainer/bin/pip install --no-cache-dir --index-url https://download.pytorch.org/whl/cpu torch==2.11.0 torchaudio==2.11.0 && \
    .trainer/bin/pip install --no-cache-dir -r rvc-requirements.txt && python prepare_rvc.py
COPY --chown=worker pipeline/ pipeline/
COPY --chown=worker main.py .
USER worker
EXPOSE 8000
CMD ["python", "-m", "uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000"]
