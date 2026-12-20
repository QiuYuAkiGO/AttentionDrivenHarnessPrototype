param([string]$VrliteRoot = "$PSScriptRoot\..\..\..\vrlite")
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path "$VrliteRoot\tools\ai-agent-demo").Path
$build = New-Item -ItemType Directory -Force -Path "$PSScriptRoot\..\..\target\body-actor"
# Keep the sibling checkout and the default demo Actor unchanged.
foreach ($name in 'go.mod','go.sum','datagram.go','pose.go','quic.go','state.go','transport.go','trust.go') {
    Copy-Item -LiteralPath (Join-Path $source $name) -Destination $build.FullName
}
Copy-Item -Path "$PSScriptRoot\actor\*.go" -Destination $build.FullName
$oldCgo = $env:CGO_ENABLED
try {
    $env:CGO_ENABLED = '0'
    go -C $build.FullName test -mod=readonly .
    if ($LASTEXITCODE) { throw 'Body Actor tests failed' }
    go -C $build.FullName build -mod=readonly -o ../vrlite-body.exe .
    if ($LASTEXITCODE) { throw 'Body Actor build failed' }
} finally {
    $env:CGO_ENABLED = $oldCgo
}
