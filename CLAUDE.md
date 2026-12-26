# Agent instructions for Stickcast

`AGENTS.md` is a symlink to this file, so edit `CLAUDE.md` only. These instructions apply to Claude Code and any other coding agent working in this repo.

## What this is

Stickcast is a GPL-3.0-or-later AirPlay receiver for Amazon Fire TV. It supports screen mirroring with sound and HLS video casting from iPhone, iPad and Mac. The stack is the vendored UxPlay C library (NDK), a JNI bridge, and a Kotlin app (`com.tzuta.stickcast`). The main target is a Fire TV Stick on Fire OS 7 (API 28). minSdk is 25, targetSdk 34, and the ABIs are `armeabi-v7a` and `arm64-v8a`.

## Commands

```
scripts/build_deps.sh                         # once: OpenSSL + libplist static libs (git-ignored output)
./gradlew testDebugUnitTest                   # unit tests (Robolectric, no device)
./gradlew lintDebug
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease   # full check, run before every commit
```

Gradle needs JDK 17-21 (see `org.gradle.java.home` in `gradle.properties`). The NDK is pinned at 28.2.13676358.

Device checks use `adb connect <tv-ip>:5555`, `adb install -r app/build/outputs/apk/debug/app-debug.apk` and `adb logcat`. Debug and release builds are signed with different keys, so uninstall before switching between them. Uninstalling wipes the stored receiver name and pairing key.

## Architecture

- `nativebridge/AirPlayNative.kt` and `app/src/main/cpp/bridge/airplay_jni.c` form the JNI boundary. The C side caches the `AirPlayNative$Listener` class and its method IDs, and exports `Java_com_tzuta_stickcast_nativebridge_AirPlayNative_*`.
- `service/ReceiverService.kt` is a foreground service (`connectedDevice`) that owns the native server, renderers, HLS player and network tracking. `service/ReceiverState.kt` is a pure reducer for the receiver state. Keep state transitions there and keep them testable.
- `media/` contains `VideoRenderer` (H.264 via MediaCodec), `AudioRenderer` (AAC-ELD to AudioTrack) and `CastController`/`ExoPlayerFacade` (Media3 HLS).
- `ui/` activities are displays only. They bind to the service through `ServiceBinding` and attach surfaces or players.
- `settings/AppSettings.kt` stores the receiver name (sanitized, max 50 UTF-8 bytes, because UxPlay's mDNS instance name is `<12-hex MAC>@name`) and the start-on-boot flag.

## Rules

- **Threading.** Listener callbacks arrive on UxPlay's native threads. They must return quickly and may only touch thread-safe renderers, `dispatch`, or post to main. Only `nativeExecutor` calls `NativeServer.start`/`stop`. Never call stop from a callback, because it joins the callback threads and deadlocks.
- **Prefs names are permanent.** `DeviceIdentity.PREFS_NAME = "spike"` holds the MAC. Changing it changes the receiver's identity and breaks existing pairings. The settings prefs file is `"settings"`.
- **JNI and R8.** Renaming or moving anything in `nativebridge/` requires updating the C function names and `LISTENER_CLASS` in `airplay_jni.c`, and the keep rules in `app/proguard-rules.pro`. Verify the release build with `nm -D` on `libairplay.so` and a device run of the release APK.
- **Vendored UxPlay.** Do not edit `app/src/main/cpp/uxplay/` directly. Add a patch to `app/src/main/cpp/uxplay-patches/`, document it in `app/src/main/cpp/uxplay/PATCHES.md`, and re-vendor with `scripts/fetch_uxplay.sh`.
- **Licenses.** New dependencies must be GPL-3.0 compatible. Add their notice and license text to `app/src/main/assets/licenses.txt` (and `assets/licenses/` if it uses a new license). Keep the source URL in that file current.
- **Tests.** Use TDD. Add or update unit tests with every behavior change. `testDebugUnitTest` and `lintDebug` must pass, and no new lint warnings may be introduced. Mirroring, casting and media changes also need a check on a real device; list what you checked in the commit or PR.
- **Secrets and privacy.** Never commit keystores, `keystore.properties`, passwords, device IPs or personal data. Release signing reads `keystore.properties` (git-ignored) or `STICKCAST_KEYSTORE_PROPS`. Never print signing passwords. The app has no analytics or network calls beyond AirPlay; keep it that way unless `docs/privacy.html` is updated too.
- **User-visible strings** go in `res/values/strings.xml`. Keep "AirPlay" and "AirScreen" out of the app name (trademarks).
- **Git.** Use small commits with conventional prefixes (`feat:`, `fix:`, `docs:`, `release:`). Do not force-push shared branches. Ask before pushing.

## Docs

- `README.md`: overview, setup, usage
- `docs/building.md`: toolchain and native dependencies
- `docs/release.md`: signing, Amazon Live App Testing, on-device checklist
- `docs/security.md`: security model (no access control; trusted LAN only)
- `docs/privacy.html`: privacy policy

Update these docs when a change affects them.
