# Windows Authenticode code-signing + Inno Setup packaging for DiskSpace (Certum SimplySign).
#
# Supports two modes:
#
#   1. Post-release mode (-Tag vX.Y.Z):
#      - Downloads unsigned diskspace-<ver>-windows-x86_64.exe from the published GitHub release.
#      - Signs it with our Certum SimplySign-backed certificate.
#      - Builds the Inno Setup installer locally, wrapping the *signed* bare exe so installed
#        files in Program Files carry a valid Authenticode signature.
#      - Signs diskspace-<ver>-windows-x86_64-setup.exe.
#      - Uploads both the signed bare .exe (clobbering the unsigned one) and the signed
#        -setup.exe back to the GitHub release.
#
#   2. Local mode (-Local):
#      - Signs the locally built target\native\DiskSpace.exe (or installer\diskspace.exe),
#        writes signed target\diskspace-<ver>-windows-x86_64.exe, builds the Inno Setup installer
#        wrapping the signed binary, and signs the installer locally without touching GitHub Releases.
#
# Why signing happens locally rather than in CI:
#   Certum's cloud signing requires SimplySign Desktop + mobile OTP approval, with no clean
#   unattended path on headless GitHub-hosted Windows runners. Building the installer here around
#   an already-signed binary ensures the installed file on the user's machine is signed too.
#
# Preconditions:
#   - SimplySign Desktop logged in (cert visible in Cert:\CurrentUser\My).
#   - Inno Setup 6.7+ installed (C:\Program Files (x86)\Inno Setup 6 or %LOCALAPPDATA%\Programs\Inno Setup 6).
#   - Windows SDK signtool.exe present (auto-detected under Windows Kits 10).
#   - gh CLI authenticated against thegreystone/diskspace (for -Tag mode).
#   - $env:DISKSPACE_SIGN_THUMBPRINT (or $env:CERTUM_SIGN_THUMBPRINT) set to the SHA1 thumbprint
#     of the Certum cert, or -Thumbprint passed explicitly.

[CmdletBinding(DefaultParameterSetName = 'Release')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Release')]
    [string]$Tag,

    [Parameter(Mandatory, ParameterSetName = 'Local')]
    [switch]$Local,

    [string]$Thumbprint = $(if ($env:DISKSPACE_SIGN_THUMBPRINT) { $env:DISKSPACE_SIGN_THUMBPRINT } else { $env:CERTUM_SIGN_THUMBPRINT }),

    [string]$SignTool,

    [string]$Iscc,

    [string]$TimestampUrl = 'http://time.certum.pl'
)

$ErrorActionPreference = 'Stop'

# Run from the repo root no matter where the user invoked the script from,
# so the Inno Setup script can find ..\LICENSE and ..\src\windows\assets\icon.ico.
Set-Location (Join-Path $PSScriptRoot '..')

if (-not $Thumbprint) {
    throw "No thumbprint specified. Set `$env:DISKSPACE_SIGN_THUMBPRINT (or `$env:CERTUM_SIGN_THUMBPRINT) in your `$PROFILE, or pass -Thumbprint."
}
$Thumbprint = ($Thumbprint -replace '\s', '').ToUpperInvariant()

if (-not $SignTool) {
    $SignTool = Get-ChildItem 'C:\Program Files (x86)\Windows Kits\10\bin' -Recurse -Filter signtool.exe -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match '\\x64\\' } |
        Sort-Object FullName -Descending |
        Select-Object -First 1 -ExpandProperty FullName
    if (-not $SignTool) {
        throw "signtool.exe not found under 'C:\Program Files (x86)\Windows Kits\10\bin'. Install the Windows SDK or pass -SignTool."
    }
}

if (-not $Iscc) {
    # winget's `JRSoftware.InnoSetup` installs per-user under %LOCALAPPDATA%\Programs;
    # the official installer puts it system-wide under Program Files (x86). Try both.
    $isccCandidates = @(
        'C:\Program Files (x86)\Inno Setup 6\ISCC.exe',
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe"
    )
    $Iscc = $isccCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
    if (-not $Iscc) {
        $cmd = Get-Command iscc -ErrorAction SilentlyContinue
        if ($cmd) { $Iscc = $cmd.Source }
    }
    if (-not $Iscc) {
        throw "Inno Setup 6 compiler (ISCC.exe) not found. Install Inno Setup 6 (winget install JRSoftware.InnoSetup, or https://jrsoftware.org/isdl.php) or pass -Iscc."
    }
}
elseif (-not (Test-Path $Iscc)) {
    throw "Inno Setup compiler not found at '$Iscc'."
}

# Verify SimplySign Desktop is actually authenticated before we download anything.
$cert = Get-ChildItem Cert:\CurrentUser\My | Where-Object { $_.Thumbprint -eq $Thumbprint }
if (-not $cert) {
    throw "Cert $Thumbprint not found in Cert:\CurrentUser\My. Open SimplySign Desktop and log in (OTP from your mobile app), then retry."
}

