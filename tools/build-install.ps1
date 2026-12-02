<#
Builds the signed Release APK via tools\build-release.ps1 and installs it in parallel across all configured Android
devices via tools\android-device-install.ps1 (`adb install -r`, never uninstall, never `--force-queryable`).

Parameters:
  -InstallOnly            Skip building and install the existing Release APK onto reachable devices.
  -DryRun                 Implies -InstallOnly; discover devices and confirm ro.product.model without installing or
                          recording release\build-install-timings.jsonl.
  -Apk                    Optional override path to the APK to install.
  -DevicesFile            Optional path to devices JSON (defaults to $env:BAE_ANDROID_DEVICES_FILE or tools\devices.local.json).
  -AdbPath                Optional override path to adb.exe.
  -BuildScript            Optional override path to the Release build script (defaults to tools\build-release.ps1).
  -InstallTimeoutSeconds  Maximum wait time for parallel device installs (default 300 s).
#>
param(
    [switch]$InstallOnly,
    [switch]$DryRun,
    [string]$Apk = '',
    [string]$DevicesFile = '',
    [string]$AdbPath = '',
    [string]$BuildScript = '',
    [int]$InstallTimeoutSeconds = 300
)

if ($DryRun) { $InstallOnly = $true }
if ($InstallTimeoutSeconds -lt 1) { throw '-InstallTimeoutSeconds must be >= 1.' }

$ErrorActionPreference = 'Stop'
try { (Get-Process -Id $PID).PriorityClass = 'BelowNormal' } catch { }
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

# Prevent PowerShell 7 module paths inherited via wrappers from shadowing Windows PowerShell 5.1 built-in modules.
if ($PSVersionTable.PSVersion.Major -lt 6) {
    $windowsPowerShellPaths = @($env:PSModulePath -split ';' | Where-Object { $_ -match 'WindowsPowerShell' })
    if ($windowsPowerShellPaths.Count -eq 0) {
        $windowsPowerShellPaths = @(
            (Join-Path $env:ProgramFiles 'WindowsPowerShell/Modules'),
            (Join-Path $env:SystemRoot 'system32/WindowsPowerShell/v1.0/Modules')
        )
    }
    $env:PSModulePath = $windowsPowerShellPaths -join ';'
}

$repoRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$keepBuildLogs = 10
$results = New-Object 'System.Collections.Generic.List[object]'
$planned = New-Object 'System.Collections.Generic.List[string]'
$failed = $false

$runStarted = Get-Date
$runStartedIso = $runStarted.ToString('yyyy-MM-ddTHH:mm:sszzz')
$runTimer = [Diagnostics.Stopwatch]::StartNew()

$apkPathResolved = ''
$apkBytes = 0
$apkSha256 = ''
$apkTime = 'not built'
$devices = @()
$adbResolved = ''

$scratchRoot = Join-Path $repoRoot '.agent-scratch'
$logDirectory = Join-Path $scratchRoot ('build-install-' + $runStarted.ToString('yyyyMMdd-HHmmss-fff'))
New-Item -ItemType Directory -Path $logDirectory -Force | Out-Null
$powershell = Join-Path $PSHOME 'powershell.exe'

function Read-SharedText([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return '' }
    $stream = New-Object System.IO.FileStream(
        $Path,
        [System.IO.FileMode]::Open,
        [System.IO.FileAccess]::Read,
        ([System.IO.FileShare]::ReadWrite -bor [System.IO.FileShare]::Delete)
    )
    try {
        return (New-Object System.IO.StreamReader($stream, [System.Text.Encoding]::UTF8)).ReadToEnd()
    }
    finally {
        $stream.Dispose()
    }
}

