# Native Windows build driver for DiskSpace:
#   1. Auto-discovers Visual Studio C++ tools (via vswhere, with VS 2022 path fallbacks) and loads vcvars64.bat.
#   2. Auto-discovers Oracle GraalVM for JDK 25 (via -GraalHome, C:\Java\JDKs\graalvm-jdk-25*, or GRAALVM_HOME).
#   3. Runs `mvn -B -Pnative -DskipTests clean package` (or `-Pnative,native-console` when -Console is set).
#   4. Stages target\native\DiskSpace.exe into installer\diskspace.exe (unless -Console is set).
#   5. Optionally compiles the Inno Setup installer (-BuildInstaller).
#
# Usage:
#   .\scripts\build-native.ps1
#   .\scripts\build-native.ps1 -BuildInstaller
#   .\scripts\build-native.ps1 -Console

[CmdletBinding()]
param(
    [switch]$BuildInstaller,
    [switch]$Console,
    [string]$GraalHome,
    [string]$Iscc
)

# Use 'Continue' (not 'Stop'): Maven and native-image both write progress to stderr,
# and with $ErrorActionPreference = 'Stop' PowerShell treats every native-process stderr
# line as a terminating error. Check $LASTEXITCODE explicitly after external commands.
$ErrorActionPreference = 'Continue'

# Run from the repo root no matter where the user invoked the script from.
Set-Location (Join-Path $PSScriptRoot '..')

# ── 1. Locate Visual Studio C++ environment ──────────────────────────────────
$vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
$vcvars = $null
if (Test-Path $vswhere) {
    $vsInstall = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath | Select-Object -First 1
    if ($vsInstall) {
        $candidate = Join-Path $vsInstall 'VC\Auxiliary\Build\vcvars64.bat'
        if (Test-Path $candidate) {
            $vcvars = $candidate
        }
    }
}
if (-not $vcvars) {
    $vcvarsCandidates = @(
        'C:\Program Files\Microsoft Visual Studio\2022\Community\VC\Auxiliary\Build\vcvars64.bat',
        'C:\Program Files\Microsoft Visual Studio\2022\Professional\VC\Auxiliary\Build\vcvars64.bat',
        'C:\Program Files\Microsoft Visual Studio\2022\Enterprise\VC\Auxiliary\Build\vcvars64.bat',
        'C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat'
    )
    $vcvars = $vcvarsCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $vcvars) {
    Write-Host "Could not locate vcvars64.bat via vswhere.exe or standard Visual Studio 2022 locations." -ForegroundColor Red
    Write-Host "Install Visual Studio (2022 or newer) with the 'Desktop development with C++' workload." -ForegroundColor Yellow
    exit 1
}

# ── 2. Locate GraalVM 25 ─────────────────────────────────────────────────────
$graalPath = $null
if ($GraalHome) {
    if (-not (Test-Path (Join-Path $GraalHome 'bin\native-image.cmd'))) {
        Write-Host "native-image.cmd not found under -GraalHome '$GraalHome'." -ForegroundColor Red
        exit 1
    }
    $graalPath = $GraalHome
}
if (-not $graalPath -and (Test-Path 'C:\Java\JDKs')) {
    $graal = Get-ChildItem 'C:\Java\JDKs' -Directory -Filter 'graalvm-jdk-25*' -ErrorAction SilentlyContinue |
             Sort-Object {
                 if ($_.Name -match '^graalvm-jdk-([0-9]+(?:\.[0-9]+)*)(?:\+([0-9]+(?:\.[0-9]+)*))?') {
                     $parts = @($Matches[1].Split('.') | ForEach-Object { [int]$_ })
                     while ($parts.Count -lt 4) { $parts += 0 }
                     $builds = @(if ($Matches[2]) { $Matches[2].Split('.') | ForEach-Object { [int]$_ } } else { 0, 0 })
                     while ($builds.Count -lt 2) { $builds += 0 }
                     '{0:D4}.{1:D4}.{2:D4}.{3:D4}+{4:D4}.{5:D4}' -f $parts[0], $parts[1], $parts[2], $parts[3], $builds[0], $builds[1]
                 } else {
                     $_.Name
                 }
             } -Descending |
             Select-Object -First 1
    if ($graal) {
        $graalPath = $graal.FullName
    }
}
if (-not $graalPath -and $env:GRAALVM_HOME -and (Test-Path (Join-Path $env:GRAALVM_HOME 'bin\native-image.cmd'))) {
    $graalPath = $env:GRAALVM_HOME
}
if (-not $graalPath) {
    Write-Host "No GraalVM 25 install found (checked -GraalHome, C:\Java\JDKs\graalvm-jdk-25*, and `$env:GRAALVM_HOME)." -ForegroundColor Red
    Write-Host "Install Oracle GraalVM for JDK 25 from:" -ForegroundColor Yellow
    Write-Host "  https://www.oracle.com/java/technologies/downloads/#graalvmjava25" -ForegroundColor Yellow
    Write-Host "Extract under C:\Java\JDKs\ or set GRAALVM_HOME." -ForegroundColor Yellow
    exit 1
}
Write-Host "Found GraalVM at $graalPath"

