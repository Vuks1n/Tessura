# Draws docs\cover.png (1280 x 640): the picture for the project page and for sharing the app.
# Run it after the icons are made (it uses app\icons\icon.png):
#   powershell -ExecutionPolicy Bypass -File installer\art\cover.ps1
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = Split-Path -Parent (Split-Path -Parent $here)
$fontDir = Join-Path $root 'android\app\src\main\res\font'

$W = 1280; $H = 640
$bmp = New-Object System.Drawing.Bitmap($W, $H, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.SmoothingMode = 'AntiAlias'; $g.InterpolationMode = 'HighQualityBicubic'; $g.PixelOffsetMode = 'HighQuality'
$g.TextRenderingHint = 'AntiAliasGridFit'

# Backdrop: the app's near-black, with deep blue falling from the top.
$rect = New-Object System.Drawing.Rectangle(0, 0, $W, $H)
$back = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rect, [System.Drawing.Color]::FromArgb(255, 8, 20, 48), [System.Drawing.Color]::FromArgb(255, 4, 6, 14), 90.0)
$g.FillRectangle($back, $rect)

# The logo on the right, with a soft light behind it.
$logo = [System.Drawing.Bitmap]::FromFile((Join-Path $root 'app\icons\icon.png'))
$size = 380
$dx = $W - $size - 170; $dy = [int](($H - $size) / 2)
$halo = New-Object System.Drawing.Drawing2D.GraphicsPath
$halo.AddEllipse($dx - 190, $dy - 190, $size + 380, $size + 380)
$light = New-Object System.Drawing.Drawing2D.PathGradientBrush($halo)
$light.CenterColor = [System.Drawing.Color]::FromArgb(95, 70, 120, 240)
$light.SurroundColors = @([System.Drawing.Color]::FromArgb(0, 70, 120, 240))
$g.FillPath($light, $halo)
$g.DrawImage($logo, $dx, $dy, $size, $size)

# Words, in the app's own typeface.
$fonts = New-Object System.Drawing.Text.PrivateFontCollection
$fonts.AddFontFile((Join-Path $fontDir 'hanken_grotesk_semibold.ttf'))
$fonts.AddFontFile((Join-Path $fontDir 'hanken_grotesk_regular.ttf'))
$family = $fonts.Families[0]
$title = New-Object System.Drawing.Font($family, 92, [System.Drawing.FontStyle]::Bold, [System.Drawing.GraphicsUnit]::Pixel)
$line = New-Object System.Drawing.Font($family, 30, [System.Drawing.FontStyle]::Regular, [System.Drawing.GraphicsUnit]::Pixel)
$small = New-Object System.Drawing.Font($family, 22, [System.Drawing.FontStyle]::Regular, [System.Drawing.GraphicsUnit]::Pixel)
$white = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 236, 238, 242))
$grey = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 163, 169, 181))
$dim = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::FromArgb(255, 125, 132, 147))
$x = 96
$g.DrawString('Tessura', $title, $white, $x - 6, 208)
$g.DrawString('From your phone to your PC.', $line, $grey, $x, 330)
$g.DrawString('Any file, checked and unpacked.', $line, $grey, $x, 372)
$g.DrawString('Windows and Android', $small, $dim, $x, 452)

New-Item -ItemType Directory -Force (Join-Path $root 'docs') | Out-Null
$out = Join-Path $root 'docs\cover.png'
$bmp.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $bmp.Dispose(); $logo.Dispose()
"made $out"
