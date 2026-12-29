#!/usr/bin/env bash
# Local Termux build, test, install, export, and R8 mapping helper for ExyVolt.
# Usage: scripts/release-local.sh [--no-install] [--no-export]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

DO_INSTALL=1
DO_EXPORT=1
for arg in "$@"; do
  case "$arg" in
    --no-install) DO_INSTALL=0 ;;
    --no-export)  DO_EXPORT=0 ;;
    -h|--help)
      echo "Usage: $0 [--no-install] [--no-export]"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

export JAVA_HOME="${JAVA_HOME:-$PREFIX/lib/jvm/java-17-openjdk}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"

GRADLE_ARGS=(:app:assembleRelease :app:testReleaseUnitTest --console=plain)
if [ -n "${PREFIX:-}" ] && [ -x "$PREFIX/bin/aapt2" ]; then
  GRADLE_ARGS+=("-Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2")
fi

echo "==> Running pre-release checks..."
"$ROOT/scripts/check.sh"

echo "==> Building release APK and running unit tests..."
gradle "${GRADLE_ARGS[@]}"

APK="$ROOT/app/build/outputs/apk/release/app-release.apk"
MAPPING="$ROOT/app/build/outputs/mapping/release/mapping.txt"
[ -f "$APK" ] || { echo "APK not found: $APK" >&2; exit 1; }

if command -v aapt2 >/dev/null 2>&1; then
  BADGING=$(aapt2 dump badging "$APK" | sed -n '1p')
  echo "==> Built: $BADGING"
  VNAME=$(printf '%s\n' "$BADGING" | sed -n "s/.*versionName='\([^']*\)'.*/\1/p")
else
  VNAME=$(sed -n 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' app/build.gradle.kts | sed -n '1p')
fi
[ -n "$VNAME" ] || { echo "Could not determine versionName" >&2; exit 1; }

# Only an APK signed with the release key may leave this machine (updates and testers depend on it).
RELEASE_CERT="78057575395447557fcd2058818cef86b1722bdfb7aef193195790455ab9eb1b"
if [ "$DO_EXPORT" -eq 1 ]; then
  APKSIGNER=$(ls -d "$ANDROID_HOME"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -n1)
  [ -n "$APKSIGNER" ] || { echo "apksigner not found: cannot check the signing certificate" >&2; exit 1; }
  CERT=$(bash "$APKSIGNER" verify --print-certs "$APK" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')
  if [ "$CERT" != "$RELEASE_CERT" ]; then
    echo "Not signed with the release key (certificate: ${CERT:-unreadable}). Use --no-export for development builds." >&2
    exit 1
  fi
  echo "==> Release certificate verified"
fi

SHA=$(sha256sum "$APK" | awk '{print $1}')
echo "==> APK SHA-256: $SHA"

# Archive R8 mapping outside the repo
if [ -f "$MAPPING" ]; then
  mkdir -p "$HOME/exyvolt-mappings"
  MAP_OUT="$HOME/exyvolt-mappings/ExyVolt-v${VNAME}-mapping.txt.gz"
  gzip -9 -c "$MAPPING" > "$MAP_OUT"
  echo "==> Archived R8 mapping: $MAP_OUT"
fi

# Export APK to /sdcard/Download/releases
if [ "$DO_EXPORT" -eq 1 ]; then
  OUT_NAME="ExyVolt-v${VNAME}.apk"
  su -c "mkdir -p /sdcard/Download/releases && cp '$APK' '/sdcard/Download/releases/$OUT_NAME'"
  EXP_SHA=$(su -c "sha256sum '/sdcard/Download/releases/$OUT_NAME'" | awk '{print $1}')
  [ "$SHA" = "$EXP_SHA" ] || { echo "Export SHA-256 mismatch!" >&2; exit 1; }
  echo "==> Exported: /sdcard/Download/releases/$OUT_NAME (verified)"
fi

# Install APK via root pm install -r
if [ "$DO_INSTALL" -eq 1 ]; then
  su -c "cp '$APK' /data/local/tmp/exyvolt.apk && chmod 644 /data/local/tmp/exyvolt.apk && pm install -r /data/local/tmp/exyvolt.apk; rc=\$?; rm -f /data/local/tmp/exyvolt.apk; exit \$rc"
  su -c "pm list packages --show-versioncode com.exyvolt.app"
fi
