#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

MANIFEST="runtime-asset-pack/src/main/assets/runtime/runtime-manifest.json"
OUT="runtime-asset-pack/src/main/assets/runtime/ubuntu-rootfs.tgz"
rm -f runtime-asset-pack/src/main/assets/runtime/ubuntu-rootfs.tar.gz
DEFAULT_TAG="runtime-bundle-2026.12.01-ubuntu24.04.5-opencode-v2.4.3"
REPO="${GITHUB_REPOSITORY:-red-code-cli/Redcode-Agent}"

EXPECTED_SHA="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))["rootfsSha256"])' "$MANIFEST")"
RELEASE_URL="${REDCODE_BUNDLED_RUNTIME_URL:-https://github.com/${REPO}/releases/download/${DEFAULT_TAG}/ubuntu-rootfs.tar.gz}"

mkdir -p "$(dirname "$OUT")"

if [[ -f "$OUT" ]]; then
  ACTUAL_SHA="$(sha256sum "$OUT" | awk '{print $1}')"
  if [[ "$ACTUAL_SHA" == "$EXPECTED_SHA" ]]; then
    echo "Bundled runtime archive verified: $OUT ($EXPECTED_SHA)"
    exit 0
  fi
  echo "Existing $OUT checksum mismatch ($ACTUAL_SHA != $EXPECTED_SHA); re-fetching..."
  rm -f "$OUT"
fi

echo "Fetching pre-built runtime bundle for build packaging..."
TMP="${OUT}.tmp"
rm -f "$TMP"
curl -fL --retry 3 --retry-delay 5 -o "$TMP" "$RELEASE_URL"
ACTUAL_SHA="$(sha256sum "$TMP" | awk '{print $1}')"
if [[ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]]; then
  rm -f "$TMP"
  echo "ERROR: Downloaded runtime SHA-256 mismatch: $ACTUAL_SHA != $EXPECTED_SHA" >&2
  exit 1
fi
mv -f "$TMP" "$OUT"
echo "Bundled runtime ready for packaging: $OUT ($EXPECTED_SHA)"
