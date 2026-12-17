param([string]$VrliteRoot = "$PSScriptRoot\..\..\vrlite")
$ErrorActionPreference = 'Stop'
$server = (Resolve-Path "$VrliteRoot\server\bin\vrlite-server.exe").Path
$actor = (Resolve-Path "$VrliteRoot\tools\ai-agent-demo\bin\vrlite-actor.exe").Path
$jar = (Resolve-Path "$PSScriptRoot\..\target\attention-harness.jar").Path
$data = Join-Path $PSScriptRoot "..\target\vr-test-$([guid]::NewGuid())"
$start = [System.Diagnostics.ProcessStartInfo]::new($server)
$start.UseShellExecute = $false
$start.RedirectStandardInput = $true
$start.RedirectStandardOutput = $true
$start.Arguments = '--stdio --data-dir "' + $data + '\server"'
$room = [System.Diagnostics.Process]::Start($start)
try {
    $line = $room.StandardOutput.ReadLineAsync()
    if (!$line.Wait(10000)) { throw 'VRlite startup timed out' }
    $ready = $line.Result | ConvertFrom-Json
    if ($ready.event -ne 'ready' -or $ready.address -ne '127.0.0.1' -or
        $ready.invite -notlike 'vrlite://127.0.0.1:*') { throw 'Expected a loopback room' }
    $ready.invite | java -jar $jar vrlite --actor $actor --identity-dir "$data\actor" --chat 'Harness loopback test' --grab box-1
    if ($LASTEXITCODE) { throw 'VRlite Actor verification failed' }
} finally {
    if (!$room.HasExited) {
        $room.StandardInput.Close()
        if (!$room.WaitForExit(5000)) { $room.Kill() }
    }
    $room.Dispose()
}
