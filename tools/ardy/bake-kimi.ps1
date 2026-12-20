# PowerShell 7. Bake local Kimi LC04 takes, then export the active action for VRlite.
param(
    [Parameter(Mandatory)][string]$Model,
    [Parameter(Mandatory)][string[]]$MotionJson,
    [string[]]$Gesture,
    [string]$Blender = "$PSScriptRoot\..\..\..\MistyDigitalBody\.tools\blender-5.2.2-windows-x64\blender.exe",
    [string]$OutDir = "$PSScriptRoot\..\..\runs\kimi-$([guid]::NewGuid())",
    [switch]$Render,
    [string]$GpuConfig = "$PSScriptRoot\..\..\..\MistyDigitalBody\tools\blender\configure_cycles_gpu.py",
    [string]$FFmpeg = 'ffmpeg'
)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path -LiteralPath $Model).Path
$clips = @($MotionJson | ForEach-Object { (Resolve-Path -LiteralPath $_).Path })
if (!$clips.Count -or ($Gesture -and $Gesture.Count -ne $clips.Count)) {
    throw 'Provide one gesture per motion.json, or omit -Gesture'
}
if (Test-Path -LiteralPath $OutDir) { throw 'Choose a new -OutDir for each bake' }
if ($Render) {
    $GpuConfig = (Resolve-Path -LiteralPath $GpuConfig).Path
    $FFmpeg = (Get-Command $FFmpeg -CommandType Application).Source
}
$directory = (New-Item -ItemType Directory -Path $OutDir).FullName
$blend = Join-Path $directory 'Kimi-ARDY.blend'
$original = (Get-FileHash -LiteralPath $source).Hash
$pre = @('--factory-startup', '--disable-autoexec', '-b')
$post = @('--python-exit-code', '1', '-P')
$params = @('--out', $blend)
if ($Gesture) { $params += @('--gestures', ($Gesture -join ',')) }
# Separate background processes. Reopen the saved take for the GLB export.
& $Blender @pre $source @post "$PSScriptRoot\kimi.py" -- @params @clips
if ($LASTEXITCODE -or !(Test-Path -LiteralPath $blend)) { throw 'Kimi bake failed' }
if ((Get-FileHash -LiteralPath $source).Hash -ne $original) { throw 'Source changed during bake' }
& $Blender @pre $blend @post "$PSScriptRoot\kimi_glb.py" -- $directory
if ($LASTEXITCODE -or !(Test-Path -LiteralPath "$directory\kimi.glb")) { throw 'Kimi export failed' }
if ($Render) {
    & $Blender @pre $blend @post $GpuConfig --python-expr "import bpy; bpy.context.scene.cycles.denoiser='OPTIX'" -o "$directory\frames\####" -a
    if ($LASTEXITCODE) { throw 'Kimi render failed' }
    & $FFmpeg -hide_banner -loglevel error -n -framerate 30 -start_number 1 -i "$directory\frames\%04d.png" -filter:v 'scale=out_color_matrix=bt709,format=yuv420p' -c:v libx264 -crf 15 -colorspace bt709 -color_trc bt709 -color_primaries bt709 -movflags +faststart "$directory\Kimi-ARDY.mp4"
    if ($LASTEXITCODE) { throw 'Kimi video encode failed' }
}
Write-Output "Kimi output $directory"
