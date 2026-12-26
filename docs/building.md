# Building

## Requirements

- JDK 17 to 21 for Gradle (AGP 8.13 does not run on newer JDKs, such as JDK 27). The repo's `gradle.properties` sets `org.gradle.java.home` to Homebrew's `openjdk@21` (`brew install openjdk@21`). This is a deliberate single-developer setting: on another machine or CI, edit that path, remove the line when `JAVA_HOME` already points at JDK 17-21, or override it in `~/.gradle/gradle.properties`.
- Android SDK with compileSdk 36 and **NDK 28.2.13676358** (pinned as `ndkVersion` in `app/build.gradle.kts`; `scripts/build_deps.sh` looks for it at `$ANDROID_NDK_HOME`, default `~/Library/Android/sdk/ndk/28.2.13676358`).
- `git`, `curl`, `perl`, `make` for the dependency and vendoring scripts.

## One-time native setup

1. `scripts/build_deps.sh` downloads OpenSSL 3.5.10 (LTS) and libplist 2.9.0, verifies their pinned SHA-256 hashes, and cross-compiles static `libcrypto.a` and `libplist-2.0.a` with the NDK (API 25) for `armeabi-v7a` and `arm64-v8a`. Results go to `app/src/main/cpp/third_party/<abi>/{lib,include}` (git-ignored) and are linked by the native AirPlay library. It is idempotent and skips existing outputs; pass `--force` to rebuild.
2. `scripts/fetch_uxplay.sh` is only needed to re-vendor UxPlay. The vendored sources are already committed in `app/src/main/cpp/uxplay/`. The script clones UxPlay at the pinned commit `026f9ba` (upstream master, 1.74-experimental; the last tag v1.73.7 lacks the internal `mdnsd` and `fairplay_v2`), copies `lib/` without `lib/dns_sd/` plus `LICENSE`, writes `VERSION`, and then applies every `app/src/main/cpp/uxplay-patches/*.patch` in lexical order with `git apply`. Each local patch is documented in `app/src/main/cpp/uxplay/PATCHES.md` (currently one: `0001-android-mdns-hostname.patch`). To add a patch, put it in `uxplay-patches/`, list it in `PATCHES.md`, and re-run the script (it keeps `PATCHES.md`).

## Build and test

```
./gradlew testDebugUnitTest        # JVM unit tests (Robolectric)
./gradlew lintDebug
./gradlew assembleDebug            # debug APK, both ABIs
./gradlew assembleRelease          # R8-minified release APK (signed if a keystore is configured)
```

The native library is built by CMake (`app/src/main/cpp/CMakeLists.txt`) for both ABIs with `-fstack-protector-strong -D_FORTIFY_SOURCE=2`. See `docs/release.md` for signing and store upload, and `docs/security.md` for the security model.
