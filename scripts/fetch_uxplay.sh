#!/usr/bin/env bash
# Vendor UxPlay's protocol library (lib/ minus lib/dns_sd/) plus LICENSE into
# app/src/main/cpp/uxplay/, then re-apply local Android patches from
# app/src/main/cpp/uxplay-patches/*.patch (in lexical order).
# Usage: scripts/fetch_uxplay.sh
set -euo pipefail

# Pinned to an unreleased master commit (1.74-experimental line): the last tag,
# v1.73.7, lacks the internal mdnsd backend (lib/mdnsd) and lib/fairplay_v2.
UXPLAY_COMMIT=026f9ba0a59d41002958e32f594c50d4be12c687
UXPLAY_REPO=https://github.com/FDH2/UxPlay.git

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="$ROOT/app/src/main/cpp/uxplay"
PATCHES="$ROOT/app/src/main/cpp/uxplay-patches"

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

git clone --quiet "$UXPLAY_REPO" "$TMP/UxPlay"
git -C "$TMP/UxPlay" -c advice.detachedHead=false checkout --quiet "$UXPLAY_COMMIT"
COMMIT="$(git -C "$TMP/UxPlay" rev-parse HEAD)"
[[ "$COMMIT" == "$UXPLAY_COMMIT" ]] || { echo "commit mismatch: $COMMIT" >&2; exit 1; }

# Keep our own docs (PATCHES.md) across re-vendoring.
KEEP="$TMP/keep"
mkdir -p "$KEEP"
[[ -f "$DEST/PATCHES.md" ]] && cp "$DEST/PATCHES.md" "$KEEP/"

rm -rf "$DEST"
mkdir -p "$DEST"
cp -R "$TMP/UxPlay/lib" "$DEST/lib"
rm -rf "$DEST/lib/dns_sd"
cp "$TMP/UxPlay/LICENSE" "$DEST/LICENSE"
printf 'UxPlay master %s (unreleased 1.74-experimental) from %s\n' "$COMMIT" "$UXPLAY_REPO" > "$DEST/VERSION"
[[ -f "$KEEP/PATCHES.md" ]] && cp "$KEEP/PATCHES.md" "$DEST/"

shopt -s nullglob
for p in "$PATCHES"/*.patch; do
  echo "applying $(basename "$p")"
  git -C "$ROOT" apply --directory=app/src/main/cpp/uxplay "$p"
done

echo "Vendored UxPlay $COMMIT into $DEST"
