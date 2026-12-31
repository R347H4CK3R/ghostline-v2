[CmdletBinding()]
param([switch]$Install, [switch]$Configure)

$ErrorActionPreference = 'Stop'
$worker = Join-Path $PSScriptRoot 'worker'
$tools = Join-Path $PSScriptRoot 'tools'
$python = Join-Path $worker '.venv\Scripts\python.exe'
$uv = Join-Path $tools 'uv\uv.exe'
$ffmpeg = Join-Path $tools 'ffmpeg\ffmpeg-7.1.1-full_build-shared\bin'
$deno = Join-Path $tools 'deno'
$settings = Join-Path $worker '.env'
$ruleName = 'Ghostline-v2-Tailscale-8000'
$tail = "$env:ProgramFiles\Tailscale\tailscale.exe"

function Invoke-Checked([string]$Program, [string[]]$Arguments) {
    & $Program @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Program failed (exit $LASTEXITCODE). Check the message above." }
}

function Get-VerifiedZip($Url, $Digest, $Folder, $Binary) {
    $target = Join-Path $tools $Folder
    if ((Test-Path $Binary) -and (Test-Path "$target\$Digest.ok")) { return }
    Write-Host "Downloading $Folder..."
    $zip = Join-Path $cache "$Folder.zip"
    Invoke-WebRequest -UseBasicParsing -Uri $Url -OutFile $zip
    if ((Get-FileHash -Algorithm SHA256 $zip).Hash -ne $Digest) {
        throw "The $Folder checksum did not match. Setup stopped."
    }
    Expand-Archive -LiteralPath $zip -DestinationPath $target -Force
    if (!(Test-Path $Binary)) { throw "$Folder was not extracted correctly." }
    New-Item -Path "$target\$Digest.ok" -ItemType File -Force | Out-Null
}

function Install-SignedPackage($Url, $Filename, $Publisher) {
    $file = Join-Path $cache $Filename
    Write-Host "Downloading $Filename..."
    Invoke-WebRequest -UseBasicParsing -Uri $Url -OutFile $file
    $signature = Get-AuthenticodeSignature -FilePath $file
    if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Subject -notmatch $Publisher) {
        throw "Could not verify publisher of $Filename."
    }
    if ($Filename.EndsWith('.msi')) {
        $process = Start-Process "$env:SystemRoot\System32\msiexec.exe" -Verb RunAs -Wait -PassThru -ArgumentList ('/i "' + $file + '" /passive /norestart')
    } else {
        $process = Start-Process $file -Verb RunAs -Wait -PassThru -ArgumentList '/install /passive /norestart'
    }
    if ($process.ExitCode -eq 3010) { throw 'Restart Windows, then open Repair setup from the Start menu.' }
    if ($process.ExitCode -notin @(0,1638)) { throw "$Filename returned $($process.ExitCode)." }
}

