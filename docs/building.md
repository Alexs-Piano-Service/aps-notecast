# Building APS NoteCast

## Requirements

- Android SDK 36 and SDK Build Tools 36.0.0 (installed directly or through Android Studio)
- JDK 17
- An Android device or emulator running Android 8.0 or newer

The project uses Android Gradle Plugin 9.0.1, the checked-in Gradle 9.1.0 wrapper, and AGP's built-in Kotlin support with Kotlin and the Compose compiler pinned to 2.3.21. Use the repository wrapper for all builds so the Gradle version stays compatible with the Android plugin. If importing into Android Studio, use a version that supports AGP 9.0.

Build, test, and lint from the repository root:

```bash
python3 scripts/check-translations.py
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

Install and start the debug build:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.alexanderpeppe.notecast/com.alexanderpeppe.pianobeam.MainActivity
```

Use a physical Android device for Bluetooth LE MIDI, USB MIDI, foreground media controls, and real disconnect testing.

## Release optimization checks

Release builds enable R8 code optimization and resource shrinking. AGP 9 uses optimized resource shrinking to analyze code and resource references together. Debug and hardware-test builds remain unminified for development and automated tests.

Build the optimized release artifacts without signing credentials:

```bash
./gradlew :app:assembleRelease :app:bundleRelease :app:lintRelease
```

The unsigned APK is written to `app/build/outputs/apk/release/app-release-unsigned.apk` and the unsigned App Bundle to `app/build/outputs/bundle/release/app-release.aab`.

Before distributing a signed release, smoke-test that release on a test device using [TESTING.md](../TESTING.md). Check startup and bundled demo files, localized labels and artwork, file import/export, foreground notification controls, and MIDI playback/recording. Debug unit tests do not exercise the optimized release artifact.

## Signed releases

Run:

```bash
scripts/build-release-apk.sh
scripts/build-release-bundle.sh
```

The release script reads these values from `~/.aps-notecast-signing.env` by default:

```text
APS_NOTECAST_KEYSTORE
APS_NOTECAST_KEY_ALIAS
APS_NOTECAST_KEYSTORE_PASSWORD
# Optional when the key password differs from the keystore password:
APS_NOTECAST_KEY_PASSWORD
```

Use shell assignments such as `APS_NOTECAST_KEY_ALIAS='notecast'` in that file; `export` is optional. Both scripts accept a separate key password, defaulting to `APS_NOTECAST_KEYSTORE_PASSWORD`, and pass passwords to the signer through environment variables. Set `APS_NOTECAST_SIGNING_ENV=/path/to/signing.env` to use another file. The signed artifacts are written to:

```text
app/build/outputs/apk/release/aps-notecast-release-signed.apk
app/build/outputs/bundle/release/aps-notecast-release-signed.aab
```

In VS Code, the same workflow is available from **Terminal → Run Build Task → Build signed release App Bundle**.

Before publishing, confirm the APK version with `aapt dump badging`, verify its signing certificate with `apksigner verify --print-certs`, and compare it with the previous release. Create the release tag at the exact commit used to build the artifacts. Check store version codes separately before upload, and update `.fdroid.yml` only with a verified source tag; its checked-in build entries currently stop at 0.1.2/code 3. See the [0.1.16 review and remaining device checks](../TESTING.md#0116-release-review) for the current release status.

## Project structure

- `app/src/main/java/com/alexanderpeppe/pianobeam/MainActivity.kt` — Jetpack Compose library, connection, playback, recording, and app-info UI.
- `app/src/main/java/com/alexanderpeppe/pianobeam/service/NoteCastService.kt` — MIDI connections, playback, media session, notification, recording, reconnect, and diagnostics.
- `app/src/main/java/com/alexanderpeppe/pianobeam/data/` — library metadata, settings models, and persistence.
- `app/src/main/java/com/alexanderpeppe/pianobeam/midi/` — Standard MIDI File parser, writer, routing, merge, and note-state logic.
- `app/src/main/java/com/alexanderpeppe/pianobeam/ui/` — theme and settings UI.
- `app/src/main/res/raw/` — bundled public-domain demo MIDI files.
- `app/src/main/res/drawable-nodpi/` — app and brand artwork.
- `fastlane/metadata/android/` — Android store metadata and changelogs.

## Languages

Android locale resources are present for English, Spanish, French, German, Italian, Portuguese, Portuguese (Brazil), Dutch, Polish, Japanese, Korean, Simplified Chinese, and Bulgarian. Keep stable user-facing Compose strings in Android resources so they can be localized consistently.

Run `python3 scripts/check-translations.py` to verify declared locale directories, duplicate/missing/extra string keys, and Java format arguments. The 0.1.16 resources contain 651 translatable strings in each of the 12 non-English locales. The About screen labels are included; the removal-policy URL remains language-independent. This check establishes resource completeness, not native-speaker approval or layout fit. Use Android lint alongside it and check longer labels on a device at a larger font size.

Store metadata under `fastlane/metadata/android/` is currently English only. App translations and translated store listings are separate.

See [CONTRIBUTING.md](../CONTRIBUTING.md) for code style and pull-request expectations, and [TESTING.md](../TESTING.md) for device and player-piano test procedures.
