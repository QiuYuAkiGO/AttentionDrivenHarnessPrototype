# Replay only the self pose echoes of a private, ephemeral, loopback room.
param(
    [Parameter(Mandatory)][string[]]$MotionJson,
    [Parameter(Mandatory)][string]$KimiDir,
    [string]$VrliteRoot = "$PSScriptRoot\..\..\..\vrlite",
    [string]$Godot = 'godot',
    [string]$Destination = "$PSScriptRoot\..\..\target\kimi-$([guid]::NewGuid())"
)
$ErrorActionPreference = 'Stop'
$server = (Resolve-Path "$VrliteRoot\server\bin\vrlite-server.exe").Path
$actor = (Resolve-Path "$PSScriptRoot\..\..\target\vrlite-body.exe").Path
$client = & "$PSScriptRoot\prepare-client.ps1" -VrliteRoot $VrliteRoot -Destination $Destination -KimiDir $KimiDir
$work = (New-Item -ItemType Directory -Path "$PSScriptRoot\..\..\target\vr-test-$([guid]::NewGuid())").FullName
$start = [System.Diagnostics.ProcessStartInfo]::new($server)
$start.UseShellExecute = $false
$start.CreateNoWindow = $true
$start.RedirectStandardInput = $true
$start.RedirectStandardOutput = $true
$start.RedirectStandardError = $true
$start.Arguments = '--stdio --data-dir "' + $work + '\server"'
$room = [System.Diagnostics.Process]::Start($start)
$captures = @()
try {
    $null = $room.StandardError.BaseStream.CopyToAsync([IO.Stream]::Null)
    $line = $room.StandardOutput.ReadLineAsync()
    if (!$line.Wait(10000)) { throw 'VRlite startup timed out' }
    $ready = $line.Result | ConvertFrom-Json
    if ($ready.event -ne 'ready' -or $ready.address -ne '127.0.0.1' -or
        $ready.invite -notlike 'vrlite://127.0.0.1:*') { throw 'Expected a loopback room' }
    foreach ($path in $MotionJson) {
        $clip = Get-Content -LiteralPath $path -Raw | ConvertFrom-Json
        $frames = @($clip.frames | Select-Object root_mm,yaw_rad,trackers_mm,rotations_xyzw)
        $capture = Join-Path $work "take-$($captures.Count).bin"
        $request = @{invite = $ready.invite; frames = $frames} | ConvertTo-Json -Depth 8 -Compress
        $response = $request | & $actor --identity-dir "$work\actor" --echo-file $capture
        if ($LASTEXITCODE) { throw 'The VRlite Actor test failed. Rebuild with build-actor.ps1.' }
        $report = $response | ConvertFrom-Json
        if (!$report.final_echo -or !$report.left -or $report.matched -lt $frames.Count / 2) {
            throw 'Incomplete pose replay'
        }
        Write-Output $response
        $captures += $capture
    }
} finally {
    if (!$room.HasExited) {
        $room.StandardInput.Close()
        if (!$room.WaitForExit(5000)) { $room.Kill() }
    }
    $room.Dispose()
}
Write-Output "Client $client"
$log = Join-Path $work 'replay.log'
$arguments = @('--headless', '--path', $client, '--log-file', $log, '--script', 'res://scripts/tests/check_kimi.gd', '--') + $captures
$proc = Start-Process -FilePath $Godot -ArgumentList ($arguments | ForEach-Object { '"' + $_ + '"' }) -WindowStyle Hidden -PassThru
if (!$proc.WaitForExit(90000)) { $proc.Kill(); throw 'Godot playback timed out' }
Get-Content -LiteralPath $log
if ($proc.ExitCode -or !(Select-String -Path $log -Pattern '^KIMI_OK ' -Quiet)) { throw 'Godot playback failed' }
foreach ($capture in $captures) {
    Copy-Item -LiteralPath $capture -Destination "$client\kimi"
}
Copy-Item -LiteralPath "$PSScriptRoot\godot\Play-Kimi.cmd" -Destination $client
