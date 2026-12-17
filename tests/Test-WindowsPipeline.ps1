param([ValidateSet('software','auto')][string]$Decoder = 'auto')
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$dotnet = Join-Path $root '.tools/dotnet/dotnet.exe'
if (!(Test-Path $dotnet)) { $dotnet = 'dotnet' }
$env:DOTNET_CLI_HOME = "$root/.build/dotnet-home"
$env:DOTNET_GENERATE_ASPNET_CERTIFICATE = 'false'
$input = Join-Path $root ".build/smoke-$Decoder.h264"
& ffmpeg -y -v error -f lavfi -i 'testsrc2=size=1920x1080:rate=30' -t 7 -an -c:v libx264 -preset ultrafast `
    -tune zerolatency -g 30 -x264-params 'aud=1:scenecut=0:bframes=0' -f h264 $input
if ($LASTEXITCODE) { throw 'Synthetic H.264 generation failed.' }
& $dotnet run --project "$PSScriptRoot/PipelineSmoke.csproj" -c Release -- `
    "$root/.build/native-x64/Release/LensLinkVideo.dll" $input $Decoder
if ($LASTEXITCODE) { throw 'Synthetic decode and virtual camera publishing test failed.' }
