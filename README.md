# RSV Voice Cloner

A two-screen Android client for a private, single-process FastAPI worker. The Dell handles all media and inference. Clone only voices you own or have explicit permission to use. Each downloaded RSV contains private recordings and reusable voice conditioning data. Keep it private and identify generated speech as synthetic.

## Windows installer for the Dell

For Windows 10 or 11 on x64, run **RSV-Dell-Setup.exe** once and keep the setup console open. This unsigned online installer uses the CPU and needs internet, several GB of free space and administrator approval for missing system components and a Tailscale-only firewall rule. Files go into `%LOCALAPPDATA%\RSVVoice`. It creates a separate installation from manual checkouts. Stop any existing worker on port 8000 first.

1. Sign in to Tailscale on the Dell and Android with access to the same tailnet. Setup checks for the Microsoft Visual C++ runtime and Tailscale, downloads hash-checked private copies of uv, FFmpeg with shared libraries and Deno, and installs Python 3.12, Demucs and the worker dependencies. Approve the Windows prompts for these components.
2. Use the setup window to accept both Hugging Face model agreements and provide a read token for those models. Model preparation needs another download. If you select **Set up later**, the server can start but voice jobs will need model setup. Stop the worker with Ctrl+C and open **Configure models** in the Start menu.
3. After the health check, use **Copy URL** and **Copy token** or **Show token** in the Android connection window. Enter the URL and the generated bearer token in the Android app. Keep your Hugging Face token on the Dell. Tokens are stored in plain text in `%LOCALAPPDATA%\RSVVoice\worker\.env`. Protect this file and clear the clipboard after transferring the bearer token.
4. Leave the worker console open. The desktop shortcut **RSV Voice Worker** starts it again or shows the current connection details. There is no background startup task. Use **Repair setup** after stopping the worker to retry downloads without replacing saved voices or credentials.

This build listens only on the Tailscale IPv4 address. An online health check verifies the local server. The phone still needs tailnet policy access to TCP 8000. Verified profiles persist under `%LOCALAPPDATA%\RSVVoice\worker\voices`. Uninstall from Windows Settings after stopping the worker. Uninstall leaves saved voices, jobs, system packages and caches intact. To remove the narrow firewall exception separately, use elevated PowerShell `Remove-NetFirewallRule -Name RSV-Voice-Tailscale-8000`.

To build the installer locally install NSIS 3 and run `makensis windows/installer.nsi` from the project root. The manual **Build Windows worker installer** GitHub workflow also checks packaged dependencies on a Windows runner. The Android build is separate.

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

