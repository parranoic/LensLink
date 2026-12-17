param([int]$Minutes = 30)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$log = Join-Path $root '.build'
New-Item -ItemType Directory -Force $log | Out-Null
$ffmpeg = (Get-Command ffmpeg.exe).Source
$desktop = Get-Process LensLink | Select-Object -First 1
$device = if ([Environment]::OSVersion.Version.Build -ge 22000) {
    'LensLink Camera (Windows Virtual Camera)'
} else { 'LensLink Camera' }
$run = [Diagnostics.ProcessStartInfo]::new($ffmpeg)
$run.WorkingDirectory = $root
$run.UseShellExecute = $false
$run.CreateNoWindow = $true
$run.RedirectStandardError = $true
$run.Arguments = "-hide_banner -nostdin -loglevel warning -progress .build/soak-progress.txt -f dshow -video_size 1280x720 -framerate 30 -i `"video=$device`" -t $($Minutes * 60) -an -f null NUL"
$consumer = [Diagnostics.Process]::Start($run)
$diagnostics = $consumer.StandardError.ReadToEndAsync()
$record = Join-Path $log 'soak-resources.csv'
'elapsed_seconds,private_mib,working_set_mib,cpu_seconds,video_decode_gpu_pct,battery_temp_c' |
    Set-Content -Encoding ascii $record
$clock = [Diagnostics.Stopwatch]::StartNew()
$next = 0
try {
    while (!$consumer.HasExited -and $clock.Elapsed.TotalSeconds -lt $Minutes * 60 + 30) {
        if ($clock.Elapsed.TotalSeconds -ge $next) {
            $desktop.Refresh()
            if ($desktop.HasExited) { throw 'The LensLink desktop process exited.' }
            $temp = $null
            $gpu = $null
            try {
                $line = & adb shell dumpsys battery 2>$null | Where-Object { $_ -match '^\s*temperature:\s*(\d+)' } | Select-Object -First 1
                if ($line -match 'temperature:\s*(\d+)') { $temp = [int]$Matches[1] / 10 }
            } catch {}
            try {
                $counters = Get-CimInstance Win32_PerfFormattedData_GPUPerformanceCounters_GPUEngine -Filter "Name LIKE 'pid_$($desktop.Id)_%engtype_VideoDecode'"
                if ($counters) { $gpu = ($counters | Measure-Object -Property UtilizationPercentage -Sum).Sum }
            } catch {}
            $row = '{0:F1},{1:F1},{2:F1},{3:F2},{4},{5}' -f $clock.Elapsed.TotalSeconds, ($desktop.PrivateMemorySize64 / 1MB),
                ($desktop.WorkingSet64 / 1MB), $desktop.TotalProcessorTime.TotalSeconds, $gpu, $temp
            $row | Add-Content -Encoding ascii $record
            $next += 60
        }
        Start-Sleep -Seconds 2
    }
    if (!$consumer.HasExited) { throw 'The camera consumer timed out.' }
    $diagnostics.GetAwaiter().GetResult() | Set-Content -Encoding utf8 (Join-Path $log 'soak-ffmpeg.log')
    if ($consumer.ExitCode) { throw "FFmpeg camera consumption failed ($($consumer.ExitCode))." }
    Get-Content (Join-Path $log 'soak-progress.txt') -Tail 12
    Get-Content $record
} finally {
    if (!$consumer.HasExited) { $consumer.Kill(); $consumer.WaitForExit() }
    $consumer.Dispose()
}
