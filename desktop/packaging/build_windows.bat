@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0\.."

if not exist ".venv-build" (
    python -m venv .venv-build
)
call ".venv-build\Scripts\activate.bat"
python -m pip install --upgrade pip
pip install -r requirements-dev.txt
pip install -e .

pyinstaller --noconfirm --clean packaging\SmartDiskSorter.spec
if errorlevel 1 exit /b 1

echo.
echo Built standalone Windows app: %CD%\dist\SmartDiskSorter\SmartDiskSorter.exe
