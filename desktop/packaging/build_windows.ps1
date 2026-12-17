# Build standalone Windows 10/11 SmartDiskSorter.exe bundle using PyInstaller
$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
Set-Location $RootDir

if (-not (Test-Path ".venv-build")) {
    python -m venv .venv-build
}

& .\.venv-build\Scripts\Activate.ps1
python -m pip install --upgrade pip
pip install -r requirements-dev.txt
pip install -e .

pyinstaller --noconfirm --clean packaging\SmartDiskSorter.spec

Write-Host ""
Write-Host "Built standalone Windows app: $RootDir\dist\SmartDiskSorter\SmartDiskSorter.exe"
