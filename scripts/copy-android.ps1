# One-off: bring the original Android project into tessura-rs/android, minus the files the
# redesign rewrites (those are written fresh next to it).
$root = Split-Path -Parent $PSScriptRoot
$src = Join-Path (Split-Path -Parent $root) 'original\g2ray-arena-78b2b2f9-g2ray\android'
$dst = Join-Path $root 'android'
robocopy $src $dst /E /XF TessuraMainScreen.kt TessuraViewModel.kt TessuraTheme.kt PcTransferClient.kt /NFL /NDL /NJH /NJS | Out-Null
"copied to $dst (robocopy exit $LASTEXITCODE)" | Out-File (Join-Path $root 'build.copy-android.log') -Encoding utf8
