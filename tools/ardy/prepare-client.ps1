param(
    [string]$VrliteRoot = "$PSScriptRoot\..\..\..\vrlite",
    [string]$Destination = "$PSScriptRoot\..\..\target\body-client",
    [string]$KimiDir
)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path "$VrliteRoot\client").Path
$main = [IO.File]::ReadAllText("$source\scripts\app\m0a_main.gd")
$view = 'res://scripts/game/m0a_actor_view.gd'
$update = 'view.quaternion = actor.render_rotation'
if (!$main.Contains($view) -or !$main.Contains($update)) { throw 'Unsupported VRlite client revision' }
# Only instrument a fresh client copy. Never write the player's source or cached imports.
if (Test-Path -LiteralPath $Destination) { throw 'Choose a new -Destination for the preview client' }
$dest = (New-Item -ItemType Directory -Path $Destination).FullName
foreach ($item in 'addons','scenes','scripts','icon.svg','icon.svg.import','project.godot') {
    Copy-Item -LiteralPath "$source\$item" -Destination $dest -Recurse
}
Copy-Item -LiteralPath "$PSScriptRoot\godot\tracked_actor_view.gd" -Destination "$dest\scripts\game"
Copy-Item -LiteralPath "$PSScriptRoot\godot\check_body.gd" -Destination "$dest\scripts\tests"
$presenter = 'tracked_actor_view.gd'
if ($KimiDir) {
    $presenter = 'kimi_actor_view.gd'
    $assets = New-Item -ItemType Directory -Path "$dest\kimi"
    New-Item -ItemType File -Path "$assets\.gdignore" | Out-Null
    Copy-Item -LiteralPath "$KimiDir\kimi.glb","$KimiDir\kimi.json" -Destination $assets.FullName
    Copy-Item -LiteralPath "$PSScriptRoot\godot\$presenter" -Destination "$dest\scripts\game"
    Copy-Item -LiteralPath "$PSScriptRoot\godot\check_kimi.gd","$PSScriptRoot\godot\preview_kimi.gd" -Destination "$dest\scripts\tests"
    Copy-Item -LiteralPath "$PSScriptRoot\godot\yard_view.gd" -Destination "$dest\scripts\tests"
    if (Test-Path -LiteralPath "$KimiDir\yard.json") {
        Copy-Item -LiteralPath "$KimiDir\yard.json" -Destination $assets.FullName
    }
}
$main = $main.Replace($view, "res://scripts/game/$presenter")
$main = $main.Replace($update, $update + [Environment]::NewLine + [char]9 + [char]9 + 'view.update_tracking(actor)')
[IO.File]::WriteAllText("$dest\scripts\app\m0a_main.gd", $main, [Text.UTF8Encoding]::new($false))
Write-Output $dest
