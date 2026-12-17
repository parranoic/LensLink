[CmdletBinding()]
param(
    [string]$Serial,
    [string]$DeviceModel,
    [string]$DiagnosticApk,
    [switch]$InstallRelease,
    [switch]$Front,
    [ValidatePattern('^[0-9]+x[0-9]+:[0-9]+-[0-9]+$')][string]$Mode,
    [ValidatePattern('^[a-zA-Z0-9._:-]+$')][string]$CameraId,
    [switch]$SkipCapture,
    [switch]$Screenshot,
    [switch]$SkipMatrix
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$adb = (Get-Command adb.exe -ErrorAction Stop).Source
$authorized = @(
    foreach ($line in (& $adb devices)) {
        if ($line -match '^([a-zA-Z0-9._:-]+)\s+device\s*$') {
            $number = $Matches[1]
            [pscustomobject]@{
                Serial = $number
                Model = ((& $adb -s $number shell getprop ro.product.model) -join '').Trim()
                Android = ((& $adb -s $number shell getprop ro.build.version.release) -join '').Trim()
            }
        }
    }
)
if (!$authorized.Count) { throw 'No authorized Android devices. Enable USB debugging and accept the authorization prompt on the phone.' }
if ($Serial) {
    $chosen = @($authorized | Where-Object Serial -CEQ $Serial)
} elseif ($DeviceModel) {
    $chosen = @($authorized | Where-Object Model -EQ $DeviceModel)
} elseif ($authorized.Count -eq 1) {
    $chosen = $authorized
} else {
    for ($i=0; $i -lt $authorized.Count; $i++) {
        Write-Host ("{0}. {1}, Android {2}" -f ($i+1),$authorized[$i].Model,$authorized[$i].Android)
    }
    $selection = 0
    if (![int]::TryParse((Read-Host 'Select a device number'),[ref]$selection) -or
        $selection -lt 1 -or $selection -gt $authorized.Count) { throw 'Invalid device selection.' }
    $chosen = @($authorized[$selection-1])
}
if ($chosen.Count -ne 1) { throw 'Select exactly one authorized device. Use -Serial to distinguish identical devices.' }
$serial = $chosen[0].Serial
$model = $chosen[0].Model
$android = $chosen[0].Android
function Run-Adb([string[]]$Arguments) {
    $result = & $adb -s $serial @Arguments
    if ($LASTEXITCODE) { throw "ADB operation failed for $model (exit code $LASTEXITCODE)." }
    $result
}
if (!$DiagnosticApk) {
    $DiagnosticApk = Join-Path $root 'releases/LensLink-Diagnostics.apk'
    if (!(Test-Path -LiteralPath $DiagnosticApk)) {
        $DiagnosticApk = Join-Path $root 'android/app/build/outputs/apk/diagnostics/app-diagnostics.apk'
    }
    if (!(Test-Path -LiteralPath $DiagnosticApk)) {
        if (!$env:ANDROID_HOME -and !$env:ANDROID_SDK_ROOT) { $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
        & "$root/android/gradlew.bat" -p "$root/android" --no-daemon :app:assembleDiagnostics
        if ($LASTEXITCODE) { throw 'Diagnostic APK build failed.' }
    }
}
if ($InstallRelease) {
    Run-Adb @('install','-r',"$root/releases/LensLink.apk") | Out-Host
}
Run-Adb @('install','-r',(Resolve-Path -LiteralPath $DiagnosticApk).Path) | Out-Host
$app = 'org.lenslink.camera.diagnostics'
function Read-DeviceReport([string]$Name) {
    & $adb -s $serial shell "run-as $app sh -c 'test -f files/diagnostics/$Name && cat files/diagnostics/$Name'"
}
Run-Adb @('shell','pm','grant',$app,'android.permission.CAMERA') | Out-Null
Run-Adb @('shell','am','force-stop',$app) | Out-Null
& $adb -s $serial shell run-as $app rm -f files/diagnostics/streaming-test.json | Out-Null
if ($LASTEXITCODE) { throw 'The separate debuggable diagnostics APK must be installed to export this report.' }
$launch = @('shell','am','start','-W','-n',"$app/org.lenslink.camera.DiagnosticsActivity",
    '--ez','probe',(!$SkipCapture).ToString().ToLowerInvariant(),'--ez','front',$Front.ToString().ToLowerInvariant())
if ($Mode) { $launch += @('--es','mode',$Mode) }
if ($CameraId) { $launch += @('--es','cameraId',$CameraId) }
Run-Adb $launch | Out-Null
$deadline = [DateTime]::UtcNow.AddSeconds(35)
$streaming = $null
do {
    $probe = (Read-DeviceReport 'streaming-test.json') -join "`n"
    try { if ($LASTEXITCODE -eq 0) { $streaming = $probe | ConvertFrom-Json } } catch {}
    if ($streaming) { break }
    Start-Sleep -Milliseconds 700
} while ([DateTime]::UtcNow -lt $deadline)
if (!$streaming) { throw 'The diagnostic activity did not report back. Keep the phone unlocked and allow LensLink to open.' }
$modelSlug = $model -replace '[^a-zA-Z0-9.-]','_'
$androidSlug = $android -replace '[^a-zA-Z0-9.-]','_'
$destination = Join-Path $root ("diagnostics/{0}/Android-{1}/{2}-{3}" -f $modelSlug,$androidSlug,
    [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmssfff'),$(if ($Front) {'front'} else {'rear'}))
New-Item -ItemType Directory -Force $destination | Out-Null
foreach ($report in @('device-info.json','camera-capabilities.json','encoder-capabilities.json','supported-video-modes.json','streaming-test.json')) {
    $contents = (Read-DeviceReport $report) -join "`n"
    if ($LASTEXITCODE -eq 0) {
        try {
            $null = $contents | ConvertFrom-Json
            $contents | Set-Content -LiteralPath (Join-Path $destination $report) -Encoding utf8
        } catch { Write-Warning "Unreadable diagnostic output: $report" }
    }
}
$logs = @(& $adb -s $serial logcat -d -t 300 -s LensLink:D | Where-Object {
    $_ -match 'LensLink\s*:\s*Outgoing orientation: (0|90|180|270)° clockwise'
} | ForEach-Object { ($_ -split 'LensLink\s*:\s*',2)[-1] })
@('LensLink public application diagnostics','') + $logs |
    Set-Content -LiteralPath (Join-Path $destination 'application-log.txt') -Encoding utf8
if ($Screenshot) {
    $focus = (Run-Adb @('shell','dumpsys','window')) | Where-Object { $_ -match 'mCurrentFocus.*\.DiagnosticsActivity' }
    if ($focus) {
        $screens = New-Item -ItemType Directory -Force (Join-Path $destination 'screenshots')
        $start = [Diagnostics.ProcessStartInfo]::new($adb, "-s $serial exec-out screencap -p")
        $start.UseShellExecute = $false
        $start.CreateNoWindow = $true
        $start.RedirectStandardOutput = $true
        $process = [Diagnostics.Process]::Start($start)
        $file = [IO.File]::Create((Join-Path $screens.FullName 'diagnostics.png'))
        try { $process.StandardOutput.BaseStream.CopyTo($file); $process.WaitForExit() }
        finally { $file.Dispose(); $process.Dispose() }
    } else { Write-Warning 'Skipped screenshot because the diagnostic activity was not focused.' }
}
"# $model on Android $android", '', "Probe status: $($streaming.status)", "Lens: $($streaming.requestedLens)",
    "Frames: $($streaming.frames)", "Observed capture/encode FPS: $($streaming.fps)", "Mode: $($streaming.mode.label)",
    '', 'The probe does not exercise Wi-Fi, Windows decoding, or the Windows virtual camera.' |
    Set-Content -LiteralPath (Join-Path $destination 'Test-Report.md') -Encoding utf8
if (!$SkipMatrix) { & "$PSScriptRoot/Update-CompatibilityMatrix.ps1" }
Write-Host "Diagnostic report written to $destination"
[pscustomobject]@{ Model=$model; Android=$android; Report=$destination; Result=$streaming.status; Mode=$streaming.mode.label; FPS=$streaming.fps }

