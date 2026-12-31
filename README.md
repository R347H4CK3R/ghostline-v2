# Ghostline v2

Review voices on Android and train one RVC v2 model per approved speaker on a private Windows worker. Use only recordings and voices you own or have explicit permission to use. Keep the models private and disclose synthetic or converted speech.

## Install on a Dell

Run **Ghostline-v2-Setup.exe** on Windows 10 or 11 x64. This unsigned online installer needs internet and several GB for the tools, models and working data. Leave the console open. Approve Windows prompts for missing system components and a firewall rule allowing TCP 8000 on Tailscale. The worker binds only to the Dell's Tailscale IPv4 address.

1. Connect the Dell and phone to the same tailnet. Your Tailscale policy must allow the phone to reach port 8000.
2. Setup downloads the public [Reverb segmentation and CAM++ speaker embedding models](https://github.com/k2-fsa/sherpa-onnx/releases) for local speaker detection. No Hugging Face token is required. If the download fails, open **Repair setup** from the Start menu.
3. After the health check, enter the displayed **Worker base URL** and **Bearer token** in the Android app. Paste the generated token without the Bearer prefix. This is separate from Hugging Face access. The desktop shortcut starts the worker or shows its current connection details. Keep the worker console open. There is no background startup task.
4. On Android paste a permitted YouTube video link and tap **Start**. Read the live logs, play each sample, edit its name, then select **Verify for training** or **Skip**. Training starts after all decisions. Wait for completion, then download the named RVC ZIP for each successful voice.

Android remembers the job ID. Use the Back gesture or switch apps while the Dell works. The log stream pauses when the app is hidden. Reopen with Tailscale connected to resume from the last event or replay the job after Android closes the process. Keep the Dell awake and the worker running because restarting it clears the live job. **Cancel** requests deletion of the active job. **Job summary** shows passes completed and overall progress. **Full log** shows raw output. Copy Logs copies the selected view (most recent 350,000 characters).
Each ZIP contains exactly one inference checkpoint (.pth) and its matching FAISS retrieval index (.index). Import them together in an RVC-compatible voice conversion application. RVC converts source speech. There is no text-to-speech engine or audio export. Temporary audio and checkpoints are cleaned up on completion or cancellation. A job's review queue expires after JOB_TTL_SECONDS of inactivity. Temporary folders left by an interruption are swept by age on startup. Saved packages survive job expiry and restart.

The installer places files in `%LOCALAPPDATA%\GhostlineV2`. Under `worker`, protect the plaintext credentials in `.env` and keep the `voices` folder private. Clear the clipboard after transferring a token. **Repair setup** retries downloads and retains the credentials and finished packages. Uninstall through Windows Settings after stopping the worker. Uninstall leaves jobs, saved packages, shared runtimes and caches. To remove the narrow firewall exception separately, use elevated PowerShell `Remove-NetFirewallRule -Name Ghostline-v2-Tailscale-8000`.

## Training

Demucs separates vocals where available, with a speech-band FFmpeg fallback. Reverb and CAM++ group speakers locally via sherpa-onnx. OpenCV associates local face tracks using mouth movement. Overlapping speech is excluded where detected. Check the reference samples carefully. Poor separation, misidentified speakers, music and limited speech can lower quality. Use several minutes of clean speech per speaker. Very short tracks may fail.

Training uses the [Applio](https://github.com/IAHispano/Applio/tree/62862ca7f0b4e29333058b73ac9d30c644e26899) backend and its pretrained weights. See its [license](https://github.com/IAHispano/Applio/blob/62862ca7f0b4e29333058b73ac9d30c644e26899/LICENSE) and [terms](https://github.com/IAHispano/Applio/blob/62862ca7f0b4e29333058b73ac9d30c644e26899/TERMS_OF_USE.md). The installer verifies pinned SHA-256 digests before using these downloads. Training uses RMVPE, ContentVec, a 40 kHz HiFi-GAN generator and discriminator, then verifies the inference weights and nonempty 768-dimensional FAISS index. Only verified packages are published. The two Python environments keep the trainer independent of speaker recognition.

Training adapts to the number of clips per voice. The default aims for about 2,000 optimizer steps, with a minimum of 25 epochs and a maximum of RVC_EPOCHS (100 by default). Short samples can still use all 100 epochs. Longer samples finish in fewer passes, which can affect voice quality. Set RVC_TARGET_STEPS=0 to use exactly RVC_EPOCHS for every voice. The app reports completed epochs within each voice’s share of overall progress.

Edit `worker/.env` and restart to change RVC_TARGET_STEPS, RVC_EPOCHS, DEVICE (auto, cpu or cuda), JOB_TTL_SECONDS or API_TOKEN. On Windows the installer selects CUDA 12.8 for training on recent NVIDIA drivers and CPU elsewhere. Source preparation uses CPU wheels. Try DEVICE=cpu if the GPU runs out of memory. CPU training can take many hours. SINGLE_SPEAKER=1 skips diarization and requires one authorized speaker only. The default is multi-speaker review. For the optional alternative Community-1 hook, install pyannote.audio 4.x with matching TorchCodec in the worker venv, accept its upstream model terms and set DIARIZER=pyannote and HF_TOKEN.

## Build

- Android uses JDK 17, Android SDK 36 and build tools 35.0.0. Set ANDROID_HOME then run `chmod +x gradlew && ./gradlew assembleDebug`. The APK is in app/build/outputs/apk/debug. Push to main or run **Build debug APK** in Actions and download the **app-debug-apk** artifact. Debug signing keys may differ across machines.
- For Windows install NSIS 3 and run `makensis windows/installer.nsi` at the repo root, or dispatch **Build Windows worker installer** in Actions. The second workflow checks the packaged worker without connecting a real tailnet or submitting tokens.
- For manual setup use Python 3.12, FFmpeg 7 with shared libraries, ffprobe and Deno. From worker copy .env.example to .env, set API_TOKEN, then start with ./start.sh or .\\start.ps1. Manual launch binds all interfaces. Restrict the host firewall to Tailscale only. Check `tailscale ip -4` and open `http://<Dell-IP>:8000/health` on the phone.
- From worker run `docker build -t ghostline .` and `docker run --rm --env-file .env -v ghostline-voices:/worker/voices -p "$(tailscale ip -4):8000:8000" ghostline` on Linux. BuildKit accepts an optional ca_bundle secret for trusted corporate proxies.
- Run `python -m unittest discover -s tests -v` from worker after installing the worker dependencies and httpx. Tests substitute network and heavy inference stages. Bootstrap tests are in windows/test_bootstrap.py.

## Private API

Use Authorization Bearer on every endpoint except GET /health. POST /jobs accepts a JSON url. GET /jobs/{id}/events streams SSE with Last-Event-ID support. GET /jobs/{id} returns a snapshot. GET /jobs/{id}/voices/{speaker}/preview returns short mono PCM16 at 24 kHz for in-memory playback. POST /jobs/{id}/voices/{speaker}/review accepts `{"verified":true,"name":"Guest"}` or `{"verified":false}`. GET /voices lists saved IDs and labels. GET /voices/{voice_id}/rvc returns the ZIP. DELETE /jobs/{id} cancels the job and removes its workspace.
