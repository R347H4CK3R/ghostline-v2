# RSV

A two-screen Android client for a private, single-process FastAPI worker. The Dell handles all media and inference. Use only videos you have permission to process.

## Build and install

Create an empty GitHub repository. From this checkout, run the following after replacing OWNER and REPO. If starting from a source ZIP, first run `git init -b main`, `git add .`, `git update-index --chmod=+x gradlew worker/start.sh` and `git commit -m "Initial import"`.

```sh
git remote add origin https://github.com/OWNER/REPO.git
git push -u origin main
```

In **Actions → Build debug APK**, open a successful run and download **app-debug-apk** under Artifacts. Unzip it and install the APK on Android 8+. Fresh runners may use different debug signing keys. If Android rejects an update, uninstall the old debug app first (clears settings).

Local builds use JDK 17, Android SDK 36 and build tools 35.0.0. Set ANDROID_HOME and run `chmod +x gradlew && ./gradlew assembleDebug`. Output is `app/build/outputs/apk/debug/app-debug.apk`.

## Private network

Connect the phone and Dell to the same Tailscale network. On the Dell run `tailscale ip -4` or find its MagicDNS name in `tailscale status`. Allow the phone to reach TCP 8000 in your tailnet policy and host firewall. The service binds **all interfaces**. Keep the firewall default-deny on other interfaces, remove any broader Python allow rules and never forward this port from your router.

- Windows, elevated PowerShell (check the adapter name with `Get-NetAdapter`)
  ```powershell
  New-NetFirewallRule -DisplayName "RSV on Tailscale" -Direction Inbound -Action Allow -InterfaceAlias "Tailscale" -Protocol TCP -LocalPort 8000
  ```
- Linux with UFW enabled, run `sudo ufw allow in on tailscale0 to any port 8000 proto tcp`.

## Start the Dell worker

Install Python 3.11 or 3.12, FFmpeg with ffprobe, and Deno on PATH. Current yt-dlp releases use Deno for YouTube JavaScript challenges. From `worker/`, copy `.env.example` to `.env`. Set a long random ASCII `API_TOKEN` (strongly recommended). Blank disables authentication. Health is always public.

Run `./start.sh` (Linux) or `.\start.ps1` (Windows PowerShell). Both create a venv and install dependencies. Use a single Uvicorn process. For a CPU container from this directory use `docker build -t rsv-worker .` then `docker run --rm --env-file .env -p "$(tailscale ip -4):8000:8000" rsv-worker` on Linux. The base container includes FFmpeg and Deno without ML weights. With a private package proxy, pass `--secret id=ca_bundle,src=/etc/ssl/certs/ca-certificates.crt` to Docker BuildKit to trust the host CA bundle during pip installation.

Check `http://<Dell-IP>:8000/health` from the phone. In RSV enter `http://<Dell-IP>:8000` or `http://dell-hostname:8000`, enter the token without the Bearer prefix, paste a video URL and tap **Start**. Only use HTTP within the encrypted tailnet. DataStore persists connection settings unencrypted in app-private storage. Keep the app open. **Cancel** requests deletion. **Download .rsv** checks SHA-256 and saves in Downloads. Android 8–9 require storage permission.

## Processing options

- The basic installation runs unattended with an FFmpeg speech-band filter and a single unassigned stem. Music and effects can remain. For isolated voices and speaker grouping, stop the worker, activate its venv and install compatible PyTorch and torchaudio builds from pytorch.org for CPU or your NVIDIA driver, then run `python -m pip install demucs "pyannote.audio>=4,<5"`. Accept the [community-1 model conditions](https://huggingface.co/pyannote/speaker-diarization-community-1) and set a read-only Hugging Face token in `HF_TOKEN`. First use downloads weights. Demucs runs when installed. HF_TOKEN enables pyannote and OpenCV matching. An invalid model configuration fails the job.
- `DEVICE=auto` selects CUDA when Torch detects it. Force `cpu` or `cuda` as appropriate. OpenCV samples about four frames per second and associates lower-face motion with speaker turns. Labels identify voice clusters and likely local face tracks. Cuts, offscreen dialogue and overlapping speakers can cause ambiguity. Overlapping turns share the same mixed vocals.
- `OUTPUT_SAMPLE_RATE=44100`, `OUTPUT_CHANNELS=1` (or 2) and `TRIM_SILENCE=0` preserve timing by default. Set trimming to 1 for compact stems that lose timeline alignment.
- The worker serializes jobs. Verified output is a ZIP prefixed by `RSV1\x00` with UTF-8 manifest.json and stems/*.wav. Successful jobs discard intermediates immediately. `JOB_TTL_SECONDS` defaults to 86400 after completion or failure. Expired directories are swept within 30 seconds. Job IDs and replay logs live in memory and are lost on restart. Orphan folders expire by modification time. DELETE /jobs/{id} removes a job immediately.

## Tests

From `worker/` activate the venv, install `python -m pip install httpx` and run `python -m unittest discover -s tests -v`. The service test uses a generated video and real FFmpeg with network and model stages substituted.
