# Makes the pictures that are not icons, from the logo that `cargo tauri icon` rendered:
#   - the installer's side picture and header (BMP)
#   - the phone app's launcher layers (Android 8+ draws the mark over a navy background)
#
#   cd app; cargo tauri icon ..\installer\art\logo.svg -o icons          (every icon size)
#   cargo tauri icon ..\installer\art\logo-mark.svg -o <temp folder>      (the mark alone)
#   powershell -ExecutionPolicy Bypass -File installer\art\make.ps1 -Mark <temp folder>\icon.png
param([string]$Mark = '')
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = Split-Path -Parent (Split-Path -Parent $here)
$logo = [System.Drawing.Bitmap]::FromFile((Join-Path $root 'app\icons\icon.png'))

function New-Canvas([int]$w, [int]$h) {
  $bmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = 'AntiAlias'; $g.InterpolationMode = 'HighQualityBicubic'; $g.PixelOffsetMode = 'HighQuality'
  return @($bmp, $g)
}
function Save-Bmp($bmp, $name) {
  $flat = New-Object System.Drawing.Bitmap($bmp.Width, $bmp.Height, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
  $fg = [System.Drawing.Graphics]::FromImage($flat); $fg.DrawImage($bmp, 0, 0, $bmp.Width, $bmp.Height); $fg.Dispose()
  $flat.Save((Join-Path $here $name), [System.Drawing.Imaging.ImageFormat]::Bmp); $flat.Dispose()
}
$top = [System.Drawing.Color]::FromArgb(255, 9, 22, 52)
$bottom = [System.Drawing.Color]::FromArgb(255, 4, 6, 14)

# installer side picture, 164 x 314
$pair = New-Canvas 164 314; $side = $pair[0]; $g = $pair[1]
$r = New-Object System.Drawing.Rectangle(0, 0, 164, 314)
$b = New-Object System.Drawing.Drawing2D.LinearGradientBrush($r, $top, $bottom, 90.0)
$g.FillRectangle($b, $r); $g.DrawImage($logo, 30, 70, 104, 104); $g.Dispose(); Save-Bmp $side 'side.bmp'

# installer header, 150 x 57
$pair = New-Canvas 150 57; $head = $pair[0]; $g = $pair[1]
$r = New-Object System.Drawing.Rectangle(0, 0, 150, 57)
$b = New-Object System.Drawing.Drawing2D.LinearGradientBrush($r, $top, $bottom, 90.0)
$g.FillRectangle($b, $r); $g.DrawImage($logo, 100, 8, 41, 41); $g.Dispose(); Save-Bmp $head 'header.bmp'

# Older Android launchers use the plain icons `cargo tauri icon` made; copy them across.
$made = Join-Path $root 'app/icons/android'
$res = Join-Path $root 'android/app/src/main/res'
if (Test-Path $made) {
  foreach ($dir in Get-ChildItem $made -Directory -Filter 'mipmap-*dpi') {
    foreach ($name in 'ic_launcher.png', 'ic_launcher_round.png') {
      $from = Join-Path $dir.FullName $name
      if (Test-Path $from) { Copy-Item $from (Join-Path $res "$($dir.Name)\$name") -Force }
    }
  }
}

# Android launcher foreground: the mark alone on a 108 dp canvas, at each screen density
if ($Mark -ne '') {
  $markImage = [System.Drawing.Bitmap]::FromFile($Mark)
  $res = Join-Path $root 'android\app\src\main\res'
  $sizes = @{ 'mipmap-mdpi' = 108; 'mipmap-hdpi' = 162; 'mipmap-xhdpi' = 216; 'mipmap-xxhdpi' = 324; 'mipmap-xxxhdpi' = 432 }
  foreach ($dir in $sizes.Keys) {
    $n = $sizes[$dir]
    $pair = New-Canvas $n $n; $fg = $pair[0]; $g = $pair[1]
    $g.DrawImage($markImage, 0, 0, $n, $n); $g.Dispose()
    $fg.Save((Join-Path $res "$dir\ic_launcher_foreground.png"), [System.Drawing.Imaging.ImageFormat]::Png); $fg.Dispose()
  }
}
'made the installer pictures' + $(if ($Mark -ne '') { ' and the Android launcher layers' } else { '' })
