# Fire TV AirPlay Receiver

An Android app for Fire TV that shows up as an AirPlay target on your home network. An iPhone, iPad or Mac can mirror its screen (with sound) to the TV, or cast a video (HLS) to it. It uses the vendored UxPlay protocol library (C, built with the NDK) through a small JNI bridge, with Kotlin for decoding, playback and the TV UI.

Status: private testing on a Fire TV Stick HD (Fire OS 7). No analytics, accounts or ads. Use it on a trusted home Wi-Fi only (see `docs/security.md`).

## Build and test

```
scripts/build_deps.sh              # once: OpenSSL + libplist for both ABIs
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

Requirements (JDK 17-21, NDK 28.2.13676358) and details are in `docs/building.md`.

## Docs

- `docs/building.md`: toolchain, native dependencies, vendoring UxPlay and its patches
- `docs/release.md`: signing, Amazon Live App Testing, on-device checklist
- `docs/security.md`: security model and limits
- `docs/privacy.html`: privacy policy
- `docs/spike-result.md`: device spike results
- `docs/superpowers/specs/` and `docs/superpowers/plans/`: design and implementation plan
- `app/src/main/cpp/uxplay/PATCHES.md`: vendored UxPlay version and local patches

## License

GPL-3.0, see `LICENSE`. Bundled third-party licenses are listed in the app (Settings, Open-source licenses).
