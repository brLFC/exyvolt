#!/usr/bin/env bash
# Pre-release hygiene and verification checks for ExyVolt.
# Usage: scripts/check.sh [--with-tests]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

WITH_TESTS=0
for arg in "$@"; do
  case "$arg" in
    --with-tests) WITH_TESTS=1 ;;
    -h|--help)
      echo "Usage: $0 [--with-tests]"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

fail=0
pass() { printf '[OK]   %s\n' "$1"; }
err()  { printf '[FAIL] %s\n' "$1" >&2; fail=1; }

# 1. Verify Gradle version metadata
VNAME=$(sed -n 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' app/build.gradle.kts | head -n1)
VCODE=$(sed -n 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*\([0-9]*\).*/\1/p' app/build.gradle.kts | head -n1)
if [ -n "$VNAME" ] && [ -n "$VCODE" ]; then
  pass "Version metadata: versionName=$VNAME versionCode=$VCODE"
else
  err "Could not parse versionName/versionCode in app/build.gradle.kts"
fi

# 2. Verify forbidden paths are not tracked in git (when inside a git repo)
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  BAD_TRACKED=$(git ls-files | grep -E '^(source/|kernel-src/|local\.properties$|keystore\.properties$|.*\.jks$|.*\.keystore$|.*\.zip$|kmod/.*\.(o|ko|mod|mod\.c|symvers|order)$)' || true)
  if [ -z "$BAD_TRACKED" ]; then
    pass "No forbidden build artifacts, keystores, or kernel zips tracked in git"
  else
    err "Forbidden files tracked in git:"
    printf '%s\n' "$BAD_TRACKED" >&2
  fi

  # 3. Scan tracked text files for accidental secret/privacy leaks or AI trailers
  AI_TRAILER_PAT='Co-Authored''-By:'
  LEAKS=$(git grep -nI -E "($AI_TRAILER_PAT|(storePassword|keyPassword)=[^.<[:space:]]|ro\.serialno=[A-Z0-9]{8,})" -- ':!scripts/check.sh' ':!app/src/test/' || true)
  if [ -z "$LEAKS" ]; then
    pass "No secret patterns or attribution trailers in tracked source/docs"
  else
    err "Potential leak or unwanted trailer detected:"
    printf '%s\n' "$LEAKS" >&2
  fi
else
  pass "Git worktree check skipped (not initialized yet)"
fi

# 4. Verify required repository documentation exists
for f in README.md README.pt-BR.md CHANGELOG.md LICENSE SECURITY.md AGENTS.md; do
  if [ -s "$f" ]; then
    pass "Present: $f"
  else
    err "Missing or empty required file: $f"
  fi
done

# 5. Optional unit test run
if [ "$WITH_TESTS" -eq 1 ]; then
  GRADLE_ARGS=(:app:testReleaseUnitTest --console=plain)
  if [ -n "${PREFIX:-}" ] && [ -x "$PREFIX/bin/aapt2" ]; then
    GRADLE_ARGS+=("-Pandroid.aapt2FromMavenOverride=$PREFIX/bin/aapt2")
  fi
  if gradle "${GRADLE_ARGS[@]}"; then
    pass "Release unit tests passed"
  else
    err "Release unit tests failed"
  fi
fi

exit "$fail"
