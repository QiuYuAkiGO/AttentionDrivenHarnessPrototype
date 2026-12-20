# Use -Replay to rebuild a recorded yard with no room and no model calls.
param(
    [Parameter(Mandatory)][string]$Model,
    [string]$Replay,
    [string]$OutDir = "$PSScriptRoot\..\..\runs\neon-yard-$([guid]::NewGuid())",
    [string]$Agy,
    [ValidateRange(1,12)][int]$Turns = 10,
    [string]$VrliteRoot = "$PSScriptRoot\..\..\..\vrlite",
    [string]$Python = "$PSScriptRoot\..\..\.vrlite\venv\Scripts\python.exe",
    [string]$Blender = "$PSScriptRoot\..\..\..\MistyDigitalBody\.tools\blender-5.2.2-windows-x64\blender.exe",
    [string]$Godot = 'godot',
    [switch]$Render,
    [string]$GpuConfig = "$PSScriptRoot\..\..\..\MistyDigitalBody\tools\blender\configure_cycles_gpu.py",
    [string]$FFmpeg = 'ffmpeg'
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$source = (Resolve-Path -LiteralPath $Model).Path
$server = Join-Path $VrliteRoot 'server\bin\vrlite-server.exe'
$profile = (Get-FileHash -LiteralPath $source).Hash
if (Test-Path -LiteralPath $OutDir) { throw 'Use a new -OutDir for each experiment' }
$session = (New-Item -ItemType Directory -Path $OutDir).FullName
$review = Join-Path $session 'review'
if ($Replay) {
    $record = (Resolve-Path -LiteralPath $Replay).Path
} else {
    $record = Join-Path $session 'record'
    if (!$Agy) {
        $cmd = Get-Command agy.exe -ErrorAction SilentlyContinue
        if ($cmd) { $Agy = $cmd.Source }
        else {
            $installs = @(Get-ChildItem "$env:LOCALAPPDATA\Packages\OpenAI.Codex_*\LocalCache\Local\agy\bin\agy.exe" -File)
            if ($installs.Count -ne 1) { throw 'Specify -Agy with the Antigravity CLI path' }
            $Agy = $installs[0].FullName
        }
    }
    & $Python -B -X utf8 "$PSScriptRoot\yard.py" --agy $Agy --server $server --actor "$root\target\vrlite-body.exe" --out $record --turns $Turns
    if ($LASTEXITCODE) { throw 'Neon session failed. Inspect the last saved receipt in record/session.json.' }
}
$pre = @('--factory-startup','--disable-autoexec','-b')
$post = @('--python-exit-code','1','-P')
& $Blender @pre $source @post "$PSScriptRoot\kimi_yard.py" -- $record $review
if ($LASTEXITCODE -or $profile -ne (Get-FileHash -LiteralPath $source).Hash) { throw 'Bake failed or model changed' }
$blend = Join-Path $review 'Neon-Kimi.blend'
& $Blender @pre $blend @post "$PSScriptRoot\kimi_glb.py" -- $review
if ($LASTEXITCODE) { throw 'GLB export failed' }
$client = & "$PSScriptRoot\prepare-client.ps1" -VrliteRoot $VrliteRoot -KimiDir $review -Destination "$session\client"
$echoes = "$client\kimi\take-0.bin"
Copy-Item -LiteralPath "$record\echo.bin" -Destination $echoes
$log = "$session\godot-test.log"
$arguments = @('--headless','--path',$client,'--log-file',$log,'--script','res://scripts/tests/check_kimi.gd','--',$echoes)
$proc = Start-Process -FilePath $Godot -ArgumentList ($arguments | ForEach-Object { '"' + $_ + '"' }) -WindowStyle Hidden -PassThru
if (!$proc.WaitForExit(90000)) { $proc.Kill(); throw 'Godot replay timed out' }
Get-Content -LiteralPath $log
if ($proc.ExitCode -or !(Select-String -Path $log -Pattern '^KIMI_OK ' -Quiet)) { throw 'Kimi replay failed' }
Copy-Item -LiteralPath "$PSScriptRoot\godot\Play-Kimi.cmd" -Destination $client
Write-Output "Open $client\Play-Kimi.cmd"
if ($Render) {
    & $Blender @pre $blend @post $GpuConfig -o "$review\frames\####" -a
    if ($LASTEXITCODE) { throw 'Render failed' }
    & $Python -B "$PSScriptRoot\yard_video.py" $review --ffmpeg $FFmpeg
    if ($LASTEXITCODE) { throw 'Video encode failed' }
}
