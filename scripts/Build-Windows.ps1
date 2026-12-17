param([string]$OutputDirectory = '')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$dotnet = Join-Path $root '.tools/dotnet/dotnet.exe'
if (!(Test-Path $dotnet)) { $dotnet = 'dotnet' }
$env:DOTNET_CLI_HOME = "$root/.build/dotnet-home"
$env:DOTNET_GENERATE_ASPNET_CERTIFICATE = 'false'
$env:DOTNET_CLI_TELEMETRY_OPTOUT = '1'
$env:NUGET_PACKAGES = "$root/.tools/nuget"
$destination = if ($OutputDirectory) { [IO.Path]::GetFullPath($OutputDirectory) } else { "$root/.build/portable" }
foreach ($path in @("$root/.build/native-x64/Release/LensLinkVideo.dll",
    "$root/.build/native-x64/Release/LensLinkMediaSource.dll",
    "$root/.build/native-x64/Release/LensLinkCamera.dll", "$root/.build/native-Win32/Release/LensLinkCamera.dll")) {
    if (!(Test-Path $path)) { throw 'Run Build-VirtualCamera.ps1 first.' }
}
& $dotnet publish "$root/windows/LensLink.csproj" -c Release -o $destination --source https://api.nuget.org/v3/index.json `
    -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true
if ($LASTEXITCODE) { throw 'The Windows build failed.' }
New-Item -ItemType Directory -Force "$destination/camera/x64","$destination/camera/x86" | Out-Null
Copy-Item "$root/.build/native-x64/Release/LensLinkVideo.dll" $destination -Force
Copy-Item "$root/.build/native-x64/Release/LensLinkMediaSource.dll" "$destination/camera/x64" -Force
Copy-Item "$root/.build/native-x64/Release/LensLinkCamera.dll" "$destination/camera/x64" -Force
Copy-Item "$root/.build/native-Win32/Release/LensLinkCamera.dll" "$destination/camera/x86" -Force
$runtime = ([xml](Get-Content -Raw "$root/windows/LensLink.csproj")).Project.PropertyGroup.RuntimeFrameworkVersion
foreach ($package in @('microsoft.netcore.app.runtime.win-x64','microsoft.windowsdesktop.app.runtime.win-x64')) {
    $notices = Join-Path $destination "licenses/$package"
    New-Item -ItemType Directory -Force $notices | Out-Null
    Get-ChildItem "$env:NUGET_PACKAGES/$package/$runtime" -File |
        Where-Object Name -Match '^(license|third.?party|notice)' |
        Copy-Item -Destination $notices -Force
}