Accept the gated model conditions for [Pocket TTS](https://huggingface.co/kyutai/pocket-tts) and [pyannote Community-1](https://huggingface.co/pyannote/speaker-diarization-community-1). Put a read token with access to both in `HF_TOKEN` on the Dell. Keep it separate from the app's API token. First use downloads model weights. If processing one known speaker, `SINGLE_SPEAKER=1` skips pyannote and requires only Pocket TTS access. Never use this setting for mixed speakers.

The worker pins Torch and torchaudio 2.8 with TorchCodec 0.7. Use FFmpeg 7 with shared libraries on PATH. To select a specific Torch build, create and activate `.venv` first, then install `python -m pip install torch==2.8.0 torchaudio==2.8.0 --index-url https://download.pytorch.org/whl/cpu` (replace `cpu` with `cu128` for supported NVIDIA drivers).

Run `./start.sh` (Linux) or `.\start.ps1` (Windows PowerShell). Both create a venv and install dependencies. Use a single Uvicorn process. For a CPU container from this directory use `docker build -t rsv-worker .` then `docker run --rm --env-file .env -v rsv-voices:/worker/voices -p "$(tailscale ip -4):8000:8000" rsv-worker` on Linux. The base container includes FFmpeg and Deno without ML weights. With a private package proxy, pass `--secret id=ca_bundle,src=/etc/ssl/certs/ca-certificates.crt` to Docker BuildKit to trust the host CA bundle during pip installation.

Check `http://<Dell-IP>:8000/health` from the phone. In RSV enter `http://<Dell-IP>:8000` or `http://dell-hostname:8000`, enter the token without the Bearer prefix, paste a video URL and tap **Start**. Only use HTTP within the encrypted tailnet. DataStore persists connection settings unencrypted in app-private storage. Keep the app open. **Cancel** requests deletion of the current job.

## Verify and save each voice

1. When **Review voices** appears in the status screen, tap **Play sample**. The phone plays up to ten seconds of the original reference in memory. The sample is the recording used for conditioning, so you can confirm the speaker before saving.
2. Edit the suggested name (Voice 1, Voice 2, etc.). The worker does not infer a person's identity. Tap **Verify & Save** to approve and permanently save that speaker on the Dell, or **Skip** to exclude them. Each decision is final for that job.
3. Once every speaker has a decision, download any individual named profile or the combined **Download .rsv**. The app checks SHA-256 before publishing to Downloads. Android 8–9 require storage permission. Skipping everyone produces no file.

Only confirmed profiles enter `worker/voices/`. Each has a unique ID, so duplicate names never overwrite a voice. The manifest keeps the stable speaker key in `name` and your label in `display_name`. The temporary candidate archive and preview audio are private to the pending job. Review expires after `JOB_TTL_SECONDS` of inactivity since the last decision. Cancelling a job, restarting the worker, or job expiry leaves already saved voices intact. Back up this directory and remove unwanted saved RSV files there. Docker users should keep the named volume in the command above.

The authenticated `GET /voices` endpoint returns saved names, speaker keys and voice IDs. Use `GET /voices/{voice_id}/rsv` to retrieve one profile or `POST /voices/{voice_id}/speak` with `{"text":"New words"}` to use it after job expiry. During review the client receives `review` and `reviewed` events over the same SSE stream. The preview endpoint `GET /jobs/{id}/voices/{speaker}/preview` returns mono 24 kHz signed PCM16 little-endian samples. Submit `{"verified":true,"name":"My guest"}` or `{"verified":false}` to `POST /jobs/{id}/voices/{speaker}/review`.

## Speak new text

The status log shows the job ID and speaker IDs. The completed event and `GET /jobs/{id}` also list `speakers`. Choose one of those exact IDs. This example assumes the shell variables DELL, JOB and API_TOKEN are set. Omit the Authorization header if authentication is disabled.

```sh
curl --fail-with-body "http://$DELL:8000/jobs/$JOB/speak" \
  -H "Authorization: Bearer $API_TOKEN" -H 'Content-Type: application/json' \
  --data '{"speaker":"voice_1","text":"This is synthetic speech from my private voice profile."}' \
  --output synthetic.wav
```

The endpoint generates English PCM WAV on the Dell for a completed job until it expires. Requests are serialized with processing, limited to 2,000 characters and split on word boundaries. After expiry, use a saved archive on the Dell from the activated worker venv with `python -m pipeline.voice /path/to/output.rsv voice_1 "New words" synthetic.wav`. Use only trusted archives. Model access or cached weights are still required. The client only downloads RSV files.

## Processing options

- For vocal isolation, activate the worker venv and install `python -m pip install demucs`. Without Demucs, FFmpeg filters the speech band. Background sounds can affect the profile. The worker encodes up to 10 seconds of normalized, silence-trimmed audio per speaker as Pocket TTS English conditioning state, using a shared model. Insufficient speech, clipping, silence or unavailable cloning weights fail the job. No per-speaker model training occurs.
- The design follows [Ghostline's reference validation](https://github.com/R347H4CK3R/Ghostline/blob/main/docs/PRIVATE-VOICE-SYNC.md) and [complete-word generation](https://github.com/R347H4CK3R/Ghostline/blob/main/docs/CHARACTER-TEST-KIT.md). This is an independent Python implementation. The profiles are specific to Pocket TTS 4.0.1 and cannot be imported as Ghostline F5 packs. No private voices are bundled.
- `DEVICE=auto` selects CUDA when Torch detects it for separation and diarization. Pocket TTS runs on CPU. Force `cpu` or `cuda` as appropriate. OpenCV samples about four frames per second and associates lower-face motion with speaker turns. Labels identify voice clusters and likely local face tracks. Cuts, offscreen dialogue and overlapping speakers can cause ambiguity. Detected overlap is excluded from both stems to reduce cross-talk in the profiles.
- `OUTPUT_SAMPLE_RATE=44100`, `OUTPUT_CHANNELS=1` (or 2) and `TRIM_SILENCE=0` preserve timing by default. Set trimming to 1 for compact stems that lose timeline alignment.
- The worker serializes model processing. Waiting for a review leaves the processing slot available. Verified output is a ZIP prefixed by `RSV1\x00` with UTF-8 manifest.json plus `stems/*.wav` and `profiles/*.safetensors`. The manifest records the engine ID and SHA-256 for each profile. Successful jobs discard intermediates immediately. `JOB_TTL_SECONDS` defaults to 86400 after completion or failure. Expired directories are swept within 30 seconds. Job IDs and replay logs live in memory and are lost on restart. Orphan folders expire by modification time. DELETE /jobs/{id} removes a job immediately.

## Tests

From `worker/` activate the venv, install `python -m pip install httpx` and run `python -m unittest discover -s tests -v`. The service test uses a generated video and real FFmpeg with network and model stages substituted.
