# Turns the square logo render into: a 1024 px app icon that is just the glass tile,
# and the two bitmaps the installer shows (side picture and header).
param([string]$Dir)
Add-Type -AssemblyName System.Drawing
$src = [System.Drawing.Bitmap]::FromFile((Join-Path $Dir 'source.png'))

function New-Canvas([int]$w, [int]$h) {
  $bmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = 'AntiAlias'; $g.InterpolationMode = 'HighQualityBicubic'; $g.PixelOffsetMode = 'HighQuality'
  return @($bmp, $g)
}

# --- app icon: only the glass tile, nothing around it ---------------------------------------
# Measured in source.png: the tile's outer edge runs x 390..863, y 391..851, corner radius 53.
# Everything outside that rounded shape (the dark backdrop and its glow) becomes see-through.
$tx = 390.5; $ty = 391.5; $tw = 473.0; $th = 460.0; $tr = 53.0
$size = 1024
$scale = ($size * 0.94) / $tw                 # 3% clear space left and right
$pair = New-Canvas $size $size; $icon = $pair[0]; $g = $pair[1]
$g.TranslateTransform(($size - $tw * $scale) / 2, ($size - $th * $scale) / 2)
$g.ScaleTransform($scale, $scale)
$g.TranslateTransform(-$tx, -$ty)
$d = $tr * 2
$path = New-Object System.Drawing.Drawing2D.GraphicsPath
$path.AddArc($tx, $ty, $d, $d, 180, 90); $path.AddArc($tx + $tw - $d, $ty, $d, $d, 270, 90)
$path.AddArc($tx + $tw - $d, $ty + $th - $d, $d, $d, 0, 90); $path.AddArc($tx, $ty + $th - $d, $d, $d, 90, 90); $path.CloseFigure()
# Filling the shape with the picture (rather than clipping) gives a smooth, anti-aliased edge.
$brush = New-Object System.Drawing.TextureBrush($src)
$g.FillPath($brush, $path)
$brush.Dispose(); $g.Dispose(); $icon.Save((Join-Path $Dir 'icon-1024.png'), [System.Drawing.Imaging.ImageFormat]::Png)

# --- installer side picture (164 x 314) and header (150 x 57), both 24-bit BMP ---------------
function Save-Bmp($bmp, $name) {
  $flat = New-Object System.Drawing.Bitmap($bmp.Width, $bmp.Height, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
  $fg = [System.Drawing.Graphics]::FromImage($flat); $fg.DrawImage($bmp, 0, 0, $bmp.Width, $bmp.Height); $fg.Dispose()
  $flat.Save((Join-Path $Dir $name), [System.Drawing.Imaging.ImageFormat]::Bmp); $flat.Dispose()
}
$ink = [System.Drawing.Color]::FromArgb(255, 3, 4, 12)

$pair = New-Canvas 164 314; $side = $pair[0]; $g = $pair[1]
$g.Clear($ink)
$g.DrawImage($src, (New-Object System.Drawing.Rectangle(-38, 30, 240, 240)), (New-Object System.Drawing.Rectangle(207, 207, 840, 840)), 'Pixel')
$g.Dispose(); Save-Bmp $side 'side.bmp'

$pair = New-Canvas 150 57; $head = $pair[0]; $g = $pair[1]
$g.Clear($ink)
$g.DrawImage($src, (New-Object System.Drawing.Rectangle(93, 0, 57, 57)), (New-Object System.Drawing.Rectangle(327, 322, 600, 600)), 'Pixel')
$g.Dispose(); Save-Bmp $head 'header.bmp'
"made: " + ((Get-ChildItem $Dir -File | ForEach-Object { $_.Name + ' ' + $_.Length }) -join ', ')
