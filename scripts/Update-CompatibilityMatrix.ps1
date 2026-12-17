$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$base = Join-Path $root 'diagnostics'
if (!(Test-Path $base)) { return }
$reports = @(Get-ChildItem -LiteralPath $base -Recurse -Filter 'camera-capabilities.json' | Sort-Object DirectoryName -Descending)
$records = @(
    foreach ($report in $reports) {
        $location = $report.DirectoryName
        if (!(Test-Path "$location/device-info.json")) { continue }
        $info = Get-Content -Raw "$location/device-info.json" | ConvertFrom-Json
        $probe = if (Test-Path "$location/streaming-test.json") {
            Get-Content -Raw "$location/streaming-test.json" | ConvertFrom-Json
        }
        foreach ($camera in @(Get-Content -Raw $report.FullName | ConvertFrom-Json)) {
            $fields = @($camera.fieldsAtDefaultMode | ForEach-Object id)
            $modes = @($camera.videoModes)
            $probeMatches = $probe.status -in @('encoded_frames','fallback_mode') -and $probe.cameraId -eq $camera.id
            [pscustomobject]@{
                Device = $info.model
                Android = $info.android
                API = $info.sdk
                Camera = $camera.label
                Resolutions = (($modes | ForEach-Object {"$($_.width)x$($_.height)"} | Sort-Object -Unique) -join ', ')
                FPS = (($modes | ForEach-Object {$_.fps} | Sort-Object -Unique) -join ', ')
                ManualExposure = $fields -contains 'exposure'
                ManualWhiteBalance = 'No calibrated Kelvin or tint controls'
                ManualFocus = $fields -contains 'distance'
                AvailableLenses = $camera.physicalCameraIds -join ', '
                Stabilization = (($camera.fieldsAtDefaultMode | Where-Object id -eq 'stabilization' |
                    ForEach-Object { $_.options | ForEach-Object label }) -join ', ')
                LocalProbe = if ($probeMatches) {$probe.mode.label} else { 'Not measured for this lens' }
                ValidatedStreamingMode = 'See the release test report for end-to-end Windows results'
                KnownIssues = if (!$modes.Count) {'No compatible hardware H.264 configuration reported'} else {''}
            }
        }
    }
)
$unique = @($records | Group-Object Device,Android,Camera | ForEach-Object {
    $withProbe = $_.Group | Where-Object LocalProbe -ne 'Not measured for this lens' | Select-Object -First 1
    if ($withProbe) { $withProbe } else { $_.Group[0] }
} | Sort-Object Device,Android,Camera)
$unique | Export-Csv -NoTypeInformation -Encoding utf8 -LiteralPath (Join-Path $base 'Compatibility-Matrix.csv')