function Install-Dependencies([switch]$LocalOnly) {
    $cache = Join-Path $env:TEMP ('RSV-' + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $cache -Force | Out-Null
    try {
        if (!$LocalOnly) {
            Write-Host '[1/5] Checking Windows runtimes and Tailscale...' -ForegroundColor Cyan
            $runtime = Get-ItemProperty 'HKLM:\SOFTWARE\Microsoft\VisualStudio\14.0\VC\Runtimes\x64' -ErrorAction SilentlyContinue
            if (!$runtime.Installed -or $runtime.Minor -lt 40) {
                Install-SignedPackage 'https://aka.ms/vs/17/release/vc_redist.x64.exe' 'vc_redist.x64.exe' 'CN=Microsoft Corporation'
            }
            if (!(Test-Path $tail)) {
                Install-SignedPackage 'https://pkgs.tailscale.com/stable/tailscale-setup-latest-amd64.msi' 'Tailscale.msi' 'CN="?Tailscale Inc'
            }
            if (!(Test-Path $tail)) { throw "Could not find $tail. Restart Windows and use Repair setup." }
        }
        Write-Host '[2/5] Setting up private media tools...' -ForegroundColor Cyan
        Get-VerifiedZip 'https://github.com/astral-sh/uv/releases/download/0.8.22/uv-x86_64-pc-windows-msvc.zip' '5049375aa2a5162f132b2c1cb992e25d42d47d934cab8c174dbe6f60973dcc12' 'uv' $uv
        Get-VerifiedZip 'https://github.com/denoland/deno/releases/download/v2.5.6/deno-x86_64-pc-windows-msvc.zip' '1327356cd63e23d0da7d11d5f5ca6b45902b1b62ee2debd4fbbd0aad2aab9786' 'deno' "$deno\deno.exe"
        Get-VerifiedZip 'https://github.com/GyanD/codexffmpeg/releases/download/7.1.1/ffmpeg-7.1.1-full_build-shared.zip' '9f28727e8b472a04c1d2e520aaa425dca82721b995139b35710091130ea6e699' 'ffmpeg' "$ffmpeg\ffmpeg.exe"
    } finally {
        Remove-Item -LiteralPath $cache -Recurse -Force -ErrorAction SilentlyContinue
    }
    Write-Host '[3/5] Installing Python 3.12 and the voice stack. Large downloads may take several minutes.' -ForegroundColor Cyan
    $env:UV_PYTHON_INSTALL_DIR = Join-Path $tools 'python'
    $env:UV_HTTP_TIMEOUT = '180'
    if (!(Test-Path $python)) {
        Invoke-Checked $uv @('venv','--managed-python','--python','3.12','--seed','.venv')
    }
    Invoke-Checked $python @('-m','pip','install','--timeout','180','--index-url','https://download.pytorch.org/whl/cpu','torch==2.8.0','torchaudio==2.8.0')
    Invoke-Checked $python @('-m','pip','install','--timeout','180','-r','requirements.txt','demucs==4.0.1')
    Invoke-Checked $python @('-m','pip','check')
    $trainer = Join-Path $worker '.trainer\Scripts\python.exe'
    if (!(Test-Path $trainer)) {
        Invoke-Checked $uv @('venv','--managed-python','--python','3.12','--seed','.trainer')
    }
    $channel = 'cpu'
    if (Get-Command nvidia-smi.exe -ErrorAction SilentlyContinue) {
        $driver = (& nvidia-smi.exe --query-gpu=driver_version --format=csv,noheader | Select-Object -First 1)
        if ($driver -and [int]($driver.Split('.')[0]) -ge 572) { $channel = 'cu128' }
    }
    Write-Host "Installing the RVC trainer ($channel)..."
    Invoke-Checked $trainer @('-m','pip','install','--timeout','180','--index-url',"https://download.pytorch.org/whl/$channel",'torch==2.11.0','torchaudio==2.11.0')
    Invoke-Checked $trainer @('-m','pip','install','--timeout','180','-r','rvc-requirements.txt')
    Invoke-Checked $trainer @('-m','pip','check')
    Invoke-Checked $trainer @('prepare_rvc.py')
    Invoke-Checked $python @('bootstrap.py','preflight')
    Invoke-Checked $python @('bootstrap.py','configure')
}

function Get-Setting([string]$Key) {
    foreach ($line in (Get-Content -LiteralPath $settings)) {
        if ($line -match ('^' + $Key + '=(.*)$')) { return $Matches[1].Trim() }
    }
    return ''
}

function Get-TailAddress {
    # Windows PowerShell can turn stderr from a signed-out client into a terminating error.
    try { $addresses = & $tail ip -4 2>$null } catch { return }
    if ($LASTEXITCODE -eq 0) {
        foreach ($address in $addresses) {
            if ($address -match '^100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\.\d+\.\d+$') { return $address }
        }
    }
}

function Connect-Tailnet {
    $address = Get-TailAddress
    if (!$address) {
        Write-Host 'Sign in to Tailscale with the account used on your Android phone.' -ForegroundColor Yellow
        Invoke-Checked $tail @('up','--timeout=5m') | Out-Host
        $address = Get-TailAddress
    }
    if (!$address) { throw 'Connect to Tailscale and reopen the desktop shortcut.' }
    $adapter = Get-NetIPAddress -AddressFamily IPv4 -IPAddress $address | Select-Object -First 1
    if ($adapter.InterfaceAlias -notlike 'Tailscale*') { throw 'The Tailscale network adapter was not found.' }
    if (!(Get-NetFirewallRule -Name $ruleName -ErrorAction SilentlyContinue)) {
        Write-Host 'Allow the Windows prompt to enable port 8000 on Tailscale only.'
        # Only the validated numeric IP is interpolated into this elevated command.
        $command = "New-NetFirewallRule -Name '$ruleName' -DisplayName 'Ghostline v2 (Tailscale)' -Direction Inbound -Action Allow -Protocol TCP -LocalPort 8000 -RemoteAddress 100.64.0.0/10 -InterfaceAlias (Get-NetIPAddress -IPAddress '$address').InterfaceAlias -ErrorAction Stop"
        $admin = Start-Process "$PSHOME\powershell.exe" -ArgumentList ('-NoProfile -NonInteractive -Command "' + $command + '"') -Verb RunAs -Wait -PassThru
        if ($admin.ExitCode -ne 0) { throw 'Windows could not configure the Tailscale firewall rule.' }
    }
    return $address
}

function New-Panel($Title, $Height) {
    $panel = New-Object Windows.Forms.Form
    $panel.Text = $Title
    $panel.StartPosition = 'CenterScreen'
    $panel.FormBorderStyle = 'FixedDialog'
    $panel.MaximizeBox = $false
    $panel.ClientSize = New-Object Drawing.Size(560,$Height)
    $panel.Font = New-Object Drawing.Font('Segoe UI',10)
    $panel.BackColor = [Drawing.Color]::White
    return $panel
}

function Add-Field($Panel, $Kind, $Text, $X, $Y, $Width, $Height) {
    $widget = New-Object ("Windows.Forms." + $Kind)
    $widget.SetBounds($X,$Y,$Width,$Height)
    $widget.Text = $Text
    $Panel.Controls.Add($widget)
    return $widget
}

function Show-ModelSetup {
    $form = New-Panel 'Ghostline v2 | Voice model access' 352
    $heading = Add-Field $form Label 'Authorize speaker recognition' 22 18 520 36
    $heading.Font = New-Object Drawing.Font('Segoe UI Semibold',15)
    $null = Add-Field $form Label 'Sign in to Hugging Face, accept the model agreement and create a read token with access to Community-1.' 24 65 510 48
    $pyannote = Add-Field $form LinkLabel '1. Community-1' 24 118 220 30
    $pyannote.Add_Click({Start-Process 'https://huggingface.co/pyannote/speaker-diarization-community-1'})
    $tokens = Add-Field $form LinkLabel '2. Create token' 280 118 225 30
    $tokens.Add_Click({Start-Process 'https://huggingface.co/settings/tokens'})
    $null = Add-Field $form Label 'Hugging Face read token' 24 158 500 25
    $inputBox = Add-Field $form TextBox '' 24 184 508 30
    $inputBox.UseSystemPasswordChar = $true
    $null = Add-Field $form Label 'This token stays in the local worker .env file. Android gets a separate token. Only clone voices you have permission to use.' 24 226 508 56
    $go = Add-Field $form Button 'Save and prepare models' 304 293 228 38
    $go.DialogResult = 'OK'
    $later = Add-Field $form Button 'Set up later' 24 293 150 38
    $later.DialogResult = 'Cancel'
    $form.AcceptButton = $go
    $form.CancelButton = $later
    try {
        while ($form.ShowDialog() -eq 'OK') {
            if ($inputBox.Text.Trim() -match '^hf_[a-zA-Z0-9]+$') {
                $env:RSV_NEW_TOKEN = $inputBox.Text.Trim()
                try { Invoke-Checked $python @('bootstrap.py','configure') }
                finally { Remove-Item Env:RSV_NEW_TOKEN -ErrorAction SilentlyContinue }
                return $true
            }
            [Windows.Forms.MessageBox]::Show('Paste a valid Hugging Face read token beginning with hf_.') | Out-Null
        }
        return $false
    } finally { $form.Dispose() }
}

function Show-Connection($BaseUrl, $ApiToken, $ModelsReady) {
    $form = New-Panel 'Ghostline v2 | Android connection' 404
    $heading = Add-Field $form Label 'Worker online' 23 20 510 42
    $heading.Font = New-Object Drawing.Font('Segoe UI Semibold',17)
    $heading.ForeColor = [Drawing.Color]::FromArgb(0,105,83)
    $null = Add-Field $form Label 'Connect Android to the same tailnet. Enter these values in RVC Trainer.' 24 68 520 38
    $null = Add-Field $form Label 'Worker base URL' 24 112 500 24
    $urlBox = Add-Field $form TextBox $BaseUrl 24 139 396 30
    $urlBox.ReadOnly = $true
    $copyUrl = Add-Field $form Button 'Copy URL' 430 135 106 34
    $copyUrl.Add_Click({[Windows.Forms.Clipboard]::SetText($urlBox.Text)})
    $null = Add-Field $form Label 'Bearer token (paste the value only)' 24 185 500 25
    $tokenBox = Add-Field $form TextBox $ApiToken 24 212 396 30
    $tokenBox.ReadOnly = $true
    $tokenBox.UseSystemPasswordChar = $true
    $copyKey = Add-Field $form Button 'Copy token' 430 208 106 34
    $copyKey.Add_Click({[Windows.Forms.Clipboard]::SetText($tokenBox.Text)})
    $show = Add-Field $form CheckBox 'Show token' 24 249 220 30
    $show.Add_CheckedChanged({$tokenBox.UseSystemPasswordChar = !$show.Checked})
    $message = 'Keep the worker console open. Press Ctrl+C there to stop. Use the desktop shortcut to start again or see these details.'
    if (!$ModelsReady) {
        $message = 'Voice models still need setup. Use Configure models in the Start menu before processing a video. Restart the worker after changing the token.'
    }
    $null = Add-Field $form Label $message 24 292 508 58
    $close = Add-Field $form Button 'Done' 420 354 114 34
    $close.DialogResult = 'OK'
    $form.AcceptButton = $close
    try { $form.ShowDialog() | Out-Null } finally { $form.Dispose() }
}

function Test-WorkerHealth($Url) {
    try {
        $request = [Net.HttpWebRequest]::Create("$Url/health")
        $request.Proxy = $null
        $request.AllowAutoRedirect = $false
        $request.Timeout = 1500
        $response = $request.GetResponse()
        try {
            $reader = New-Object IO.StreamReader($response.GetResponseStream())
            try { return (($reader.ReadToEnd() | ConvertFrom-Json).status -eq 'ok') }
            finally { $reader.Dispose() }
        } finally { $response.Dispose() }
    } catch { return $false }
}

function Start-PrivateWorker($Address) {
    $url = "http://${Address}:8000"
    $pidPath = Join-Path $tools 'worker.pid'
    if (Test-WorkerHealth $url) {
        $owner = Get-NetTCPConnection -LocalAddress $Address -LocalPort 8000 -State Listen -ErrorAction SilentlyContinue
        if (!(Test-Path $pidPath) -or [string]$owner.OwningProcess -ne (Get-Content $pidPath -Raw).Trim()) {
            throw 'Another server is using port 8000. Close it and reopen the shortcut.'
        }
        return
    }
    $process = Start-Process $python -ArgumentList @('bootstrap.py','serve',$Address) -WorkingDirectory $worker -PassThru
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Milliseconds 500
        if ($process.HasExited) { throw 'Worker startup failed. Check port 8000 or run Repair setup.' }
        if (Test-WorkerHealth $url) {
            $listener = Get-NetTCPConnection -LocalAddress $Address -LocalPort 8000 -State Listen
            Set-Content -Path $pidPath -Value $listener.OwningProcess
            return
        }
    }
    throw 'Worker health check timed out. Check the worker console.'
}