$releaseFile = Join-Path $graalPath 'release'
if (Test-Path $releaseFile) {
    $releaseText = Get-Content -Raw $releaseFile -ErrorAction SilentlyContinue
    if ($releaseText -match 'JAVA_VERSION="([0-9]+(?:\.[0-9]+)*)[^"]*"') {
        $verParts = @($Matches[1].Split('.') | ForEach-Object { [int]$_ })
        while ($verParts.Count -lt 3) { $verParts += 0 }
        if ([version]::new($verParts[0], $verParts[1], $verParts[2]) -lt [version]::new(25, 0, 5)) {
            Write-Warning "GraalVM $($Matches[1]) is older than 25.0.5 and lacks the MemorySegment optimization used by JavaFX Marlin (Canvas animations will be slower). Upgrade to Oracle GraalVM 25.0.5.1 or newer."
        }
    }
}

Write-Host "Loading Visual Studio x64 build environment ($vcvars)..."
$lines = & cmd /d /c "`"$vcvars`" >nul && set"
foreach ($line in $lines) {
    if ($line -match '^([^=]+)=(.*)$') {
        Set-Item -Path "env:$($Matches[1])" -Value $Matches[2]
    }
}

$env:JAVA_HOME    = $graalPath
$env:GRAALVM_HOME = $graalPath
$env:PATH         = "$graalPath\bin;$env:PATH"

Write-Host "=== JAVA_HOME=$env:JAVA_HOME ==="
& "$graalPath\bin\java.exe" -version
Write-Host "=== native-image ==="
& "$graalPath\bin\native-image.cmd" --version

# ── 3. Build GraalVM Native Image ────────────────────────────────────────────
[xml]$pom = Get-Content 'pom.xml'
$version = $pom.project.version
$profiles = if ($Console) { 'native,native-console' } else { 'native' }

Write-Host "=== Building DiskSpace ($version, profiles: $profiles) ==="
& mvn -B "-P$profiles" -DskipTests clean package
if ($LASTEXITCODE -ne 0) {
    Write-Host "Maven native build failed (exit $LASTEXITCODE)" -ForegroundColor Red
    exit $LASTEXITCODE
}

# ── 4. Stage target\native\DiskSpace.exe into installer\diskspace.exe ────────
$builtExe = 'target\native\DiskSpace.exe'
if (-not (Test-Path $builtExe)) {
    Write-Host "Expected native executable not found at $builtExe." -ForegroundColor Red
    exit 1
}

if (-not $Console) {
    Copy-Item -Force $builtExe 'installer\diskspace.exe'
    Write-Host "Staged native binary: installer\diskspace.exe"
}
else {
    Write-Host "Console-subsystem debug binary built at $builtExe (not staged into installer\diskspace.exe)." -ForegroundColor Yellow
}

# ── 5. Optional local Inno Setup installer build ─────────────────────────────
if ($BuildInstaller) {
    if ($Console) {
        Write-Host "Refusing to package a -Console debug build into the installer (console window pops up on launch)." -ForegroundColor Red
        exit 1
    }
    if (-not $Iscc) {
        $isccCandidates = @(
            'C:\Program Files (x86)\Inno Setup 6\ISCC.exe',
            "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe"
        )
        $Iscc = $isccCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
        if (-not $Iscc) {
            $cmd = Get-Command iscc -ErrorAction SilentlyContinue
            if ($cmd) { $Iscc = $cmd.Source }
        }
    }
    if (-not $Iscc -or -not (Test-Path $Iscc)) {
        Write-Host "Inno Setup 6 (ISCC.exe) not found. Install via 'winget install JRSoftware.InnoSetup' or https://jrsoftware.org/isdl.php" -ForegroundColor Red
        exit 1
    }
    Write-Host "=== Building Inno Setup installer ==="
    & $Iscc "/DMyVersion=$version" 'installer\diskspace.iss'
    if ($LASTEXITCODE -ne 0) {
        Write-Host "Inno Setup compiler failed (exit $LASTEXITCODE)" -ForegroundColor Red
        exit $LASTEXITCODE
    }
    Write-Host "Installer built: installer\Output\diskspace-$version-windows-x86_64-setup.exe" -ForegroundColor Green
}
