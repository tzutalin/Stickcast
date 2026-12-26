# Stickcast

Stickcast is a free, open-source alternative to AirScreen for Amazon Fire TV. Install it on your own Fire TV Stick ([download the APK](https://github.com/tzutalin/Stickcast/releases/latest), no build needed) and it shows up as an AirPlay target on your home network:

- **Screen mirroring with sound** from an iPhone, iPad or Mac (Control Center → Screen Mirroring).
- **Video casting**: tap the AirPlay icon in a video player and the TV plays the video stream itself (HLS), not a mirror of your screen.

You can use it on your own devices at home, with no account, subscription, ads or analytics. You can also build it yourself, change it and share it under the GPL (see [License](#license)).

It is built on the [UxPlay](https://github.com/FDH2/UxPlay) protocol library (C, built with the Android NDK) and a small JNI bridge. The decoding, playback and TV UI are in Kotlin.

Status: tested on a Fire TV Stick HD (Fire OS 7, API 28) with a current iPhone. Use it on a trusted home Wi-Fi only. AirPlay has no access control here, so anyone on the same network can cast to the TV (see `docs/security.md`).

"AirPlay" is a trademark of Apple Inc. "AirScreen" is a trademark of its owner. Stickcast is not affiliated with or endorsed by Apple, Amazon or the makers of AirScreen.

## How it works

```mermaid
flowchart LR
    subgraph Sender["iPhone / iPad / Mac"]
        CC["Control Center<br/>Screen Mirroring"]
        VP["Video player<br/>AirPlay button"]
    end

    subgraph TV["Fire TV running Stickcast"]
        MDNS["mDNS advertiser<br/>(name: Stickcast)"]
        UX["UxPlay core (C, NDK)<br/>pairing, FairPlay, RTSP, RTP"]
        JNI["JNI bridge"]
        SVC["ReceiverService<br/>(background service)"]
        VR["VideoRenderer<br/>H.264 → MediaCodec"]
        AR["AudioRenderer<br/>AAC-ELD → AudioTrack"]
        HLS["Cast player<br/>Media3 / ExoPlayer (HLS)"]
        SCREEN["TV screen + speakers"]
    end

    Sender -. "1. finds it on Wi-Fi (mDNS)" .-> MDNS
    CC -- "2a. mirror: encrypted screen + audio stream" --> UX
    VP -- "2b. cast: video URL (HLS)" --> UX
    UX --> JNI --> SVC
    SVC -- mirroring --> VR --> SCREEN
    SVC -- mirroring --> AR --> SCREEN
    SVC -- casting --> HLS --> SCREEN
```

1. Stickcast advertises itself on the local network with mDNS, so it appears in the sender's AirPlay list.
2. When you pick it, the sender and UxPlay do the AirPlay handshake (pairing and FairPlay key exchange).
   - **Mirroring:** the sender streams its screen as H.264 video and AAC-ELD audio. Stickcast decodes both with the Fire TV's hardware decoders.
   - **Casting:** the sender passes the video's stream address. Stickcast plays it directly with ExoPlayer, while the sender controls play, pause and seek. The phone is free to do other things, and the video plays at full quality.
3. When the sender stops, or you press Back or Home on the remote, the session ends and Stickcast returns to its idle screen.

Everything stays on your local network. Stickcast has no servers.

## Install on Fire TV

Stickcast is not in the Amazon Appstore yet, so you install it yourself ("sideloading"). It takes about 10 minutes.

You don't need to build anything: download the ready-made, signed APK (`Stickcast.apk`) from the [Releases page](https://github.com/tzutalin/Stickcast/releases/latest) and install it with either option below. Building from source (see [Setup](#setup)) is only needed if you want to change the code. The menu names below are from Fire OS 7 and may differ slightly on other versions.

### 1. Turn on Developer Options

1. On the Fire TV, open **Settings** (gear icon) → **My Fire TV**.
2. If you see **Developer Options**, skip to step 2.
3. Otherwise open **About**, highlight your device name (for example "Fire TV Stick") and press the **select** button on the remote **7 times**. A message says "You are now a developer".
4. Press Back. **Developer Options** now appears under **My Fire TV**.

### 2. Allow installing the app

Pick one of the two ways below.

**Option A: on the TV with the Downloader app (no computer needed)**

1. On the Fire TV home screen, search for **Downloader** (by AFTVnews) and install it. It's free.
2. Go to **Settings → My Fire TV → Developer Options → Install unknown apps** (older versions call it **Apps from Unknown Sources**) and turn it **ON** for **Downloader**.
3. Open Downloader and allow file access if it asks.
4. In the URL box, enter the APK link from the [Releases page](https://github.com/tzutalin/Stickcast/releases/latest), for example `https://github.com/tzutalin/Stickcast/releases/latest/download/Stickcast.apk`. Then select **Go**.
5. When the download finishes, select **Install**, then **Open**.
6. Optional: delete the downloaded APK when Downloader offers to, to save space.

**Option B: from a computer with adb**

1. Go to **Settings → My Fire TV → Developer Options** and turn on **ADB debugging**.
2. Find the TV's IP address in **Settings → My Fire TV → About → Network**.
3. On a computer on the same Wi-Fi, install the [Android platform-tools](https://developer.android.com/tools/releases/platform-tools) (for example `brew install android-platform-tools` on macOS).
4. Download the APK from the [Releases page](https://github.com/tzutalin/Stickcast/releases/latest), or build it yourself (see [Development](#development)).
5. Connect and install:

   ```
   adb connect <tv-ip>:5555
   adb install Stickcast.apk
   ```

6. The first time, the TV asks **"Allow USB debugging?"**. Check **Always allow from this computer** and select **OK**, then run `adb install` again if it failed.
7. When you're done, you can turn **ADB debugging** off again.

### 3. First run

1. Open Stickcast from **Your Apps & Channels** (hold the Home button → **Apps**). You can move it to the front of the row so it's easy to find.
2. The idle screen shows the receiver name. Stickcast keeps running in the background after that, and starts again after a reboot.
3. Follow [Usage](#usage) to mirror or cast.

To update, install the new APK the same way. Your settings are kept. To remove it, go to **Settings → Applications → Manage Installed Applications → Stickcast → Uninstall**.

If Stickcast doesn't appear on the iPhone, check that both devices are on the same Wi-Fi network (not a guest network) and that the router doesn't block devices from seeing each other (often called "AP isolation" or "client isolation").

## Usage

1. Install Stickcast on the Fire TV (see [Install on Fire TV](#install-on-fire-tv)).
2. Open it once. The receiver then keeps running in the background. It also starts after the TV reboots ("Start on boot" in Settings, on by default).
3. On the iPhone, iPad or Mac, connect to the same Wi-Fi network as the TV.
4. To mirror, open Control Center → Screen Mirroring and pick the receiver, which is called "Stickcast" by default. No PIN is asked for.
5. To cast a video, tap the AirPlay icon in the video player and pick the receiver.
6. To stop, end mirroring on the sender, or press Back or Home on the remote.

To rename the receiver or change "Start on boot", open Stickcast → Settings. Names are limited to 50 bytes (UTF-8) because of the mDNS instance-name limit. A rename during an active session takes effect after the session ends. Settings also has the open-source licenses.

## Setup

This section is for building Stickcast from source. To just use it, download the prebuilt `Stickcast.apk` from the [Releases page](https://github.com/tzutalin/Stickcast/releases/latest) and follow [Install on Fire TV](#install-on-fire-tv).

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
