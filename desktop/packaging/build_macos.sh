#!/usr/bin/env bash
# Build standalone macOS Apple Silicon (arm64) SmartDiskSorter.app and optional .dmg
set -euo pipefail

cd "$(dirname "$0")/.."

python3 -m venv .venv-build
source .venv-build/bin/activate
python -m pip install --upgrade pip
pip install -r requirements-dev.txt
pip install -e .

pyinstaller --noconfirm --clean packaging/SmartDiskSorter.spec

echo ""
echo "Built standalone app: $(pwd)/dist/SmartDiskSorter.app"

if command -v hdiutil >/dev/null 2>&1; then
  rm -f dist/SmartDiskSorter-macOS-arm64.dmg
  hdiutil create -volname "SmartDiskSorter" \
    -srcfolder dist/SmartDiskSorter.app \
    -ov -format UDZO dist/SmartDiskSorter-macOS-arm64.dmg
  echo "Created DMG: $(pwd)/dist/SmartDiskSorter-macOS-arm64.dmg"
fi
