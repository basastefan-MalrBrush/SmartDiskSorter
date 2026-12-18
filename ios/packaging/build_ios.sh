#!/usr/bin/env bash
# Build, test, and package SmartDiskSorter for iOS / iPadOS on macOS with Xcode 15+.
#
# Distribution channel:
#   Public iOS distribution is via TestFlight / App Store Connect (`app-store-connect`).
#   Optional internal device builds support `EXPORT_METHOD=ad-hoc` or `EXPORT_METHOD=development`.
#
# Unsigned fallback does NOT fabricate a sideloaded .ipa; when DEVELOPMENT_TEAM is unset it
# runs unit tests (on iOS Simulator) and verifies unsigned Release compilation.
set -euo pipefail

cd "$(dirname "$0")/.."
OUT_DIR="$(pwd)/dist"
mkdir -p "$OUT_DIR"

if command -v xcodegen >/dev/null 2>&1; then
  xcodegen generate
fi

EXPORT_METHOD="${EXPORT_METHOD:-app-store-connect}"
case "$EXPORT_METHOD" in
  app-store-connect|ad-hoc|development) ;;
  *)
    echo "ERROR: Invalid EXPORT_METHOD='$EXPORT_METHOD'. Allowed: app-store-connect, ad-hoc, development" >&2
    exit 1
    ;;
esac

if [[ "${SKIP_TESTS:-0}" != "1" ]]; then
  if [[ -n "${IOS_SIMULATOR_NAME:-}" ]]; then
    SIM_NAME="$IOS_SIMULATOR_NAME"
  else
    SIM_NAME="$(xcrun simctl list devices available | awk -F ' \(' '/iPhone/ {print $1; exit}' | sed 's/^[[:space:]]*//; s/[[:space:]]*$//')"
    SIM_NAME="${SIM_NAME:-iPhone 15}"
  fi
  echo "Running SmartDiskSorterTests on iOS Simulator ($SIM_NAME)..."
  xcodebuild test \
    -project SmartDiskSorter.xcodeproj \
    -scheme SmartDiskSorter \
    -destination "platform=iOS Simulator,name=${SIM_NAME}" \
    CODE_SIGNING_ALLOWED=NO
fi

ARCHIVE_PATH="$OUT_DIR/SmartDiskSorter.xcarchive"

if [[ -n "${DEVELOPMENT_TEAM:-}" ]]; then
  echo "Building signed iOS archive for team $DEVELOPMENT_TEAM (export method: $EXPORT_METHOD)..."
  TMP_EXPORT_PLIST="$(mktemp -t sds-export-options)"
  trap 'rm -f "$TMP_EXPORT_PLIST"' EXIT
  sed "s|<string>app-store-connect</string>|<string>${EXPORT_METHOD}</string>|" packaging/ExportOptions.plist > "$TMP_EXPORT_PLIST"

  xcodebuild \
    -project SmartDiskSorter.xcodeproj \
    -scheme SmartDiskSorter \
    -configuration Release \
    -destination "generic/platform=iOS" \
    -archivePath "$ARCHIVE_PATH" \
    DEVELOPMENT_TEAM="$DEVELOPMENT_TEAM" \
    -allowProvisioningUpdates \
    clean archive

  xcodebuild \
    -exportArchive \
    -archivePath "$ARCHIVE_PATH" \
    -exportOptionsPlist "$TMP_EXPORT_PLIST" \
    -exportPath "$OUT_DIR"
  echo "Created signed IPA ($EXPORT_METHOD) in $OUT_DIR"
else
  echo "No DEVELOPMENT_TEAM set — running unsigned iOS Release compile check (skipping fake IPA)..."
  xcodebuild \
    -project SmartDiskSorter.xcodeproj \
    -scheme SmartDiskSorter \
    -configuration Release \
    -destination "generic/platform=iOS" \
    CODE_SIGN_IDENTITY="" \
    CODE_SIGNING_REQUIRED=NO \
    CODE_SIGNING_ALLOWED=NO \
    clean build
  echo "Unsigned iOS Release build verification succeeded (set DEVELOPMENT_TEAM to export a signed .ipa)."
fi
