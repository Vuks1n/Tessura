# Measure Tessura's RAM and CPU: tessura-pc.exe plus the WebView2 processes it spawned.
# Usage: .\scripts\measure.ps1 [-Seconds 8] [-Label "hidden in tray"]
param([int] $Seconds = 8, [string] $Label = 'now', [switch] $Fg)

if (-not $Fg) {
  Start-Process powershell -WindowStyle Hidden -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $PSCommandPath, '-Seconds', $Seconds, '-Label', $Label, '-Fg')
  "measuring in the background; see build.measure.log"
  exit 0
}

$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root 'build.measure.log'

$main = Get-CimInstance Win32_Process -Filter "Name='tessura-pc.exe'" | Select-Object -First 1
if (-not $main) { "[$Label] tessura-pc is not running" | Add-Content $out; exit 1 }

# Walk the process tree under tessura-pc (WebView2 browser, renderer, GPU, utility processes).
$all = Get-CimInstance Win32_Process
$ids = New-Object System.Collections.Generic.List[int]
$ids.Add([int]$main.ProcessId)
$i = 0
while ($i -lt $ids.Count) {
  $parent = $ids[$i]
  foreach ($p in $all) { if ($p.ParentProcessId -eq $parent -and -not $ids.Contains([int]$p.ProcessId)) { $ids.Add([int]$p.ProcessId) } }
  $i++
}

$procs = $ids | ForEach-Object { Get-Process -Id $_ -ErrorAction SilentlyContinue }
$cpu0 = ($procs | Measure-Object -Property TotalProcessorTime -Sum).Sum
$cpu0 = ($procs | ForEach-Object { $_.TotalProcessorTime.TotalMilliseconds } | Measure-Object -Sum).Sum
Start-Sleep -Seconds $Seconds
$procs = $ids | ForEach-Object { Get-Process -Id $_ -ErrorAction SilentlyContinue }
$cpu1 = ($procs | ForEach-Object { $_.TotalProcessorTime.TotalMilliseconds } | Measure-Object -Sum).Sum
$cores = [Environment]::ProcessorCount
$cpuPct = [math]::Round((($cpu1 - $cpu0) / ($Seconds * 1000)) / $cores * 100, 2)

$priv = [math]::Round((($procs | Measure-Object -Property PrivateMemorySize64 -Sum).Sum) / 1MB, 1)
$ws = [math]::Round((($procs | Measure-Object -Property WorkingSet64 -Sum).Sum) / 1MB, 1)
$rust = Get-Process -Id $main.ProcessId
$rustMb = [math]::Round($rust.PrivateMemorySize64 / 1MB, 1)

"[$Label] processes=$($procs.Count) private=${priv}MB workingset=${ws}MB tessura-pc.exe=${rustMb}MB cpu=${cpuPct}% of all $cores cores over ${Seconds}s" | Add-Content $out
foreach ($p in $procs) { "    $($p.ProcessName) pid=$($p.Id) private=$([math]::Round($p.PrivateMemorySize64/1MB,1))MB" | Add-Content $out }
