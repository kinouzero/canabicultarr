# Run only on a disposable Windows runner. The classic Desktop install must coexist.
param(
    [Parameter(Mandatory)] [string] $Installer,
    [Parameter(Mandatory)] [string] $Version,
    [string] $WindowTest
)

$ErrorActionPreference = 'Stop'
$install = "$env:LOCALAPPDATA\Programs\Canabicultarr Native"
$classic = "$env:LOCALAPPDATA\Programs\Canabicultarr\Canabicultarr.exe"
$profilePath = "$env:LOCALAPPDATA\Canabicultarr Prototype"
$shortcut = Join-Path ([Environment]::GetFolderPath('Programs')) 'Canabicultarr Native.lnk'
$registration = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\Canabicultarr Native'
if ((Test-Path $install) -or (Test-Path $registration) -or (Test-Path $shortcut)) {
    throw 'This test requires a clean native installation directory.'
}

function Invoke-Setup([string] $File, [int] $Expected = 0) {
    $result = Start-Process -FilePath $File -ArgumentList '/S' -Wait -PassThru
    if ($result.ExitCode -ne $Expected) {
        throw "$File returned $($result.ExitCode), expected $Expected"
    }
}

function Assert-Installation {
    if (!(Test-Path "$install\app\Canabicultarr.Desktop.exe") -or
        !(Test-Path "$install\app\Canabicultarr.Desktop.pri") -or !(Test-Path $shortcut) -or
        (Get-ItemProperty $registration).DisplayVersion -ne $Version) {
        throw 'Missing or incorrect native installation'
    }
    # The About screen uses the managed assembly's informational version without the commit suffix.
    $assembly = Join-Path $install 'app\Canabicultarr.Desktop.dll'
    $productVersion = [System.Diagnostics.FileVersionInfo]::GetVersionInfo($assembly).ProductVersion
    if (($productVersion -split '\+', 2)[0] -ne $Version) {
        throw "Installed WinUI version '$productVersion' does not match '$Version'"
    }
}

$classicInstalled = Test-Path $classic
New-Item -Path $profilePath -ItemType Directory -Force | Out-Null
$marker = Join-Path $profilePath ([guid]::NewGuid().ToString())
Set-Content -Path $marker -Value 'existing profile'
try {
    Invoke-Setup $Installer
    Assert-Installation
    $mutex = [System.Threading.Mutex]::new($false, 'Local\Canabicultarr-Native')
    try { Invoke-Setup $Installer 2 } finally { $mutex.Dispose() }
    Set-Content -Path "$install\app\obsolete" -Value 'old file'
    Invoke-Setup $Installer
    Assert-Installation
    if (Test-Path "$install\app\obsolete") { throw 'Upgrade left stale program files' }
    if ($WindowTest -and [Environment]::UserInteractive) {
        & $WindowTest --window "$install\app"
        if ($LASTEXITCODE -ne 0) { throw 'Installed WinUI application failed to start' }
    } elseif ($WindowTest) {
        Write-Host 'Installed WinUI window test skipped on a non-interactive runner'
    }
    Invoke-Setup "$install\Uninstall.exe"
    if ((Test-Path $install) -or (Test-Path $registration) -or (Test-Path $shortcut)) {
        throw 'Uninstall left the native application registered'
    }
    if ((Get-Content $marker) -ne 'existing profile' -or (Test-Path $classic) -ne $classicInstalled) {
        throw 'The profile or classic installation changed'
    }
    Write-Host 'Native Windows installation, running guard, replacement and data preservation passed.'
} finally {
    Remove-Item -LiteralPath $marker -ErrorAction SilentlyContinue
}
