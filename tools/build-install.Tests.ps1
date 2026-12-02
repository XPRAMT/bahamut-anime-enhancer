<#
PowerShell 5.1 integration test suite for tools\build-install.ps1 and tools\android-device-install.ps1.
All builds, adb calls, and device configs run in an isolated %TEMP% fixture (never touching real devices or release keys).
#>
$ErrorActionPreference = 'Stop'
$suiteTimer = [Diagnostics.Stopwatch]::StartNew()
$suiteStarted = (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')
Write-Host ("[START] build-install.Tests startedAt={0}" -f $suiteStarted)

$repoTools = $PSScriptRoot
$scriptNames = @('android-device-install.ps1', 'build-install.ps1', 'build-install.Tests.ps1')

# 1. PowerShell AST syntax verification across all parallel install scripts.
foreach ($name in $scriptNames) {
    $path = Join-Path $repoTools $name
    $tokens = $null
    $errors = $null
    $null = [System.Management.Automation.Language.Parser]::ParseFile($path, [ref]$tokens, [ref]$errors)
    if ($errors.Count -gt 0) {
        $msg = ($errors | ForEach-Object { "$($_.Extent.StartLineNumber): $($_.Message)" }) -join '; '
        throw "AST syntax errors in ${name}: $msg"
    }
}
Write-Host 'PASS: PowerShell AST syntax check (3 scripts, 0 errors)'

$fixture = Join-Path ([System.IO.Path]::GetTempPath()) ('bae-build-install-tests-' + [Guid]::NewGuid().ToString('N'))
$fixtureTools = Join-Path $fixture 'tools'
New-Item -ItemType Directory -Path $fixtureTools -Force | Out-Null
New-Item -ItemType Directory -Path (Join-Path $fixture 'app') -Force | Out-Null

$envNames = @(
    'FAKE_ADB_CALLS', 'FAKE_ADB_ARGS', 'FAKE_ADB_FAIL', 'FAKE_ADB_USB',
    'FAKE_ADB_MDNS', 'FAKE_ADB_REUSE', 'FAKE_BUILD_FAIL', 'FAKE_BUILD_DEBUGKEY'
)
$savedEnv = @{}
foreach ($n in $envNames) { $savedEnv[$n] = [Environment]::GetEnvironmentVariable($n) }

try {
    foreach ($name in @('android-device-install.ps1', 'build-install.ps1')) {
        Copy-Item -LiteralPath (Join-Path $repoTools $name) -Destination (Join-Path $fixtureTools $name) -Force
    }
    [System.IO.File]::WriteAllText(
        (Join-Path $fixture 'app\build.gradle'),
        "android { defaultConfig { versionName '1.0.0' } }`n",
        [System.Text.UTF8Encoding]::new($false)
    )

    $devicesObj = @{
        devices = @(
            @{ name = 'NX809J'; model = 'NX809J'; addresses = @('192.0.2.10:5555', '198.51.100.10:5555') },
            @{ name = 'liuqin'; model = '23046RP50C'; addresses = @('192.0.2.92:5555') }
        )
    }
    $devicesJsonPath = Join-Path $fixtureTools 'devices.test.json'
    [System.IO.File]::WriteAllText(
        $devicesJsonPath,
        ($devicesObj | ConvertTo-Json -Depth 4),
        [System.Text.UTF8Encoding]::new($false)
    )

    # Compile fake adb.exe in %TEMP% fixture.
    $fakeAdb = Join-Path $fixture 'adb.exe'
    $adbCode = @'
using System;
using System.IO;
using System.Threading;

public class FakeAdb {
  static string Env(string name) { return Environment.GetEnvironmentVariable(name) ?? ""; }

  static string ModelOf(string serial) {
    if (serial == "USBSER_NX") return "NX809J";
    if (serial.StartsWith("198.51.100.77:")) return "NX809J";
    if (serial.StartsWith("192.0.2.10:") || serial.StartsWith("198.51.100.10:")) {
      return Env("FAKE_ADB_REUSE") == "1" ? "WRONG_MODEL" : "NX809J";
    }
    if (serial.StartsWith("192.0.2.92:")) return "23046RP50C";
    return "unknown";
  }

  static void AppendLineSafe(string path, string mutexName, string line) {
    if (string.IsNullOrEmpty(path)) return;
    using (var gate = new Mutex(false, mutexName)) {
      gate.WaitOne();
      try { File.AppendAllText(path, line + "\n"); }
      finally { gate.ReleaseMutex(); }
    }
  }

  public static int Main(string[] args) {
    AppendLineSafe(Env("FAKE_ADB_ARGS"), "BaeBuildInstallTestsArgs", string.Join(" ", args));
    if (args.Length == 0) return 0;
    if (args[0] == "start-server") return 0;

    if (args[0] == "devices") {
      Console.WriteLine("List of devices attached");
      if (Env("FAKE_ADB_USB") == "1") {
        Console.WriteLine("USBSER_NX              device usb:1-1 product:nx model:NX809J device:nx transport_id:9");
      }
      return 0;
    }

    if (args[0] == "mdns") {
      Console.WriteLine("List of discovered mdns services");
      if (Env("FAKE_ADB_MDNS") == "1") {
        Console.WriteLine("adb-nx-connect   _adb-tls-connect._tcp   198.51.100.77:37123");
        Console.WriteLine("adb-nx-pairing   _adb-tls-pairing._tcp   198.51.100.99:44444");
      }
      return 0;
    }

    if (args[0] == "connect" && args.Length > 1) {
      if (args[1].StartsWith("198.51.100.99:")) {
        Console.Error.WriteLine("ERROR: pairing service must be skipped");
        return 1;
      }
      if (Env("FAKE_ADB_MDNS") == "1" && (args[1].StartsWith("192.0.2.10:") || args[1].StartsWith("198.51.100.10:"))) {
        Console.WriteLine("cannot connect to " + args[1]);
        return 1;
      }
      if (Env("FAKE_ADB_USB") == "1" && (args[1].StartsWith("192.0.2.10:") || args[1].StartsWith("198.51.100.10:"))) {
        Thread.Sleep(250);
      }
      Console.WriteLine("connected to " + args[1]);
      return 0;
    }

    if (args[0] == "-s" && args.Length > 2) {
      string model = ModelOf(args[1]);
      if (args[2] == "shell") {
        Console.WriteLine(model);
        return 0;
      }
      if (args[2] == "install") {
        AppendLineSafe(Env("FAKE_ADB_CALLS"), "BaeBuildInstallTestsCalls", model + "@" + args[1]);
        if (Env("FAKE_ADB_FAIL") == "1" && model == "NX809J") {
          Console.WriteLine("Failure [TEST]");
          return 1;
        }
        Console.WriteLine("Success");
        return 0;
      }
    }
    return 1;
  }
}
'@
    Add-Type -TypeDefinition $adbCode -OutputAssembly $fakeAdb -OutputType ConsoleApplication

    # Fake build-release.ps1 that produces the expected release APK or tests failure/debug-key guard.
    $fakeBuildScript = Join-Path $fixtureTools 'fake-build-release.ps1'
    $fakeBuildLines = @(
        '$ErrorActionPreference = ''Stop'''
        'if ($env:FAKE_BUILD_FAIL -eq ''1'') { Write-Error ''Simulated build error''; exit 7 }'
        'if ($env:FAKE_BUILD_DEBUGKEY -eq ''1'') { Write-Warning ''No release keystore found: signing with the debug key.''; exit 0 }'
        'Write-Output ''Signing with the release key (alias anime theme key).'''
        '$outDir = Join-Path (Split-Path -Parent $PSScriptRoot) ''release'''
        'New-Item -ItemType Directory -Path $outDir -Force | Out-Null'
        '$apk = Join-Path $outDir ''bahamut-anime-enhancer-1.0.0.apk'''
        '[System.IO.File]::WriteAllText($apk, ''fake-signed-release-apk'', [System.Text.UTF8Encoding]::new($false))'
        'exit 0'
    )
    [System.IO.File]::WriteAllText($fakeBuildScript, ($fakeBuildLines -join "`n") + "`n", [System.Text.UTF8Encoding]::new($true))

    $env:FAKE_ADB_CALLS = Join-Path $fixture 'calls.txt'
    $env:FAKE_ADB_ARGS = Join-Path $fixture 'args.txt'
    $powershell = Join-Path $PSHOME 'powershell.exe'
    $timingsPath = Join-Path $fixture 'release\build-install-timings.jsonl'

    $scenarios = @(
        @{ Name = 'success';           Exit = 0; Models = '23046RP50C,NX809J'; Args = @() },
        @{ Name = 'usb-transport';     Exit = 0; Models = '23046RP50C,NX809J'; Args = @('-InstallOnly') },
        @{ Name = 'mdns-discovery';    Exit = 0; Models = '23046RP50C,NX809J'; Args = @('-InstallOnly') },
        @{ Name = 'address-reused';    Exit = 0; Models = '23046RP50C';        Args = @('-InstallOnly') },
        @{ Name = 'dry-run';           Exit = 0; Models = '';                  Args = @('-DryRun') },
        @{ Name = 'install-failure';   Exit = 1; Models = '23046RP50C,NX809J'; Args = @('-InstallOnly') },
        @{ Name = 'build-failure';     Exit = 1; Models = '';                  Args = @() },
        @{ Name = 'debug-key-fallback';Exit = 1; Models = '';                  Args = @() }
    )

    foreach ($sc in $scenarios) {
        $name = $sc.Name
        $env:FAKE_ADB_FAIL = if ($name -eq 'install-failure') { '1' } else { '0' }
        $env:FAKE_ADB_USB = if ($name -eq 'usb-transport') { '1' } else { '0' }
        $env:FAKE_ADB_MDNS = if ($name -eq 'mdns-discovery') { '1' } else { '0' }
        $env:FAKE_ADB_REUSE = if ($name -eq 'address-reused') { '1' } else { '0' }
        $env:FAKE_BUILD_FAIL = if ($name -eq 'build-failure') { '1' } else { '0' }
        $env:FAKE_BUILD_DEBUGKEY = if ($name -eq 'debug-key-fallback') { '1' } else { '0' }

        foreach ($f in @($env:FAKE_ADB_CALLS, $env:FAKE_ADB_ARGS)) {
            if (Test-Path -LiteralPath $f) { Remove-Item -LiteralPath $f -Force }
        }

        $timingsCountBefore = if (Test-Path -LiteralPath $timingsPath) {
            @(Get-Content -LiteralPath $timingsPath -Encoding UTF8).Count
        } else { 0 }

        $runLog = Join-Path $fixture ("run-{0}.log" -f $name)
        $argList = @(
            '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass',
            '-File', ('"' + (Join-Path $fixtureTools 'build-install.ps1') + '"'),
            '-DevicesFile', ('"' + $devicesJsonPath + '"'),
            '-AdbPath', ('"' + $fakeAdb + '"'),
            '-BuildScript', ('"' + $fakeBuildScript + '"')
        ) + @($sc.Args)

        $timer = [Diagnostics.Stopwatch]::StartNew()
        $proc = Start-Process -FilePath $powershell -ArgumentList ($argList -join ' ') -NoNewWindow -PassThru -RedirectStandardOutput $runLog -RedirectStandardError "$runLog.err"
        $null = $proc.Handle
        $proc.WaitForExit()
        $exit = $proc.ExitCode
        $elapsed = [math]::Round($timer.Elapsed.TotalSeconds, 1)

        $outText = [System.IO.File]::ReadAllText($runLog)
        $errText = [System.IO.File]::ReadAllText("$runLog.err")
        $combined = $outText + "`n" + $errText

        if (($exit -eq 0) -ne ($sc.Exit -eq 0)) {
            Write-Host $combined
            throw "Scenario [$name] returned exit $exit, expected $($sc.Exit)"
        }

        $calls = @(if (Test-Path -LiteralPath $env:FAKE_ADB_CALLS) { Get-Content -LiteralPath $env:FAKE_ADB_CALLS })
        $models = (@($calls | ForEach-Object { ($_ -split '@')[0] } | Sort-Object)) -join ','
        if ($models -ne $sc.Models) {
            Write-Host $combined
            throw "Scenario [$name] installed [$($calls -join ', ')], expected models [$($sc.Models)]"
        }

        # Enforce zero uninstall / --force-queryable across all adb invocations.
        $allArgs = @(if (Test-Path -LiteralPath $env:FAKE_ADB_ARGS) { Get-Content -LiteralPath $env:FAKE_ADB_ARGS })
        foreach ($argLine in $allArgs) {
            if ($argLine -match '\buninstall\b' -or $argLine -match '--force-queryable') {
                throw "Scenario [$name] issued forbidden adb flag/command: $argLine"
            }
        }

        if ($name -eq 'success') {
            if ($combined -notmatch '\[END\] build-install status=OK') {
                throw "Scenario [success] missing explicit [END] status=OK signal"
            }
            $lines = @(Get-Content -LiteralPath $timingsPath -Encoding UTF8)
            $last = $lines[-1] | ConvertFrom-Json
            if ($last.startedAt -notmatch '[+-]\d{2}:\d{2}$' -or $last.finishedAt -notmatch '[+-]\d{2}:\d{2}$') {
                throw "Timings record missing timezone offset: $($last.startedAt) / $($last.finishedAt)"
            }
        }
        elseif ($name -eq 'usb-transport') {
            if (-not ($calls -contains 'NX809J@USBSER_NX')) {
                throw "USB transport USBSER_NX was not chosen: $($calls -join ', ')"
            }
        }
        elseif ($name -eq 'mdns-discovery') {
            if (-not ($calls -contains 'NX809J@198.51.100.77:37123')) {
                throw "mDNS address 198.51.100.77:37123 was not used: $($calls -join ', ')"
            }
            if ($allArgs -match '198\.51\.100\.99:44444') {
                throw "Pairing mDNS service 198.51.100.99:44444 should have been skipped"
            }
        }
        elseif ($name -eq 'address-reused') {
            if ($calls -match '192\.0\.2\.10|198\.51\.100\.10') {
                throw "Installed on a reused address with mismatched model: $($calls -join ', ')"
            }
        }
        elseif ($name -eq 'dry-run') {
            $timingsCountAfter = if (Test-Path -LiteralPath $timingsPath) {
                @(Get-Content -LiteralPath $timingsPath -Encoding UTF8).Count
            } else { 0 }
            if ($timingsCountAfter -ne $timingsCountBefore) {
                throw "DryRun wrote to timings.jsonl ($timingsCountBefore -> $timingsCountAfter)"
            }
            if ($combined -notmatch 'FOUND') {
                throw "DryRun output did not report FOUND"
            }
        }
        elseif ($name -eq 'debug-key-fallback') {
            if ($combined -notmatch 'debug key') {
                throw "Debug key fallback was not rejected with clear message"
            }
        }

        Write-Host ("PASS: {0} (exit={1}, {2:N1} s) [{3}]" -f $name, $exit, $elapsed, ($calls -join ', '))
    }

    $suiteElapsed = [math]::Round($suiteTimer.Elapsed.TotalSeconds, 1)
    $suiteFinished = (Get-Date).ToString('yyyy-MM-ddTHH:mm:sszzz')
    Write-Host ("[END] build-install.Tests PASS totalSeconds={0:N1} finishedAt={1}" -f $suiteElapsed, $suiteFinished)
}
finally {
    foreach ($n in $envNames) { [Environment]::SetEnvironmentVariable($n, $savedEnv[$n]) }
    if (Test-Path -LiteralPath $fixture) {
        Remove-Item -LiteralPath $fixture -Recurse -Force -ErrorAction SilentlyContinue
    }
}
exit 0
