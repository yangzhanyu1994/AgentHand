#!/usr/bin/env bash
# 一键发版与构建核验脚本：
#   ./scripts/release.sh [--bump patch|minor|major|X.Y.Z] [--out-dir <dir>] [--skip-tests] [--publish]
#
# 默认仅完成版本同步/校验 -> i18n/JVM/Go 全量测试 -> 重建 libtsfunnel.so -> 打包签名 APK -> aapt2/apksigner/SHA-256 核验；
# 仅在显式传入 --publish 时才推送 origin (main + feat/virtual-display-pip-speed + tag) 并创建 GitHub Release。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

BUMP=""
OUT_DIR="$ROOT/android-app/build"
SKIP_TESTS=0
PUBLISH=0

while [ $# -gt 0 ]; do
  case "$1" in
    --bump)
      BUMP="${2:-}"
      [ -n "$BUMP" ] || { echo "ERROR: --bump requires a value (patch|minor|major|X.Y.Z)" >&2; exit 1; }
      shift 2
      ;;
    --out-dir)
      OUT_DIR="${2:-}"
      [ -n "$OUT_DIR" ] || { echo "ERROR: --out-dir requires a directory" >&2; exit 1; }
      shift 2
      ;;
    --skip-tests)
      SKIP_TESTS=1
      shift
      ;;
    --publish)
      PUBLISH=1
      shift
      ;;
    -h|--help)
      sed -n '2,7p' "$0"
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument: $1" >&2
      exit 1
      ;;
  esac
done

echo "[1/6] Checking/bumping version..."
if [ -n "$BUMP" ]; then
  python3 "$ROOT/scripts/bump-version.py" "$BUMP" >/dev/null
fi
VER_JSON="$(python3 "$ROOT/scripts/bump-version.py" --check --json)"
VERSION="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["version"])' <<<"$VER_JSON")"
VERSION_CODE="$(python3 -c 'import json,sys; print(json.load(sys.stdin)["version_code"])' <<<"$VER_JSON")"
TAG="v$VERSION"
echo "  -> version=$VERSION (versionCode=$VERSION_CODE, tag=$TAG)"

if [ "$SKIP_TESTS" -eq 0 ]; then
  echo "[2/6] Running checks (i18n, Android JVM tests, Go vet & race tests)..."
  python3 "$ROOT/scripts/check-i18n.py"
  "$ROOT/android-app/test.sh"
  (cd "$ROOT/tsfunnel" && go vet ./... && go test -race -count=1 ./...)
else
  echo "[2/6] Skipped tests (--skip-tests)."
fi

echo "[3/6] Rebuilding tsfunnel/libtsfunnel.so (arm64-v8a)..."
(cd "$ROOT/tsfunnel" && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o libtsfunnel.so .)

echo "[4/6] Building and signing APK..."
"$ROOT/android-app/build.sh"
mkdir -p "$OUT_DIR"
APK_OUT="$OUT_DIR/AgentHand-$TAG.apk"
cp "$ROOT/android-app/build/droidpod.apk" "$APK_OUT"

echo "[5/6] Verifying APK metadata and signature..."
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
BT="$(ls -1 "$SDK/build-tools" | grep -E '^[0-9]+\.[0-9]+\.[0-9]+$' | sort -t. -k1,1n -k2,2n -k3,3n | tail -n 1)"
AAPT2="$SDK/build-tools/$BT/aapt2"
APKSIGNER="$SDK/build-tools/$BT/apksigner"
BADGING="$("$AAPT2" dump badging "$APK_OUT" | grep '^package:')"
echo "  $BADGING"
grep -q "versionName='$VERSION'" <<<"$BADGING" || { echo "ERROR: versionName mismatch" >&2; exit 1; }
grep -q "versionCode='$VERSION_CODE'" <<<"$BADGING" || { echo "ERROR: versionCode mismatch" >&2; exit 1; }
"$APKSIGNER" verify --print-certs "$APK_OUT" | grep -E 'Signer #1 certificate (DN|SHA-256 digest)'
APK_SIZE="$(stat -f%z "$APK_OUT" 2>/dev/null || stat -c%s "$APK_OUT")"
APK_SHA="$(shasum -a 256 "$APK_OUT" | awk '{print $1}')"
echo "  APK=$APK_OUT"
echo "  SIZE=$APK_SIZE"
echo "  SHA256=$APK_SHA"

if [ "$PUBLISH" -eq 1 ]; then
  echo "[6/6] Publishing to origin and GitHub Releases..."
  FORBIDDEN="$(git diff --cached --name-only | grep -E '\.apk$|libtsfunnel\.so$|debug\.keystore$' || true)"
  if [ -n "$FORBIDDEN" ]; then
    echo "ERROR: forbidden files staged: $FORBIDDEN" >&2
    exit 1
  fi
  git push origin main feat/virtual-display-pip-speed "$TAG"
  gh release create "$TAG" --repo yangzhanyu1994/AgentHand "$APK_OUT" --title "AgentHand $TAG" --generate-notes
else
  echo "[6/6] Done (local build verified; pass --publish to push and create GitHub Release)."
fi
