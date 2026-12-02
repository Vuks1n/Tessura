# Dev helper: run cargo jobs in order, logging to build.log (stderr) and build.out (stdout).
# Usage: .\scripts\run.ps1 test-core
#        .\scripts\run.ps1 icons+build-app
# Jobs: build-core | test-core | icons | build-app | run-app | release
param([string] $Jobs = 'test-core', [string] $TargetDir = '', [switch] $Fg)

# Run detached by default so closing or interrupting the terminal does not cut a build short.
if (-not $Fg) {
  $a = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $PSCommandPath, '-Jobs', $Jobs, '-Fg')
  if ($TargetDir) { $a += @('-TargetDir', $TargetDir) }
  Start-Process powershell -ArgumentList $a -WindowStyle Hidden
  "started $Jobs in the background; see build.log"
  exit 0
}

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
# Deep project paths overflow Windows' 260-char limit inside target/; build elsewhere then.
if (-not $TargetDir -and $root.Length -gt 120) { $TargetDir = Join-Path $env:TEMP 'tessura-target' }
if ($TargetDir) { $env:CARGO_TARGET_DIR = $TargetDir }

$log = Join-Path $root 'build.log'
$out = Join-Path $root 'build.out'
Remove-Item $log, $out -ErrorAction SilentlyContinue

foreach ($job in $Jobs.Split(',+')) {
  if ($job -eq 'launch') {
    $tdir = if ($env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR } else { Join-Path $root 'target' }
    $exe = Join-Path $tdir 'debug\tessura-pc.exe'
    Start-Process $exe -WorkingDirectory $root
    Add-Content $log "launched $exe"
    continue
  }
  if ($job -eq 'detect') {
    $imp = Join-Path $env:USERPROFILE '.claude\skills\impeccable\scripts\impeccable.cmd'
    & $imp detect --json ui\index.html ui\styles.css ui\app.js *>&1 | Out-File (Join-Path $root 'build.detect.log') -Encoding utf8
    continue
  }
  if ($job -eq 'tidy') {
    # Copy the wire protocol spec next to the code and drop leftovers from the first (failed) in-tree build.
    $spec = Join-Path (Split-Path -Parent $root) 'original\g2ray-arena-78b2b2f9-g2ray\protocol\SPEC.md'
    if (Test-Path $spec) { New-Item -ItemType Directory -Force 'protocol' | Out-Null; Copy-Item $spec 'protocol\SPEC.md' -Force }
    if (Test-Path 'target') { Remove-Item 'target' -Recurse -Force -ErrorAction SilentlyContinue }
    Remove-Item 'ui\font-fetch.log' -ErrorAction SilentlyContinue
    continue
  }
  if ($job -eq 'font') {
    # One-off: fetch the Urbanist UI font (needs the impeccable design skill installed).
    $imp = Join-Path $env:USERPROFILE '.claude\skills\impeccable\scripts\impeccable.cmd'
    if (-not (Test-Path 'assets\fonts\urbanist-latin.woff2')) {
      & $imp font-fetch Urbanist *>&1 | Out-File (Join-Path $root 'build.font.log') -Encoding utf8
    }
    New-Item -ItemType Directory -Force 'ui\fonts' | Out-Null
    Move-Item 'assets\fonts\*.woff2' 'ui\fonts' -Force
    Remove-Item 'assets' -Recurse -Force -ErrorAction SilentlyContinue
    Add-Content $log 'font: moved to ui\fonts'
    continue
  }
  $cargoArgs = switch ($job.Trim()) {
    'build-core' { @('test', '-p', 'tessura-core', '--no-run') }
    'test-core'  { @('test', '-p', 'tessura-core') }
    'icons'      { @('tauri', 'icon', 'icon-source.svg', '-o', 'icons') }
    'build-app'  { @('build', '-p', 'tessura-pc') }
    'run-app'    { @('run', '-p', 'tessura-pc') }
    'release'    { @('tauri', 'build') }
    default      { throw "unknown job $job" }
  }
  $wd = $root
  if ($job -in 'release', 'icons') { $wd = Join-Path $root 'app' }
  $jlog = Join-Path $root "build.$($job.Trim()).log"
  $jout = Join-Path $root "build.$($job.Trim()).out"
  $p = Start-Process cargo -ArgumentList $cargoArgs -WorkingDirectory $wd -WindowStyle Hidden -PassThru `
    -RedirectStandardError $jlog -RedirectStandardOutput $jout
  if ($job -eq 'run-app') { break }
  $null = $p.Handle   # keep the handle so ExitCode is readable after exit
  $p.WaitForExit()
  Get-Content $jlog | Add-Content $log
  Get-Content $jout | Add-Content $out
  Add-Content $log "== $job EXIT $($p.ExitCode)"
  if ($p.ExitCode -ne 0) { break }
}
Add-Content $log '== DONE'
