#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

MANIFEST="runtime-asset-pack/src/main/assets/runtime/runtime-manifest.json"
OUT="runtime-asset-pack/src/main/assets/runtime/ubuntu-rootfs.tgz"
STAMP="${OUT}.stamp"
rm -f runtime-asset-pack/src/main/assets/runtime/ubuntu-rootfs.tar.gz
REPO="${GITHUB_REPOSITORY:-redcodecli/Redcode-Agent}"

RUNTIME_VERSION="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))["runtimeVersion"])' "$MANIFEST")"
DEFAULT_TAG="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1])).get("baseRootfsTag", "runtime-bundle-2026.12.03-ubuntu24.04.5-redcode-v2.4.13"))' "$MANIFEST")"
EXPECTED_SHA="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))["rootfsSha256"])' "$MANIFEST")"
CLI_ARCHIVE_URL="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1])).get("cliArchiveUrl", ""))' "$MANIFEST")"
CLI_SHA_URL="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1])).get("cliShaUrl", ""))' "$MANIFEST")"
RELEASE_URL="${REDCODE_BUNDLED_RUNTIME_URL:-https://github.com/${REPO}/releases/download/${DEFAULT_TAG}/ubuntu-rootfs.tar.gz}"

mkdir -p "$(dirname "$OUT")"

if [[ -f "$OUT" && -f "$STAMP" ]] && [[ "$(cat "$STAMP")" == "$RUNTIME_VERSION" ]]; then
  echo "Bundled Redcode runtime archive already ready: $OUT ($RUNTIME_VERSION)"
  exit 0
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

BASE_ARCHIVE="${TMP_DIR}/ubuntu-rootfs-base.tar.gz"
echo "Fetching base Ubuntu rootfs bundle ($DEFAULT_TAG)..."
FALLBACK_RELEASE_URL="https://github.com/redcodecli/Redcode-Agent/releases/download/${DEFAULT_TAG}/ubuntu-rootfs.tar.gz"
if ! curl -fL --retry 3 --retry-delay 5 -o "$BASE_ARCHIVE" "$RELEASE_URL"; then
  if [[ "$RELEASE_URL" != "$FALLBACK_RELEASE_URL" ]]; then
    echo "Fallback: fetching base Ubuntu rootfs bundle from redcodecli/Redcode-Agent..."
    curl -fL --retry 3 --retry-delay 5 -o "$BASE_ARCHIVE" "$FALLBACK_RELEASE_URL"
  else
    exit 1
  fi
fi
ACTUAL_SHA="$(sha256sum "$BASE_ARCHIVE" | awk '{print $1}')"
if [[ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]]; then
  echo "ERROR: Downloaded base runtime SHA-256 mismatch: $ACTUAL_SHA != $EXPECTED_SHA" >&2
  exit 1
fi

if [[ -z "$CLI_ARCHIVE_URL" ]]; then
  mv -f "$BASE_ARCHIVE" "$OUT"
  printf '%s\n' "$RUNTIME_VERSION" > "$STAMP"
  echo "Bundled runtime ready for packaging: $OUT ($EXPECTED_SHA)"
  exit 0
fi

CLI_ARCHIVE="${TMP_DIR}/redcode-linux-arm64.tar.gz"
echo "Fetching Redcode CLI binary ($CLI_ARCHIVE_URL)..."
curl -fL --retry 3 --retry-delay 5 -o "$CLI_ARCHIVE" "$CLI_ARCHIVE_URL"
if [[ -n "$CLI_SHA_URL" ]]; then
  curl -fL --retry 3 --retry-delay 5 -o "${TMP_DIR}/SHA256SUMS" "$CLI_SHA_URL"
  EXPECTED_CLI_SHA="$(grep 'redcode-linux-arm64\.tar\.gz' "${TMP_DIR}/SHA256SUMS" | head -n1 | awk '{print $1}')"
  if [[ -n "$EXPECTED_CLI_SHA" ]]; then
    ACTUAL_CLI_SHA="$(sha256sum "$CLI_ARCHIVE" | awk '{print $1}')"
    if [[ "$ACTUAL_CLI_SHA" != "$EXPECTED_CLI_SHA" ]]; then
      echo "ERROR: Redcode CLI SHA-256 mismatch: $ACTUAL_CLI_SHA != $EXPECTED_CLI_SHA" >&2
      exit 1
    fi
  fi
fi

mkdir -p "${TMP_DIR}/cli"
tar -xzf "$CLI_ARCHIVE" -C "${TMP_DIR}/cli"
REDCODE_BIN="$(find "${TMP_DIR}/cli" -type f -name redcode | head -n 1)"
if [[ -z "$REDCODE_BIN" || ! -f "$REDCODE_BIN" ]]; then
  echo "ERROR: redcode binary not found inside $CLI_ARCHIVE" >&2
  exit 1
fi

echo "Merging Redcode CLI binary into bundled rootfs stream..."
TMP_OUT="${OUT}.tmp"
rm -f "$TMP_OUT"
python3 - "$BASE_ARCHIVE" "$REDCODE_BIN" "$TMP_OUT" <<'PY'
import io, os, sys, tarfile

base_path, bin_path, out_path = sys.argv[1], sys.argv[2], sys.argv[3]
target_norm = "usr/local/bin/redcode"
skip_norms = {"usr/local/bin/opencode", "usr/local/bin/.opencode-upstream-v1"}

bin_size = os.path.getsize(bin_path)
if bin_size < 1_000_000:
    raise SystemExit(f"Invalid redcode binary size: {bin_size}")

replaced = False
with tarfile.open(base_path, "r:gz") as src:
    with tarfile.open(out_path, "w:gz", format=src.format, compresslevel=6) as dst:
        for member in src:
            norm = member.name.lstrip("./")
            if norm in skip_norms:
                continue
            if norm == target_norm:
                ti = tarfile.TarInfo(name=member.name)
                ti.size = bin_size
                ti.mode = 0o755
                ti.uid = 0
                ti.gid = 0
                ti.uname = "root"
                ti.gname = "root"
                ti.mtime = member.mtime
                with open(bin_path, "rb") as bf:
                    dst.addfile(ti, bf)
                replaced = True
            elif member.isreg():
                f = src.extractfile(member)
                dst.addfile(member, f)
            else:
                dst.addfile(member)
        if not replaced:
            ti = tarfile.TarInfo(name="./usr/local/bin/redcode")
            ti.size = bin_size
            ti.mode = 0o755
            ti.uid = 0
            ti.gid = 0
            ti.uname = "root"
            ti.gname = "root"
            with open(bin_path, "rb") as bf:
                dst.addfile(ti, bf)

print("Merged redcode binary into rootfs:", bin_size, "bytes (replaced=" + str(replaced) + ")")
PY

mv -f "$TMP_OUT" "$OUT"
printf '%s\n' "$RUNTIME_VERSION" > "$STAMP"
echo "Bundled Redcode runtime ready for packaging: $OUT ($RUNTIME_VERSION)"
