# Draws docs\cover.png (1280 x 640): the picture for the project page and for sharing the app.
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

# Backdrop: exactly the colour around the tile in the logo render, so the picture has no edge.
$src = [System.Drawing.Bitmap]::FromFile((Join-Path $here 'source.png'))
$ink = $src.GetPixel(222, 622)
$g.Clear($ink)

# The tile with its glow, straight from the logo render, on the right.
$size = 600
$dx = $W - $size - 60; $dy = [int](($H - $size) / 2)
$g.DrawImage($src, (New-Object System.Drawing.Rectangle($dx, $dy, $size, $size)), (New-Object System.Drawing.Rectangle(217, 213, 820, 820)), 'Pixel')
# Feather the four edges of the pasted picture into the backdrop.
$clear = [System.Drawing.Color]::FromArgb(0, $ink.R, $ink.G, $ink.B)
$f = 70
function Feather([int]$x, [int]$y, [int]$w, [int]$h, [single]$angle, $from, $to) {
  $r = New-Object System.Drawing.Rectangle($x, $y, $w, $h)
  $b = New-Object System.Drawing.Drawing2D.LinearGradientBrush($r, $from, $to, $angle)
  $g.FillRectangle($b, $r); $b.Dispose()
}
Feather ($dx - 1) ($dy - 1) $f ($size + 2) 0 $ink $clear                    # left
Feather ($dx + $size - $f + 1) ($dy - 1) $f ($size + 2) 0 $clear $ink        # right
Feather ($dx - 1) ($dy - 1) ($size + 2) $f 90 $ink $clear                    # top
Feather ($dx - 1) ($dy + $size - $f + 1) ($size + 2) $f 90 $clear $ink       # bottom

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
$x = 84
$g.DrawString('Tessura', $title, $white, $x - 6, 208)
$g.DrawString('From your phone to your PC.', $line, $grey, $x, 330)
$g.DrawString('Any file, checked and unpacked.', $line, $grey, $x, 372)
$g.DrawString('Windows and Android', $small, $dim, $x, 452)

New-Item -ItemType Directory -Force (Join-Path $root 'docs') | Out-Null
$out = Join-Path $root 'docs\cover.png'
$bmp.Save($out, [System.Drawing.Imaging.ImageFormat]::Png)
$g.Dispose(); $bmp.Dispose(); $src.Dispose()
"made $out"