if ($Local) {
    [xml]$pom = Get-Content 'pom.xml'
    $version = $pom.project.version
}
else {
    $version = $Tag -replace '^v', ''
}

$bareName  = "diskspace-$version-windows-x86_64.exe"
$setupName = "diskspace-$version-windows-x86_64-setup.exe"

$workdir = New-Item -ItemType Directory -Path (Join-Path $env:TEMP "diskspace-sign-$version-$(Get-Random)") -Force
Write-Host "Working in: $workdir"

# Helper: sign $path with our pinned cert, then verify Status=Valid + a non-null
# timestamp. Fails loud if anything is off -- better than silently shipping an
# unsigned or untimestamped binary.
function Invoke-SignAndVerify([string]$path, [string]$label) {
    Write-Host ""
    Write-Host "Signing $label..."
    & $SignTool sign /tr $TimestampUrl /td sha256 /fd sha256 /sha1 $Thumbprint $path
    if ($LASTEXITCODE -ne 0) {
        throw "signtool failed for $label (exit $LASTEXITCODE)"
    }

    $sig = Get-AuthenticodeSignature $path
    if ($sig.Status -ne 'Valid') {
        throw "Signature on $label is $($sig.Status): $($sig.StatusMessage)"
    }
    if (-not $sig.TimeStamperCertificate) {
        throw "Signature on $label has no timestamp -- without it, the signature expires when the cert does."
    }
    Write-Host "  Subject:    $($sig.SignerCertificate.Subject)"
    Write-Host "  Timestamp:  $($sig.TimeStamperCertificate.Subject)"
}

try {
    if ($Local) {
        if (Test-Path 'target\native\DiskSpace.exe') {
            $sourceExe = (Resolve-Path 'target\native\DiskSpace.exe').Path
        }
        elseif (Test-Path 'installer\diskspace.exe') {
            $sourceExe = (Resolve-Path 'installer\diskspace.exe').Path
        }
        else {
            throw "Local native build not found at target\native\DiskSpace.exe or installer\diskspace.exe. Run .\scripts\build-native.ps1 first."
        }
        New-Item -ItemType Directory -Force 'target' | Out-Null
        $bareTarget = Join-Path 'target' $bareName
        Copy-Item -Force $sourceExe $bareTarget
    }
    else {
        # ── 1. Download unsigned bare exe ────────────────────────────────────
        Write-Host "Downloading unsigned $bareName from release $Tag..."
        gh release download $Tag --pattern $bareName --dir $workdir
        if ($LASTEXITCODE -ne 0) {
            throw "gh release download failed for $bareName (exit $LASTEXITCODE)"
        }
        $bareTarget = Join-Path $workdir $bareName
    }

    # ── 2. Sign the bare exe ─────────────────────────────────────────────────
    Invoke-SignAndVerify $bareTarget $bareName

    # ── 3. Build the installer locally around the signed bare exe ────────────
    # Inno Setup expects diskspace.exe sitting next to the .iss file (see
    # installer/diskspace.iss [Files] section).
    Write-Host ""
    Write-Host "Building Inno Setup installer wrapping the signed binary..."
    Copy-Item -Force $bareTarget 'installer\diskspace.exe'
    & $Iscc "/DMyVersion=$version" 'installer\diskspace.iss'
    if ($LASTEXITCODE -ne 0) {
        throw "Inno Setup compiler failed (exit $LASTEXITCODE)"
    }
    $setupBuilt = Join-Path 'installer\Output' $setupName
    if (-not (Test-Path $setupBuilt)) {
        throw "Inno Setup ran but '$setupBuilt' wasn't produced -- check ISS output above."
    }

    # ── 4. Sign the installer ────────────────────────────────────────────────
    Invoke-SignAndVerify $setupBuilt $setupName

    if (-not $Local) {
        # ── 5. Upload both back to the release (--clobber overwrites unsigned bare) ─
        Write-Host ""
        Write-Host "Uploading signed artifacts back to release $Tag..."
        gh release upload $Tag $bareTarget --clobber
        if ($LASTEXITCODE -ne 0) {
            throw "gh release upload failed for $bareName (exit $LASTEXITCODE)"
        }
        gh release upload $Tag $setupBuilt --clobber
        if ($LASTEXITCODE -ne 0) {
            throw "gh release upload failed for $setupName (exit $LASTEXITCODE)"
        }

        Write-Host ""
        Write-Host "Done. Release $Tag now has:" -ForegroundColor Green
        Write-Host "  - $bareName  (signed)"
        Write-Host "  - $setupName  (signed, wrapping signed binary)"
    }
    else {
        Write-Host ""
        Write-Host "Done. Local signed artifacts:" -ForegroundColor Green
        Write-Host "  - $bareTarget"
        Write-Host "  - $setupBuilt"
    }
}
finally {
    Remove-Item -Recurse -Force $workdir -ErrorAction SilentlyContinue
    # Leave installer/diskspace.exe and installer/Output in place: they're
    # .gitignored build artifacts and useful for inspection if something failed.
}
