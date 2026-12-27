# Release and Live App Testing guide

Target device for testing: Fire TV Stick HD (AFTSS, Fire OS 7, API 28, armeabi-v7a). The APK also contains arm64-v8a.

## 1. Build

```
./gradlew testDebugUnitTest lintRelease bundleRelease assembleRelease
```

Outputs:

- APK: `app/build/outputs/apk/release/app-release.apk` (signed when a keystore is configured)
- AAB: `app/build/outputs/bundle/release/app-release.aab`
- R8 mapping: `app/build/outputs/mapping/release/mapping.txt` (keep a copy per release)

Version is set in `app/build.gradle.kts` (`versionCode`, `versionName`). Increase `versionCode` for every upload.

Verify the signature with `$ANDROID_HOME/build-tools/<ver>/apksigner verify --print-certs app-release.apk`.

## 2. Signing keystore

The upload keystore lives outside the repo:

- `~/.android/keystores/firetvmirror-upload.jks` (alias `upload`)
- `~/.android/keystores/firetvmirror-upload.properties` (store path and passwords)

The repo-root `keystore.properties` (gitignored) holds the same four keys: `storeFile`, `storePassword`, `keyAlias`, `keyPassword`. Alternatively set the env var `STICKCAST_KEYSTORE_PROPS` to the properties file path. With neither present, release builds are unsigned, so CI and test builds still work.

A relative `storeFile` resolves against the `app/` module directory, so use an absolute path.

Back up the `.jks` and the properties file (password manager or encrypted storage). Never commit either file. Amazon's default (check the console's app-signing / DRM setting, since this may change) is to re-sign the uploaded APK with an Amazon-managed key, so the Appstore build's signature differs from `release.apk`. Keep the upload key anyway: you need it if you opt out of Amazon signing or distribute the APK elsewhere.

## 3. Amazon Developer Console

Wording in the console changes over time; follow the equivalent step if a label differs.

1. Sign in at developer.amazon.com with your Amazon account email and open the Appstore console.
2. Apps and Games, Add new app, Android.
3. App information: title, short and long description, category (for example Utilities), keywords, support contact.
4. Upload the signed APK from step 1. The Appstore accepts APKs; if the console asks for an AAB, upload the `.aab` instead.
5. Device support: the app declares leanback as not required and touchscreen as not required. Select Fire TV Stick HD and the other Fire TV devices you want to support. Fire tablets can be excluded.
6. Content rating: complete the questionnaire (no user-generated content, no ads, no purchases).
7. Privacy policy URL: host `docs/privacy.html` somewhere public and paste its URL (see "Before public release").
8. Target API: the app targets API 34. Check the console's current minimum target-API requirement and raise `targetSdk` if needed.
9. Store assets (verify the sizes against the console's current requirements): icons and banner are in `docs/store/` (`icon-512.png`, `icon-114.png`, `banner-320x180.png`, regenerate with `python3 scripts/make_icons.py`). The console also needs at least three 1920x1080 screenshots. Capture them from the TV with `adb exec-out screencap -p > shot1.png`.
10. Save, then use Live App Testing rather than Submit for public release.

## 4. Live App Testing

1. In the app's page open Live App Testing (or Testing) and create a test, selecting the uploaded APK.
2. Add testers by email (the Amazon account that is signed in on the Fire TV).
3. Submit the test. Review is quicker than public publishing but not instant.
4. The tester accepts the invitation email, then installs the app from the Appstore on the TV (search or Your Apps).

## 5. Before public release

- The public app name is "Stickcast" (`app_name` in `strings.xml`). Keep "AirPlay" and "AirScreen" (third-party trademarks) out of the name.
- The GPL source URL in `app/src/main/assets/licenses.txt` is https://github.com/tzutalin/Stickcast. Push the exact source of each release (tag it) before uploading the APK.
- GitHub release: tag `vX.Y.Z`, then attach the signed APK as **`Stickcast.apk`**. The README's sideload guide links to `releases/latest/download/Stickcast.apk`, so keep that exact file name.
- Host the privacy policy at a public URL. With GitHub Pages serving `/docs` from the default branch, it is https://tzutalin.github.io/Stickcast/privacy.html.
- Capture the screenshots and finalize store text.

## 6. On-device release checklist

Debug, release and Appstore builds are signed with different keys, so `adb install -r` across them fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Uninstall first (this deletes the stored receiver name and the pairing key, so senders see it as a new receiver):

```
adb uninstall com.tzuta.stickcast
adb install release.apk
```

Uninstall any sideloaded copy before installing from the Appstore as well.

Install `release.apk` (or the Appstore build) and check:

- [ ] Mirror a phone/Mac screen: picture and sound
- [ ] Cast a YouTube video from a phone
- [ ] Cast a video from Safari
- [ ] Rotate the sending device while mirroring
- [ ] Pressing Home or Back on the TV ends the session cleanly and the receiver is available again
- [ ] Rename the receiver in Settings; the new name appears on the sender
- [ ] D-pad navigation in Idle and Settings screens, focus visible
- [ ] Receiver starts after TV reboot (boot start enabled)
- [ ] Licenses screen opens
- [ ] The Fire TV home row shows the app banner
- [ ] Stop mirroring from the iPhone Control Center: the TV returns to the idle screen (no black screen)
- [ ] Mirror to cast switch, second iPhone taking over, and a Wi-Fi toggle all recover

Expected, not a bug: a cast of a plain `http://` URL is refused unless its host is localhost or a private-LAN IP literal (`CastMedia.cleartextAllowed`); the log shows "refusing plain http:// cast". HTTPS sources, LAN-IP sources (for example a NAS at `http://192.168.1.10/...`) and the receiver's own localhost proxy work.
