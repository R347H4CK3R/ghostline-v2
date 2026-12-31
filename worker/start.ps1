$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot
if (!(Test-Path .venv)) {
    python -m venv .venv
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
}
& .\.venv\Scripts\python.exe -m pip install -r requirements.txt
if ($LASTEXITCODE) { exit $LASTEXITCODE }
if (!(Test-Path .trainer)) {
    python -m venv .trainer
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
}
& .\.trainer\Scripts\python.exe -m pip install -r rvc-requirements.txt
if ($LASTEXITCODE) { exit $LASTEXITCODE }
& .\.trainer\Scripts\python.exe prepare_rvc.py
if ($LASTEXITCODE) { exit $LASTEXITCODE }
& .\.venv\Scripts\python.exe -m uvicorn main:app --host 0.0.0.0 --port 8000
