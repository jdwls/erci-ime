# User-level installer for the portable ErciLink Rust preview. No administrator rights required.
param(
    [string]$InstallDir = (Join-Path $env:LOCALAPPDATA 'ErciLink'),
    [string]$StartMenuDir = (Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs'),
    [switch]$NoShortcut,
    [switch]$NoContextMenu
)
$ErrorActionPreference = 'Stop'
$source = Split-Path -Parent $PSCommandPath
$sourceExe = Join-Path $source 'erci-link-desktop.exe'
if (-not (Test-Path -LiteralPath $sourceExe -PathType Leaf)) { throw "Missing package executable: $sourceExe" }
$target = [IO.Path]::GetFullPath($InstallDir)
if (-not $target -or $target -eq [IO.Path]::GetPathRoot($target)) { throw 'Refusing to install directly into a drive root.' }
New-Item -ItemType Directory -Path $target -Force | Out-Null
$installedExe = Join-Path $target 'erci-link-desktop.exe'
Copy-Item -LiteralPath $sourceExe -Destination $installedExe -Force
$sourceReadme = Join-Path $source 'README.md'
if (Test-Path -LiteralPath $sourceReadme -PathType Leaf) { Copy-Item -LiteralPath $sourceReadme -Destination (Join-Path $target 'README.md') -Force }

if (-not $NoShortcut) {
    $shortcutDir = [IO.Path]::GetFullPath($StartMenuDir)
    New-Item -ItemType Directory -Path $shortcutDir -Force | Out-Null
    $shortcut = Join-Path $shortcutDir 'ErciLink.lnk'
    $shell = New-Object -ComObject WScript.Shell
    $link = $shell.CreateShortcut($shortcut)
    $link.TargetPath = $installedExe
    $link.WorkingDirectory = $target
    $link.IconLocation = "$installedExe,0"
    $link.Description = 'ErciLink encrypted local transfer'
    $link.Save()
}
if (-not $NoContextMenu) {
    & $installedExe --install-context-menu
    if ($LASTEXITCODE -ne 0) { throw "Failed to register the optional Explorer context menu (exit $LASTEXITCODE)." }
}
Write-Output "Installed ErciLink to $target"
if (-not $NoShortcut) { Write-Output 'A Start Menu shortcut was created.' }
if (-not $NoContextMenu) { Write-Output 'The optional current-user Explorer context menu was registered.' }
