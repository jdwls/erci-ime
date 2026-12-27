# User-level uninstaller. Removes only known installed files and our own menu/shortcut.
param(
    [string]$InstallDir = (Join-Path $env:LOCALAPPDATA 'ErciLink'),
    [string]$StartMenuDir = (Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs'),
    [switch]$SkipContextMenu
)
$ErrorActionPreference = 'Stop'
$target = [IO.Path]::GetFullPath($InstallDir)
if (-not $target -or $target -eq [IO.Path]::GetPathRoot($target)) { throw 'Refusing to remove a drive root.' }
if (-not (Test-Path -LiteralPath $target -PathType Container)) { Write-Output "Nothing to remove at $target"; return }
$installedExe = Join-Path $target 'erci-link-desktop.exe'
if (-not $SkipContextMenu) {
    if (Test-Path -LiteralPath $installedExe -PathType Leaf) {
        & $installedExe --uninstall-context-menu
        if ($LASTEXITCODE -ne 0) { throw "Failed to remove the optional Explorer context menu (exit $LASTEXITCODE)." }
    } else { Write-Output 'Installed executable missing; optional Explorer menu was not changed.' }
}
$shortcut = Join-Path ([IO.Path]::GetFullPath($StartMenuDir)) 'ErciLink.lnk'
if (Test-Path -LiteralPath $shortcut -PathType Leaf) { Remove-Item -LiteralPath $shortcut -Force }
# Deliberately do not recurse: user data or unrelated files are never deleted. The folder is removed only when empty.
foreach ($name in @('erci-link-desktop.exe','README.md')) {
    $file = Join-Path $target $name
    if (Test-Path -LiteralPath $file -PathType Leaf) { Remove-Item -LiteralPath $file -Force }
}
$remaining = @(Get-ChildItem -LiteralPath $target -Force)
if ($remaining.Count -eq 0) { Remove-Item -LiteralPath $target -Force; Write-Output 'ErciLink files, shortcut and menu entry removed.' }
else { Write-Output "Uninstall kept $target because it still contains files not installed by this script." }
