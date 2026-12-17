param([string]$Configuration = 'Release')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$vswhere = "${env:ProgramFiles(x86)}/Microsoft Visual Studio/Installer/vswhere.exe"
$vs = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
$cmake = Get-Command cmake -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (!$cmake -and $vs) { $cmake = Join-Path $vs 'Common7/IDE/CommonExtensions/Microsoft/CMake/CMake/bin/cmake.exe' }
if (!$cmake -or !(Test-Path $cmake)) { throw 'CMake and the Visual C++ build tools are required.' }
foreach ($architecture in @('x64','Win32')) {
    $out = Join-Path $root ".build/native-$architecture"
    & $cmake -S "$root/virtual-camera" -B $out -G 'Visual Studio 17 2022' -A $architecture
    if ($LASTEXITCODE) { throw 'CMake configuration failed.' }
    & $cmake --build $out --config $Configuration --parallel
    if ($LASTEXITCODE) { throw "Native build failed for $architecture." }
}