function Start-Rsv {
    if (![Environment]::Is64BitProcess -or $env:PROCESSOR_ARCHITECTURE -ne 'AMD64') {
        throw 'Ghostline v2 setup requires x64 Windows and 64-bit Windows PowerShell.'
    }
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing
    [Windows.Forms.Application]::EnableVisualStyles()
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    $ProgressPreference = 'SilentlyContinue'
    Set-Location -LiteralPath $worker
    $env:PATH = "$ffmpeg;$deno;$env:PATH"
    $env:PIP_NO_CACHE_DIR = '1'
    $env:PYTHONUTF8 = '1'
    $env:PYTHONNOUSERSITE = '1'
    $env:PYANNOTE_METRICS_ENABLED = '0'
    $env:HF_HUB_DISABLE_TELEMETRY = '1'
    $Host.UI.RawUI.WindowTitle = 'Ghostline v2 | Setup and connection'
    $marker = Join-Path $tools 'models.ready'
    if ($Install) { Start-Transcript -Path (Join-Path $PSScriptRoot 'setup.log') -Force | Out-Null }
    if ($Install -or !(Test-Path $python) -or !(Test-Path $settings)) {
        Install-Dependencies
    }
    if ($Install) { Stop-Transcript | Out-Null }
    Write-Host '[4/5] Connecting to the private Tailscale network...' -ForegroundColor Cyan
    $address = Connect-Tailnet
    $url = "http://${address}:8000"
    $ready = (Test-Path $marker) -and (Get-Setting 'HF_TOKEN')
    $running = Test-WorkerHealth $url
    if ($Configure -and $running) {
        throw 'Press Ctrl+C in the worker console before changing the model token.'
    }
    if (!$running -and ($Configure -or !$ready)) {
        if (Show-ModelSetup) {
            $ready = $false
            Remove-Item -LiteralPath $marker -ErrorAction SilentlyContinue
            & $python bootstrap.py models
            if ($LASTEXITCODE -eq 0) {
                Set-Content -Path $marker -Value 'ready'
                $ready = $true
            } else {
                [Windows.Forms.MessageBox]::Show('Model preparation failed. Check the Community-1 model agreement, token permissions and network access. Use Configure models to retry after stopping the worker.') | Out-Null
            }
        }
    }
    Write-Host '[5/5] Starting the worker and checking its connection...' -ForegroundColor Cyan
    $api = Get-Setting 'API_TOKEN'
    if (!$api) { throw 'Missing API token. Use Repair setup.' }
    Start-PrivateWorker $address
    Show-Connection $url $api $ready
}

if ($MyInvocation.InvocationName -ne '.') {
    try { Start-Rsv }
    catch {
        Write-Host "Setup stopped. $($_.Exception.Message)" -ForegroundColor Red
        Write-Host 'Use Repair setup in the Start menu to retry. Your saved voices are preserved.'
        Read-Host 'Press Enter to close' | Out-Null
        exit 1
    }
}
