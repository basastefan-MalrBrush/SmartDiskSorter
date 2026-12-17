#!/usr/bin/env bash
# Build standalone Linux x64 SmartDiskSorter artifacts: AppImage, .deb, and .tar.gz fallback.
set -euo pipefail

cd "$(dirname "$0")/.."
VERSION="1.0.0"

python3 -m venv .venv-build
source .venv-build/bin/activate
python -m pip install --upgrade pip
pip install -r requirements-dev.txt
pip install -e .

pyinstaller --noconfirm --clean packaging/SmartDiskSorter.spec

mkdir -p dist

# 1. Portable .tar.gz fallback archive
tar -C dist -czf "dist/SmartDiskSorter-Linux-x64-v${VERSION}.tar.gz" SmartDiskSorter
echo "Created archive: $(pwd)/dist/SmartDiskSorter-Linux-x64-v${VERSION}.tar.gz"

# Locate reusable PNG icon if present
ICON_SRC="$(pwd)/../ios/SmartDiskSorter/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png"

# 2. Debian .deb package (when dpkg-deb is installed)
if command -v dpkg-deb >/dev/null 2>&1; then
  DEB_ROOT="dist/deb_pkg"
  rm -rf "$DEB_ROOT"
  mkdir -p "$DEB_ROOT/DEBIAN" \
           "$DEB_ROOT/opt/smartdisksorter" \
           "$DEB_ROOT/usr/local/bin" \
           "$DEB_ROOT/usr/share/applications" \
           "$DEB_ROOT/usr/share/icons/hicolor/256x256/apps"

  cp -a dist/SmartDiskSorter/. "$DEB_ROOT/opt/smartdisksorter/"
  cat > "$DEB_ROOT/usr/local/bin/smartdisksorter" <<'EOF'
#!/usr/bin/env bash
exec /opt/smartdisksorter/SmartDiskSorter "$@"
EOF
  chmod 0755 "$DEB_ROOT/usr/local/bin/smartdisksorter"

  cat > "$DEB_ROOT/usr/share/applications/smartdisksorter.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=SmartDiskSorter
Comment=Safe incremental multi-disk file organizer
Exec=/opt/smartdisksorter/SmartDiskSorter
Icon=smartdisksorter
Terminal=false
Categories=Utility;FileManager;System;
EOF

  if [[ -f "$ICON_SRC" ]]; then
    cp "$ICON_SRC" "$DEB_ROOT/usr/share/icons/hicolor/256x256/apps/smartdisksorter.png"
  fi

  cat > "$DEB_ROOT/DEBIAN/control" <<EOF
Package: smartdisksorter
Version: ${VERSION}
Section: utils
Priority: optional
Architecture: amd64
Maintainer: SmartDiskSorter Contributors <noreply@example.com>
Depends: libc6, libgl1, libx11-6
Description: Safe incremental multi-disk file organizer for Linux
 SmartDiskSorter inspects connected removable drives, deduplicates with SHA-256
 verification, allocates files across disks, and enforces dry-run preview before execution.
EOF
  dpkg-deb --build --root-owner-group "$DEB_ROOT" "dist/SmartDiskSorter-Linux-x64-v${VERSION}.deb"
  rm -rf "$DEB_ROOT"
  echo "Created Debian package: $(pwd)/dist/SmartDiskSorter-Linux-x64-v${VERSION}.deb"
else
  echo "Warning: dpkg-deb not found; skipping .deb creation." >&2
fi

# 3. AppImage bundle (requires appimagetool in PATH or APPIMAGETOOL_BIN)
APPIMAGETOOL="${APPIMAGETOOL_BIN:-$(command -v appimagetool || true)}"
if [[ -n "$APPIMAGETOOL" ]]; then
  APPDIR="dist/SmartDiskSorter.AppDir"
  rm -rf "$APPDIR"
  mkdir -p "$APPDIR/usr/bin" "$APPDIR/usr/share/applications" "$APPDIR/usr/share/icons/hicolor/256x256/apps"
  cp -a dist/SmartDiskSorter/. "$APPDIR/usr/bin/"

  cat > "$APPDIR/AppRun" <<'EOF'
#!/usr/bin/env bash
HERE="$(dirname "$(readlink -f "${0}")")"
exec "${HERE}/usr/bin/SmartDiskSorter" "$@"
EOF
  chmod 0755 "$APPDIR/AppRun"

  cat > "$APPDIR/smartdisksorter.desktop" <<'EOF'
[Desktop Entry]
Type=Application
Name=SmartDiskSorter
Comment=Safe incremental multi-disk file organizer
Exec=SmartDiskSorter
Icon=smartdisksorter
Terminal=false
Categories=Utility;FileManager;
EOF
  cp "$APPDIR/smartdisksorter.desktop" "$APPDIR/usr/share/applications/smartdisksorter.desktop"

  if [[ -f "$ICON_SRC" ]]; then
    cp "$ICON_SRC" "$APPDIR/smartdisksorter.png"
    cp "$ICON_SRC" "$APPDIR/.DirIcon"
    cp "$ICON_SRC" "$APPDIR/usr/share/icons/hicolor/256x256/apps/smartdisksorter.png"
  fi

  ARCH=x86_64 APPIMAGE_EXTRACT_AND_RUN=1 "$APPIMAGETOOL" "$APPDIR" "dist/SmartDiskSorter-Linux-x64-v${VERSION}.AppImage"
  chmod +x "dist/SmartDiskSorter-Linux-x64-v${VERSION}.AppImage"
  rm -rf "$APPDIR"
  echo "Created AppImage: $(pwd)/dist/SmartDiskSorter-Linux-x64-v${VERSION}.AppImage"
else
  echo "Info: appimagetool not found; install appimagetool or set APPIMAGETOOL_BIN to also build .AppImage." >&2
fi