function Invoke-Step([string]$Name, [scriptblock]$Action) {
    $stepStarted = (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')
    $timer = [Diagnostics.Stopwatch]::StartNew()
    $script:stepDetail = ''
    Write-Host ("`n=== {0} (startedAt={1}) ===" -f $Name, $stepStarted)
    try {
        & $Action
        $stepFinished = (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')
        $seconds = [math]::Round($timer.Elapsed.TotalSeconds, 1)
        $results.Add([pscustomobject]@{
            Step       = $Name
            Result     = 'OK'
            Seconds    = $seconds
            StartedAt  = $stepStarted
            FinishedAt = $stepFinished
            Detail     = $script:stepDetail
        })
        Write-Host ("--- {0} done in {1:N1} s (finishedAt={2}) ---" -f $Name, $seconds, $stepFinished) -ForegroundColor Green
    }
    catch {
        $stepFinished = (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')
        $seconds = [math]::Round($timer.Elapsed.TotalSeconds, 1)
        $results.Add([pscustomobject]@{
            Step       = $Name
            Result     = 'FAILED'
            Seconds    = $seconds
            StartedAt  = $stepStarted
            FinishedAt = $stepFinished
            Detail     = $_.Exception.Message
        })
        Write-Host ("FAILED [{0}] after {1:N1} s (finishedAt={2}): {3}" -f $Name, $seconds, $stepFinished, $_.Exception.Message) -ForegroundColor Red
        throw
    }
}

function Resolve-DefaultApkPath {
    $gradleFile = Join-Path $repoRoot 'app\build.gradle'
    if (-not (Test-Path -LiteralPath $gradleFile -PathType Leaf)) {
        throw "Missing app\build.gradle: $gradleFile"
    }
    $content = Read-SharedText $gradleFile
    $match = [regex]::Match($content, "versionName\s+['""]([^'""]+)['""]")
    if (-not $match.Success) {
        throw "Could not read versionName from $gradleFile"
    }
    $versionName = $match.Groups[1].Value
    return Join-Path $repoRoot ("release\bahamut-anime-enhancer-{0}.apk" -f $versionName)
}

function Read-DevicesConfig([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "Devices config not found: $Path. Copy tools\devices.example.json to tools\devices.local.json and configure your devices."
    }
    $raw = Read-SharedText $Path
    $parsed = $raw | ConvertFrom-Json
    $items = if ($parsed -is [System.Array]) {
        @($parsed)
    }
    elseif ($null -ne $parsed -and $null -ne $parsed.devices) {
        @($parsed.devices)
    }
    else {
        throw "Invalid devices config in ${Path}: expected an array or object with 'devices'."
    }
    if ($items.Count -eq 0) {
        throw "No devices configured in $Path."
    }

    $seenNames = @{}
    $normalized = New-Object 'System.Collections.Generic.List[object]'
    foreach ($entry in $items) {
        $devName = if ($null -ne $entry.name) { ([string]$entry.name).Trim() } else { '' }
        $devModel = if ($null -ne $entry.model) { ([string]$entry.model).Trim() } else { '' }
        if ([string]::IsNullOrWhiteSpace($devName) -or [string]::IsNullOrWhiteSpace($devModel)) {
            throw "Each device in $Path must specify non-empty 'name' and 'model'."
        }
        if ($seenNames.ContainsKey($devName)) {
            throw "Duplicate device name '$devName' in $Path."
        }
        $seenNames[$devName] = $true
        $addrList = @()
        if ($null -ne $entry.addresses) {
            $addrList = @($entry.addresses | ForEach-Object { ([string]$_).Trim() } | Where-Object { $_ })
        }
        $normalized.Add([pscustomobject]@{
            Name      = $devName
            Model     = $devModel
            Addresses = $addrList
        })
    }
    return ,($normalized.ToArray())
}

function Find-Adb([string]$OverridePath) {
    if (-not [string]::IsNullOrWhiteSpace($OverridePath)) {
        $full = [System.IO.Path]::GetFullPath($OverridePath)
        if (-not (Test-Path -LiteralPath $full -PathType Leaf)) {
            throw "adb.exe override not found: $full"
        }
        return $full
    }
    $command = Get-Command adb.exe -CommandType Application -ErrorAction SilentlyContinue
    if ($command) { return $command.Source }
    foreach ($root in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) {
        if ($root) {
            $candidate = Join-Path $root 'platform-tools\adb.exe'
            if (Test-Path -LiteralPath $candidate -PathType Leaf) { return $candidate }
        }
    }
    throw 'adb.exe not found on PATH or in Android SDK platform-tools.'
}

# Start adb daemon once before spawning parallel device workers so they do not race to launch adb.exe.
function Start-AdbServer([string]$Adb) {
    $out = Join-Path $logDirectory 'adb-start-server.log'
    $err = "$out.err"
    $process = Start-Process -FilePath $Adb -ArgumentList 'start-server' -NoNewWindow -PassThru -RedirectStandardOutput $out -RedirectStandardError $err
    $null = $process.Handle
    if (-not $process.WaitForExit(15000)) {
        Stop-Process -Id $process.Id -Force -ErrorAction SilentlyContinue
        throw 'adb start-server did not finish within 15 s.'
    }
    $process.WaitForExit()
    if ($process.ExitCode -ne 0) {
        $detail = ((@((Read-SharedText $out), (Read-SharedText $err)) | Where-Object { $_ }) -join ' ').Trim()
        throw "adb start-server failed ($($process.ExitCode)): $detail"
    }
}

function Invoke-ReleaseBuildStep([string]$ScriptPath) {
    if (-not (Test-Path -LiteralPath $ScriptPath -PathType Leaf)) {
        throw "Missing build script: $ScriptPath"
    }
    $out = Join-Path $logDirectory 'build-release.log'
    $err = "$out.err"
    $started = Get-Date
    Write-Host ("Release build started: {0}; log {1}" -f $ScriptPath, $out)
    $arguments = '-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "{0}"' -f $ScriptPath
    $buildProc = Start-Process -FilePath $powershell -ArgumentList $arguments -WorkingDirectory $repoRoot -NoNewWindow -PassThru -RedirectStandardOutput $out -RedirectStandardError $err
    $null = $buildProc.Handle
    while (-not $buildProc.WaitForExit(60000)) {
        Write-Host ("Build still running... elapsed {0:N0} s; log {1}" -f ((Get-Date) - $started).TotalSeconds, $out)
    }
    $buildProc.WaitForExit()
    $outText = Read-SharedText $out
    $errText = Read-SharedText $err
    $combined = ((@($outText, $errText) | Where-Object { $_ }) -join "`n")
    if ($buildProc.ExitCode -ne 0) {
        $tail = @($combined -split '\r?\n' | Where-Object { $_ -ne '' } | Select-Object -Last 35)
        foreach ($line in $tail) { Write-Host $line }
        throw "Release build exited $($buildProc.ExitCode); see $out and $err"
    }
    if ($combined -match '(?i)signing with the debug key') {
        throw "Release build fell back to the debug key (forbidden by project policy); see $out"
    }
    $script:stepDetail = "script=$([System.IO.Path]::GetFileName($ScriptPath)); log=$out"
}

function Start-DeviceInstall($Device, [string]$ApkFile, [string]$Adb) {
    $deviceScript = Join-Path $PSScriptRoot 'android-device-install.ps1'
    $result = Join-Path $logDirectory ("install-{0}.json" -f $Device.Name)
    $log = Join-Path $logDirectory ("install-{0}.log" -f $Device.Name)
    $addresses = ($Device.Addresses -join ',')

    $argParts = @(
        '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass',
        '-File', ('"' + $deviceScript + '"'),
        '-Name', ('"' + $Device.Name + '"'),
        '-Model', ('"' + $Device.Model + '"'),
        '-AdbPath', ('"' + $Adb + '"'),
        '-ResultPath', ('"' + $result + '"')
    )
    if (-not [string]::IsNullOrWhiteSpace($addresses)) {
        $argParts += @('-Addresses', ('"' + $addresses + '"'))
    }
    if (-not [string]::IsNullOrWhiteSpace($ApkFile)) {
        $argParts += @('-Apk', ('"' + $ApkFile + '"'))
    }
    if ($DryRun) {
        $argParts += '-DryRun'
    }
    $arguments = $argParts -join ' '
    $proc = Start-Process -FilePath $powershell -ArgumentList $arguments -NoNewWindow -PassThru -RedirectStandardOutput $log -RedirectStandardError "$log.err"
    $null = $proc.Handle
    return $proc
}

function Clear-OldBuildLogs {
    if (-not (Test-Path -LiteralPath $scratchRoot -PathType Container)) { return }
    $oldDirs = Get-ChildItem -LiteralPath $scratchRoot -Directory -Filter 'build-install-*' -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -Skip $keepBuildLogs
    foreach ($dir in $oldDirs) {
        Remove-Item -LiteralPath $dir.FullName -Recurse -Force -ErrorAction SilentlyContinue
    }
}

$buildStepName = 'Build signed Release APK'
$preflightStepName = 'Release APK + adb preflight'
$installStepName = if ($DryRun) { 'Android device discovery (dry run, parallel)' } else { 'Android installs (parallel)' }

if (-not $InstallOnly) { $planned.Add($buildStepName) }
$planned.Add($preflightStepName)
$planned.Add($installStepName)

Push-Location -LiteralPath $repoRoot
try {
    Write-Host ("[START] build-install startedAt={0} installOnly={1} dryRun={2}" -f $runStartedIso, [bool]$InstallOnly, [bool]$DryRun)

    if (-not $InstallOnly) {
        $resolvedBuildScript = if ([string]::IsNullOrWhiteSpace($BuildScript)) {
            Join-Path $PSScriptRoot 'build-release.ps1'
        }
        else {
            [System.IO.Path]::GetFullPath($BuildScript)
        }
        Invoke-Step $buildStepName { Invoke-ReleaseBuildStep $resolvedBuildScript }
    }

    Invoke-Step $preflightStepName {
        $script:apkPathResolved = if ([string]::IsNullOrWhiteSpace($Apk)) {
            Resolve-DefaultApkPath
        }
        else {
            [System.IO.Path]::GetFullPath($Apk)
        }
        if (-not $DryRun) {
            if (-not (Test-Path -LiteralPath $script:apkPathResolved -PathType Leaf)) {
                throw "Missing APK: $($script:apkPathResolved)"
            }
            $apkItem = Get-Item -LiteralPath $script:apkPathResolved
            if ($apkItem.Length -le 0) {
                throw "Empty APK: $($script:apkPathResolved)"
            }
            $script:apkBytes = [long]$apkItem.Length
            $script:apkSha256 = (Get-FileHash -LiteralPath $script:apkPathResolved -Algorithm SHA256).Hash
            $script:apkTime = [TimeZoneInfo]::ConvertTimeBySystemTimeZoneId($apkItem.LastWriteTimeUtc, 'Taipei Standard Time').ToString('yyyy-MM-ddTHH:mm:ss+08:00')
        }

        $resolvedDevicesFile = if (-not [string]::IsNullOrWhiteSpace($DevicesFile)) {
            [System.IO.Path]::GetFullPath($DevicesFile)
        }
        elseif (-not [string]::IsNullOrWhiteSpace($env:BAE_ANDROID_DEVICES_FILE)) {
            [System.IO.Path]::GetFullPath($env:BAE_ANDROID_DEVICES_FILE)
        }
        else {
            Join-Path $PSScriptRoot 'devices.local.json'
        }
        $script:devices = Read-DevicesConfig $resolvedDevicesFile
        $script:adbResolved = Find-Adb $AdbPath
        Start-AdbServer $script:adbResolved

        $newLabel = if ($DryRun) {
            "Android device discovery (dry run, $($script:devices.Count) devices, parallel)"
        }
        else {
            "Android installs ($($script:devices.Count) devices, parallel)"
        }
        $idx = $planned.IndexOf($installStepName)
        if ($idx -ge 0) { $planned[$idx] = $newLabel }
        $script:installStepName = $newLabel
        foreach ($d in $script:devices) {
            $planned.Add("Android install $($d.Name) [model $($d.Model)]")
        }

        $apkLabel = if ($DryRun) { 'dry-run' } else { "{0:N0} bytes" -f $script:apkBytes }
        $script:stepDetail = "devices=$($script:devices.Count); apk=$apkLabel; adb=$($script:adbResolved)"
    }

    Invoke-Step $installStepName {
        $processes = @{}
        foreach ($device in $devices) {
            $processes[$device.Name] = Start-DeviceInstall $device $apkPathResolved $adbResolved
        }

        $deadline = (Get-Date).AddSeconds($InstallTimeoutSeconds)
        while ($true) {
            $running = @($processes.Values | Where-Object { -not $_.HasExited })
            if ($running.Count -eq 0) { break }
            if ((Get-Date) -gt $deadline) {
                foreach ($proc in $running) {
                    Stop-Process -Id $proc.Id -Force -ErrorAction SilentlyContinue
                }
                break
            }
            Start-Sleep -Milliseconds 400
        }
        foreach ($proc in $processes.Values) {
            if ($proc.HasExited) { $null = $proc.WaitForExit(1000) }
        }

        $failedDevices = @()
        $absentDevices = @()
        $okDevices = @()

        foreach ($device in $devices) {
            $stepTitle = "Android install $($device.Name) [model $($device.Model)]"
            $resultPath = Join-Path $logDirectory ("install-{0}.json" -f $device.Name)
            $result = if (Test-Path -LiteralPath $resultPath -PathType Leaf) {
                (Read-SharedText $resultPath) | ConvertFrom-Json
            }
            else {
                $null
            }
            $status = if ($result) { $result.result } else { 'FAILED' }
            $seconds = if ($result) { [double]$result.seconds } else { 0.0 }
            $devStart = if ($result -and $result.startedAt) { $result.startedAt } else { $runStartedIso }
            $devFinish = if ($result -and $result.finishedAt) { $result.finishedAt } else { (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz') }
            $detail = if ($result) { $result.detail } else { "no result file (timed out or crashed); see $logDirectory\install-$($device.Name).log" }
            $transport = if ($result) { $result.transport } else { $null }

            $results.Add([pscustomobject]@{
                Step       = $stepTitle
                Result     = $status
                Seconds    = $seconds
                StartedAt  = $devStart
                FinishedAt = $devFinish
                Detail     = $detail
                Transport  = $transport
            })

            if ($status -eq 'UNREACHABLE') {
                $absentDevices += $device.Name
            }
            elseif ($status -in @('OK', 'FOUND')) {
                $okDevices += $device.Name
            }
            else {
                $failedDevices += $device.Name
            }

            Write-Host ("{0,-8} {1,-11} {2,6:N1} s  {3}" -f $device.Name, $status, $seconds, $detail)
            if ($result) {
                Write-Host ("           {0}; {1}" -f $result.devicesList, $result.mdns)
                foreach ($candidate in @($result.candidates)) {
                    Write-Host ("           {0,-22} {1,-6} {2,5:N2}-{3,5:N2} s  {4}  [{5}]" -f $candidate.address, $candidate.source, [double]$candidate.start, [double]$candidate.end, $candidate.outcome, $candidate.log)
                }
            }
        }

        if ($absentDevices.Count -gt 0) {
            Write-Host ("  not on the network (offline): {0}" -f ($absentDevices -join ', '))
        }
        $script:stepDetail = "ok=$($okDevices.Count); unreachable=$($absentDevices.Count); failed=$($failedDevices.Count)"
        if ($failedDevices.Count -gt 0) {
            throw "Install failed on: $($failedDevices -join ', ')"
        }
    }
}
catch {
    $failed = $true
}
finally {
    $runFinished = Get-Date
    $runFinishedIso = $runFinished.ToString('yyyy-MM-ddTHH:mm:sszzz')
    $totalSeconds = [math]::Round($runTimer.Elapsed.TotalSeconds, 1)

    foreach ($name in $planned) {
        if (-not ($results | Where-Object { $_.Step -eq $name })) {
            $results.Add([pscustomobject]@{
                Step       = $name
                Result     = 'NOT RUN'
                Seconds    = 0.0
                StartedAt  = $runFinishedIso
                FinishedAt = $runFinishedIso
                Detail     = 'Stopped after an earlier failure'
            })
        }
    }

    Write-Host ("`n=== Final summary (total {0:N1} s) ===" -f $totalSeconds)
    $results | Select-Object Step, Result, Seconds, Detail | Format-Table -AutoSize -Wrap | Out-Host
    if ($apkPathResolved) {
        Write-Host ("APK: {0} ({1:N0} bytes, modified {2})" -f $apkPathResolved, $apkBytes, $apkTime)
        if ($apkSha256) { Write-Host ("SHA-256: {0}" -f $apkSha256) }
    }
    Write-Host ("Logs: {0}" -f $logDirectory)

    Clear-OldBuildLogs

    $summaryObject = [pscustomobject]@{
        startedAt    = $runStartedIso
        finishedAt   = $runFinishedIso
        totalSeconds = $totalSeconds
        failed       = $failed
        installOnly  = [bool]$InstallOnly
        dryRun       = [bool]$DryRun
        apk          = $apkPathResolved
        apkBytes     = $apkBytes
        apkSha256    = $apkSha256
        apkTime      = $apkTime
        steps        = @($results | ForEach-Object {
            $row = [pscustomobject]@{
                step       = $_.Step
                result     = $_.Result
                seconds    = $_.Seconds
                startedAt  = $_.StartedAt
                finishedAt = $_.FinishedAt
                detail     = $_.Detail
            }
            if ($_.PSObject.Properties['Transport'] -and $_.Transport) {
                $row | Add-Member -NotePropertyName transport -NotePropertyValue $_.Transport
            }
            $row
        })
    }

    [System.IO.File]::WriteAllText(
        (Join-Path $logDirectory 'summary.json'),
        ($summaryObject | ConvertTo-Json -Depth 5),
        [System.Text.UTF8Encoding]::new($false)
    )

    if (-not $DryRun) {
        $releaseDir = Join-Path $repoRoot 'release'
        if (-not (Test-Path -LiteralPath $releaseDir -PathType Container)) {
            New-Item -ItemType Directory -Path $releaseDir -Force | Out-Null
        }
        $timingsPath = Join-Path $releaseDir 'build-install-timings.jsonl'
        $jsonLine = ($summaryObject | ConvertTo-Json -Depth 5 -Compress) + "`n"
        [System.IO.File]::AppendAllText($timingsPath, $jsonLine, [System.Text.UTF8Encoding]::new($false))
    }

    $endStatus = if ($failed) { 'FAILED' } else { 'OK' }
    Write-Host ("[END] build-install status={0} startedAt={1} finishedAt={2} totalSeconds={3:N1}" -f $endStatus, $runStartedIso, $runFinishedIso, $totalSeconds)

    Pop-Location
}

if ($failed) { exit 1 }
exit 0
