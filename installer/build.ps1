# Builds the Tessura installer: Tessura-Setup-<version>.exe
#
#   powershell -ExecutionPolicy Bypass -File installer\build.ps1
#
# What it downloads (once, into %TEMP%\tessura-installer), all from the makers' own pages:
#   7-Zip 26.06   github.com/ip7z/7zip            7z.exe + 7z.dll, bundled into the installer
#   UnRAR         rarlab.com                      UnRAR.exe, bundled into the installer
#   ADB           github.com/Genymobile/scrcpy    adb.exe + two DLLs, bundled into the installer
#   WebView2      go.microsoft.com (Microsoft)    small setup program, only used on a PC that lacks WebView2
#   NSIS 3        github.com/tauri-apps/binary-releases   the program that builds the installer
# Nothing is installed on this PC: the tools are unpacked into that temp folder and run from there.
param(
  [switch]$NoCopy,     # do not put a copy of the finished installer in your Downloads folder
  [switch]$FetchOnly   # only download and unpack the parts, then stop
)
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = Split-Path -Parent $here
$work = Join-Path $env:TEMP 'tessura-installer'      # short path: NSIS dislikes very long ones
$dl = Join-Path $work 'dl'
$payload = Join-Path $work 'payload'
New-Item -ItemType Directory -Force $dl, "$payload\7zip", "$payload\unrar", "$payload\adb", "$payload\webview2" | Out-Null

$parts = @(
  @{ File = '7z2606-x64.exe';                  Url = 'https://github.com/ip7z/7zip/releases/download/26.06/7z2606-x64.exe' },
  @{ File = '7zr.exe';                         Url = 'https://github.com/ip7z/7zip/releases/download/26.06/7zr.exe' },
  @{ File = 'unrarw64.exe';                    Url = 'https://www.rarlab.com/rar/unrarw64.exe' },
  @{ File = 'scrcpy-win64.zip';                Url = 'https://github.com/Genymobile/scrcpy/releases/download/v5.0.1/scrcpy-win64-v5.0.1.zip' },
  @{ File = 'MicrosoftEdgeWebview2Setup.exe';  Url = 'https://go.microsoft.com/fwlink/p/?LinkId=2124703' },
  @{ File = 'nsis-3.zip';                      Url = 'https://github.com/tauri-apps/binary-releases/releases/download/nsis-3/nsis-3.zip' }
)
foreach ($p in $parts) {
  $to = Join-Path $dl $p.File
  if (-not (Test-Path $to) -or (Get-Item $to).Length -eq 0) {
    Write-Host "Downloading $($p.File)"
    # curl.exe ships with Windows 10 and follows the same proxy settings as the rest of this project
    & curl.exe -fsSL --retry 3 -o $to $p.Url
    if ($LASTEXITCODE -ne 0) { throw "Could not download $($p.Url)" }
  }
}

# 7-Zip's setup program is a 7z archive with a small program in front; 7zr unpacks it.
& "$dl\7zr.exe" x -y "-o$payload\7zip" "$dl\7z2606-x64.exe" 7z.exe 7z.dll License.txt | Out-Null
if (-not (Test-Path "$payload\7zip\7z.exe")) { throw 'Could not unpack 7-Zip' }

# UnRAR comes as a self-extracting archive. 7-Zip unpacks it, so it is never run here.
$unrar = Join-Path $work 'unrar'
& "$payload\7zip\7z.exe" x -y "-o$unrar" "$dl\unrarw64.exe" | Out-Null
if (-not (Test-Path "$unrar\UnRAR.exe")) { throw 'Could not unpack UnRAR' }
Copy-Item "$unrar\UnRAR.exe", "$unrar\license.txt" "$payload\unrar\" -Force

$scrcpy = Join-Path $work 'scrcpy'
if (-not (Test-Path $scrcpy)) { Expand-Archive -Path "$dl\scrcpy-win64.zip" -DestinationPath $scrcpy }
foreach ($name in 'adb.exe', 'AdbWinApi.dll', 'AdbWinUsbApi.dll') {
  $found = Get-ChildItem $scrcpy -Recurse -Filter $name | Select-Object -First 1
  if (-not $found) { throw "The scrcpy package has no $name" }
  Copy-Item $found.FullName "$payload\adb\$name" -Force
}
Copy-Item "$dl\MicrosoftEdgeWebview2Setup.exe" "$payload\webview2\" -Force

$nsis = Join-Path $work 'nsis'
if (-not (Test-Path $nsis)) { Expand-Archive -Path "$dl\nsis-3.zip" -DestinationPath $nsis }
$makensis = Get-ChildItem $nsis -Recurse -Filter makensis.exe | Select-Object -First 1
if (-not $makensis) { throw 'The NSIS package has no makensis.exe' }

if ($FetchOnly) { Write-Host "Parts ready in $work"; exit 0 }

# The release exe. Build it if it is not there yet (a few minutes the first time).
$target = Join-Path $env:TEMP 'tessura-target'
$exe = Join-Path $target 'release\tessura-pc.exe'
if (-not (Test-Path $exe)) {
  Write-Host 'Building the release exe (this takes a few minutes)'
  $env:CARGO_TARGET_DIR = $target
  Push-Location $root
  try { & cargo build -p tessura-pc --release; if ($LASTEXITCODE -ne 0) { throw 'cargo build failed' } } finally { Pop-Location }
}

$version = (Get-Content (Join-Path $root 'app\tauri.conf.json') -Raw | ConvertFrom-Json).version
$out = Join-Path $work "Tessura-Setup-$version.exe"
& $makensis.FullName /V2 "/DVERSION=$version" "/DEXE_SOURCE=$exe" "/DPAYLOAD=$payload" "/DOUT_FILE=$out" (Join-Path $here 'Tessura.nsi')
if ($LASTEXITCODE -ne 0) { throw 'makensis failed' }

$dist = Join-Path $root 'dist'
New-Item -ItemType Directory -Force $dist | Out-Null
Copy-Item $out $dist -Force
# The copy that goes on a GitHub release: the README's download link and the app's own updater
# look for this name, whatever the version.
Copy-Item $out (Join-Path $dist 'Tessura-Setup.exe') -Force
$where = Join-Path $dist (Split-Path $out -Leaf)
if (-not $NoCopy) {
  $downloads = Join-Path $env:USERPROFILE 'Downloads'
  if (Test-Path $downloads) { Copy-Item $out $downloads -Force; $where = Join-Path $downloads (Split-Path $out -Leaf) }
}
$mb = [math]::Round((Get-Item $out).Length / 1MB, 1)
Write-Host "Installer ready: $where ($mb MB)"
