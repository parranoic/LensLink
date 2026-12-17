$ErrorActionPreference = 'Stop'
& "$PSScriptRoot/Build-VirtualCamera.ps1"
& "$PSScriptRoot/Build-Windows.ps1"
& "$PSScriptRoot/Build-Android.ps1"
& "$PSScriptRoot/Package-Release.ps1"

