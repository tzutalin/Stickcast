#!/usr/bin/env bash
# Cross-compile OpenSSL (libcrypto) and libplist as static libs for Android.
# Usage: scripts/build_deps.sh [--force]
# Output: app/src/main/cpp/third_party/<abi>/{lib/libcrypto.a,lib/libplist-2.0.a,include/{openssl,plist}}
set -euo pipefail

FORCE=0
[[ "${1:-}" == "--force" ]] && FORCE=1

OPENSSL_VERSION=3.5.10   # 3.5 is an LTS series
OPENSSL_SHA256=809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03
OPENSSL_URL="https://github.com/openssl/openssl/releases/download/openssl-${OPENSSL_VERSION}/openssl-${OPENSSL_VERSION}.tar.gz"

PLIST_VERSION=2.9.0
PLIST_SHA256=4319a1c0941d8f6613246d107943a153b54cc0cfc55ae40ab735a1fe253b915e
PLIST_URL="https://github.com/libimobiledevice/libplist/releases/download/${PLIST_VERSION}/libplist-${PLIST_VERSION}.tar.bz2"

API=25
NDK="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/28.2.13676358}"
ABIS=(armeabi-v7a arm64-v8a)

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC="$ROOT/build/deps-src"
OUT="$ROOT/app/src/main/cpp/third_party"

case "$(uname -s)" in
  Darwin) HOST_TAG=darwin-x86_64 ;;
  Linux)  HOST_TAG=linux-x86_64 ;;
  *) echo "unsupported host" >&2; exit 1 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
[[ -d "$TOOLCHAIN" ]] || { echo "NDK toolchain not found: $TOOLCHAIN" >&2; exit 1; }
export ANDROID_NDK_ROOT="$NDK"
export PATH="$TOOLCHAIN/bin:$PATH"
JOBS="$(sysctl -n hw.ncpu 2>/dev/null || nproc)"

triple_for() { case "$1" in armeabi-v7a) echo armv7a-linux-androideabi;; arm64-v8a) echo aarch64-linux-android;; esac; }
ossl_target_for() { case "$1" in armeabi-v7a) echo android-arm;; arm64-v8a) echo android-arm64;; esac; }

# fetch <url> <sha256> <dir-name> <file-name>: download into a fresh dir, verify, extract into <dir>/src
fetch() {
  local url="$1" sha="$2" dir="$SRC/$3" file="$4"
  if [[ -d "$dir/src" ]]; then return; fi
  rm -rf "$dir"; mkdir -p "$dir"
  curl -fsSL -o "$dir/$file" "$url"
  echo "$sha  $dir/$file" | shasum -a 256 -c - >/dev/null \
    || { echo "SHA-256 mismatch for $file" >&2; rm -rf "$dir"; exit 1; }
  mkdir "$dir/src"
  tar -xf "$dir/$file" -C "$dir/src" --strip-components=1
}

mkdir -p "$SRC" "$OUT"
fetch "$OPENSSL_URL" "$OPENSSL_SHA256" "openssl-$OPENSSL_VERSION" "openssl-$OPENSSL_VERSION.tar.gz"
fetch "$PLIST_URL" "$PLIST_SHA256" "libplist-$PLIST_VERSION" "libplist-$PLIST_VERSION.tar.bz2"

build_openssl() {
  local abi="$1" prefix="$OUT/$1" work="$SRC/openssl-$OPENSSL_VERSION/build-$1"
  rm -rf "$work"; cp -R "$SRC/openssl-$OPENSSL_VERSION/src" "$work"
  ( cd "$work"
    ./Configure "$(ossl_target_for "$abi")" -D__ANDROID_API__=$API \
      no-shared no-tests no-apps no-docs --api=1.1.1 -fPIC -O2 \
      --prefix="$prefix" --openssldir="$prefix/ssl" --libdir=lib >/dev/null
    make -j"$JOBS" build_libs >/dev/null
    make install_dev >/dev/null )
  rm -rf "$prefix/ssl" "$prefix/lib/pkgconfig" "$prefix/lib/cmake" "$prefix/lib/libssl.a"
}

build_plist() {
  local abi="$1" prefix="$OUT/$1" triple work
  triple="$(triple_for "$abi")"; work="$SRC/libplist-$PLIST_VERSION/build-$abi"
  rm -rf "$work"; cp -R "$SRC/libplist-$PLIST_VERSION/src" "$work"
  ( cd "$work"
    export CC="${triple}${API}-clang" CXX="${triple}${API}-clang++" AR=llvm-ar RANLIB=llvm-ranlib STRIP=llvm-strip
    export CFLAGS="-fPIC -O2" CXXFLAGS="-fPIC -O2"
    ./configure --host="$triple" --prefix="$prefix" --without-cython --enable-static --disable-shared >/dev/null
    make -j"$JOBS" >/dev/null
    make -C include install >/dev/null
    make -C src install >/dev/null )
  # keep only the C library + headers
  rm -rf "$prefix/lib/pkgconfig" "$prefix/lib"/libplist++-2.0.* "$prefix/lib"/*.la
  rm -rf "$prefix/include/plist/"*.h++ "$prefix/bin" "$prefix/share"
}

for abi in "${ABIS[@]}"; do
  lib="$OUT/$abi/lib"
  if [[ $FORCE -eq 0 && -f "$lib/libcrypto.a" && -d "$OUT/$abi/include/openssl" ]]; then
    echo "[$abi] openssl: present, skipping"
  else
    echo "[$abi] building openssl $OPENSSL_VERSION"; build_openssl "$abi"
  fi
  if [[ $FORCE -eq 0 && -f "$lib/libplist-2.0.a" && -d "$OUT/$abi/include/plist" ]]; then
    echo "[$abi] libplist: present, skipping"
  else
    echo "[$abi] building libplist $PLIST_VERSION"; build_plist "$abi"
  fi
done

echo "== Summary =="
for abi in "${ABIS[@]}"; do ls -l "$OUT/$abi/lib/libcrypto.a" "$OUT/$abi/lib/libplist-2.0.a"; done
