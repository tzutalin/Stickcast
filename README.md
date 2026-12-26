# Stickcast

Stickcast is an open-source AirPlay receiver for Amazon Fire TV. Install it on a Fire TV Stick and it shows up as an AirPlay target on your home network:

- **Screen mirroring with sound** from an iPhone, iPad or Mac (Control Center → Screen Mirroring).
- **Video casting**: tap the AirPlay icon in a video player and the TV plays the video stream itself (HLS), not a mirror of your screen.

It is built on the [UxPlay](https://github.com/FDH2/UxPlay) protocol library (C, built with the Android NDK) and a small JNI bridge. The decoding, playback and TV UI are in Kotlin. There are no analytics, accounts or ads.

Status: tested on a Fire TV Stick HD (Fire OS 7, API 28) with a current iPhone. Use it on a trusted home Wi-Fi only. AirPlay has no access control here, so anyone on the same network can cast to the TV (see `docs/security.md`).

"AirPlay" is a trademark of Apple Inc. Stickcast is not affiliated with or endorsed by Apple or Amazon.

## Usage

1. Install Stickcast on the Fire TV, either from the Amazon Appstore or by sideloading an APK (see below).
2. Open it once. The receiver then keeps running in the background. It also starts after the TV reboots ("Start on boot" in Settings, on by default).
3. On the iPhone, iPad or Mac, connect to the same Wi-Fi network as the TV.
4. To mirror, open Control Center → Screen Mirroring and pick the receiver, which is called "Stickcast" by default. No PIN is asked for.
5. To cast a video, tap the AirPlay icon in the video player and pick the receiver.
6. To stop, end mirroring on the sender, or press Back or Home on the remote.

To rename the receiver or change "Start on boot", open Stickcast → Settings. Names are limited to 50 bytes (UTF-8) because of the mDNS instance-name limit. A rename during an active session takes effect after the session ends. Settings also has the open-source licenses.

## Setup

Requirements:

- JDK 17 to 21 to run Gradle. AGP 8.13 does not run on newer JDKs. `gradle.properties` points `org.gradle.java.home` at Homebrew's `openjdk@21` (`brew install openjdk@21`). On another machine, edit or remove that line, or override it in `~/.gradle/gradle.properties`.
- The Android SDK with compileSdk 36 and NDK **28.2.13676358**.
- `git`, `curl`, `perl` and `make`.

Build the native dependencies once. This downloads OpenSSL 3.5.10 and libplist 2.9.0, checks their pinned SHA-256 hashes, and cross-compiles static libraries for `armeabi-v7a` and `arm64-v8a` into `app/src/main/cpp/third_party/` (git-ignored):

```
scripts/build_deps.sh            # add --force to rebuild
```

The UxPlay sources are already vendored in `app/src/main/cpp/uxplay/`. `scripts/fetch_uxplay.sh` is only needed to re-vendor them. Full details are in `docs/building.md`.

## Development

```
./gradlew assembleDebug          # debug APK for both ABIs
./gradlew assembleRelease        # R8-minified release APK, signed if a keystore is configured
```

To install on a Fire TV, first turn on Settings → My Fire TV → Developer options → ADB debugging. Then:

```
adb connect <tv-ip>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat | grep -i -E "stickcast|airplay|uxplay"
```

Debug and release builds are signed with different keys, so run `adb uninstall com.tzuta.stickcast` before switching between them.

Project layout:

| Path | Contents |
|---|---|
| `app/src/main/java/com/tzuta/stickcast/nativebridge/` | `AirPlayNative` JNI wrapper, device identity, reset types |
| `app/src/main/java/com/tzuta/stickcast/service/` | `ReceiverService` (foreground service that owns the receiver), state reducer, boot receiver |
| `app/src/main/java/com/tzuta/stickcast/media/` | H.264 video renderer (MediaCodec), AAC-ELD audio renderer (AudioTrack), HLS cast controller (Media3) |
| `app/src/main/java/com/tzuta/stickcast/ui/` | Idle, mirror, cast, settings and licenses screens |
| `app/src/main/cpp/bridge/` | JNI bridge (`airplay_jni.c`) |
| `app/src/main/cpp/uxplay/` | Vendored UxPlay (`PATCHES.md` lists the local patches) |
| `app/src/main/cpp/uxplay-patches/` | Patches applied to UxPlay when re-vendoring |
| `scripts/` | Native dependency build, UxPlay vendoring, icon generation |
| `docs/` | Build, release, security and privacy docs |

## Testing

```
./gradlew testDebugUnitTest      # JVM unit tests (Robolectric)
./gradlew lintDebug
```

Run all checks before sending a change:

```
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

The unit tests cover the receiver state machine, the service lifecycle, renderers, the cast controller, settings and the UI screens. They run without a device. Changes to the native code or the media pipeline also need a check on a real Fire TV: mirroring with sound, casting a video, rotating the sender, Home and Back, and renaming. The on-device checklist is in `docs/release.md`.

## Release

Signing, Amazon Appstore upload and Live App Testing are covered in `docs/release.md`. The signing keystore and its passwords are kept outside the repo.

## Docs

- `docs/building.md`: toolchain, native dependencies, vendoring UxPlay
- `docs/release.md`: signing, Amazon Live App Testing, on-device checklist
- `docs/security.md`: security model and limits
- `docs/privacy.html`: privacy policy
- `docs/spike-result.md`: results of the first device spike
- `CLAUDE.md` (also linked as `AGENTS.md`): instructions for coding agents

## License

Stickcast is licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later). See `LICENSE`.

It includes UxPlay (GPL-3.0, with most files under LGPL-2.1-or-later), OpenSSL (Apache-2.0), libplist (LGPL-2.1), llhttp (MIT) and AndroidX Media3 (Apache-2.0). The full notices are in `app/src/main/assets/licenses.txt` and in the app under Settings → Open-source licenses.
