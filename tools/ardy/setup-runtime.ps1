param(
    [string]$Python = 'python',
    [string]$TorchIndex = 'https://download.pytorch.org/whl/cu128'
)
$ErrorActionPreference = 'Stop'
$root = (New-Item -ItemType Directory -Force -Path "$PSScriptRoot\..\..\.vrlite").FullName
$rev = 'e706e27acc88070918308a10922b8f7174d0825e'
$ardy = "$root\ardy-$rev"
$venv = "$root\venv\Scripts\python.exe"
if (!(Test-Path -LiteralPath $venv)) {
    & $Python -c "import sys; assert sys.version_info >= (3,10)"
    if ($LASTEXITCODE) { throw 'Select a Python 3.10+ interpreter with -Python' }
    & $Python -m venv "$root\venv"
    if ($LASTEXITCODE) { throw 'Cannot create the isolated Python environment' }
}
if (!(Test-Path -LiteralPath "$ardy\pyproject.toml")) {
    curl.exe --fail --silent --show-error -L "https://codeload.github.com/nv-tlabs/ardy/zip/$rev" -o "$root\ardy.zip"
    if ($LASTEXITCODE -or (Get-FileHash "$root\ardy.zip").Hash -ne 'CE9DC57B0BAB0D6446A4A06C3F5792B4E2AF633E5F6FB2D693330E8AC5897EE8') {
        throw 'ARDY source download failed verification'
    }
    Expand-Archive -LiteralPath "$root\ardy.zip" -DestinationPath $root -Force
}
# Only inference is used. Read the pinned SDK's dependency list without
# compiling the optional MotionCorrection C++ extension on Windows.
& $venv -B -c 'import torch' 2>$null
if ($LASTEXITCODE) {
    & $venv -m pip install 'torch==2.7.1' --index-url $TorchIndex
    if ($LASTEXITCODE) { throw 'PyTorch installation failed' }
}
& $venv -B -c 'import tomli' 2>$null
if ($LASTEXITCODE) {
    & $venv -m pip install tomli
    if ($LASTEXITCODE) { throw 'tomli installation failed' }
}
$deps = & $venv -B -c 'import tomli,sys; print("\n".join(tomli.load(open(sys.argv[1], "rb"))["project"]["dependencies"]))' "$ardy\pyproject.toml"
if ($LASTEXITCODE) { throw 'Cannot read ARDY dependencies' }
& $venv -B -c 'import torch, scipy, ardy.model' 2>$null
if ($LASTEXITCODE) {
    & $venv -m pip install @deps
    if ($LASTEXITCODE) { throw 'ARDY dependency installation failed' }
}
[IO.File]::WriteAllText("$root\venv\Lib\site-packages\localardy.pth", $ardy + [Environment]::NewLine, [Text.UTF8Encoding]::new($false))
$model = 'ARDY-SOMA-RP-30FPS-Horizon60'
$revision = '244215084b22fcd29ab743017330e87411fe168a'
$dir = "$root\checkpoints\$model"
if (!(Test-Path "$dir\config.yaml") -or !(Test-Path "$dir\denoiser.safetensors") -or
    !(Test-Path "$dir\tokenizer.safetensors") -or
    @(Get-ChildItem "$dir\stats" -Recurse -Filter '*.npy' -ErrorAction SilentlyContinue).Count -ne 12) {
    & $venv -B -c 'from huggingface_hub import snapshot_download; import sys; snapshot_download("nvidia/"+sys.argv[1], revision=sys.argv[2], local_dir=sys.argv[3])' $model $revision $dir
    if ($LASTEXITCODE) { throw 'ARDY checkpoint download failed' }
}
if ((Get-FileHash "$dir\denoiser.safetensors").Hash -ne 'f548632f58e9ea1d2f717a1415cae3c1b86dadb521a2549e3e7ea60780bd8dc5' -or
    (Get-FileHash "$dir\tokenizer.safetensors").Hash -ne '68d0425ae89952123e3286cac4d29371c9c236af307f10923a3a79ff62958a11') {
    throw 'Unexpected checkpoint hash'
}
& $venv -B -c 'import torch, ardy.model; print(torch.__version__, "CUDA", torch.cuda.is_available())'
if ($LASTEXITCODE) { throw 'ARDY import failed' }
