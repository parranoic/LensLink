param([string]$WindowsDirectory = '')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$portable = if ($WindowsDirectory) { [IO.Path]::GetFullPath($WindowsDirectory) } else { Join-Path $root '.build/portable' }
$out = Join-Path $root 'releases'
New-Item -ItemType Directory -Force $out | Out-Null
$windowsFiles = @('LensLink.exe','LensLinkVideo.dll','camera/x64/LensLinkCamera.dll',
    'camera/x86/LensLinkCamera.dll','camera/x64/LensLinkMediaSource.dll')
foreach ($required in @("$out/LensLink.apk") + @($windowsFiles | ForEach-Object { Join-Path $portable $_ })) {
    if (!(Test-Path $required)) { throw "Build output missing: $required" }
}
Add-Type -AssemblyName System.IO.Compression,System.IO.Compression.FileSystem
function Write-Archive([string]$name, [scriptblock]$fill) {
    $path = Join-Path $out $name
    $temp = $path + '.tmp'
    if (Test-Path $temp) { Remove-Item -LiteralPath $temp -Force }
    $zip = [IO.Compression.ZipFile]::Open($temp, [IO.Compression.ZipArchiveMode]::Create)
    try { & $fill $zip } finally { $zip.Dispose() }
    Move-Item -LiteralPath $temp -Destination $path -Force
}
function Add-ArchiveFile($zip, [string]$path, [string]$relative) {
    [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $path, $relative.Replace('\','/'),
        [IO.Compression.CompressionLevel]::Optimal) | Out-Null
}
Write-Archive 'LensLink-Windows-x64.zip' {
    param($zip)
    foreach ($path in $windowsFiles) {
        Add-ArchiveFile $zip (Join-Path $portable $path) $path
    }
    foreach ($path in @('README.md','LICENSE','THIRD_PARTY_NOTICES.md','docs/Installation.md','docs/Troubleshooting.md',
        'docs/Test-Report.md','docs/Known-Limitations.md','docs/Release-Notes.md','docs/Architecture.md',
        'docs/Compatibility-Matrix.md','docs/Device-Diagnostics.md','assets/screenshots/windows-receiver.png',
        'assets/screenshots/android-camera.png','virtual-camera/obs/COPYING','virtual-camera/dshow/COPYING',
        'virtual-camera/microsoft-camera-license.txt')) {
        Add-ArchiveFile $zip "$root/$path" $path
    }
}
$files = @("$out/LensLink.apk","$out/LensLink-Windows-x64.zip")
Get-FileHash $files |
    ForEach-Object { "$($_.Hash.ToLowerInvariant())  $([IO.Path]::GetFileName($_.Path))" } |
    Set-Content -Encoding ascii "$out/SHA256SUMS.txt"

