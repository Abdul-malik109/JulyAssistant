param(
    [Parameter(Mandatory = $true)]
    [string]$Image,
    [string]$Target = (Join-Path $PSScriptRoot "app\src\main\res\drawable-nodpi\app_logo.png")
)

# Replaces July's launcher logo with any image.
# The image is scaled to fit the adaptive-icon safe zone (2/3 of 432 px) and
# centred on a transparent 432x432 canvas, so launchers never crop the artwork.

Add-Type -AssemblyName System.Drawing

$sourcePath = (Resolve-Path -LiteralPath $Image).Path
$source = [System.Drawing.Image]::FromFile($sourcePath)
try {
    $size = 432
    $safe = 288
    $scale = [Math]::Min($safe / $source.Width, $safe / $source.Height)
    $w = [Math]::Max(1, [int][Math]::Round($source.Width * $scale))
    $h = [Math]::Max(1, [int][Math]::Round($source.Height * $scale))
    $x = [int](($size - $w) / 2)
    $y = [int](($size - $h) / 2)

    $bmp = New-Object System.Drawing.Bitmap($size, $size)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::HighQuality
    $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
    $g.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
    $g.Clear([System.Drawing.Color]::Transparent)
    $g.DrawImage($source, $x, $y, $w, $h)
    $g.Dispose()

    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $Target) | Out-Null
    $bmp.Save($Target, [System.Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
    Write-Host "Logo written to $Target"
    Write-Host "Rebuild with: .\gradlew.bat :app:assembleDebug"
} finally {
    $source.Dispose()
}
