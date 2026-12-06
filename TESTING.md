# APS NoteCast field test notes

## 0.1.16 release review

Source/release review on 2026-12-04; live MIDI testing on 2026-12-05 (America/New_York). The release candidate is **0.1.16 / version code 20**. Code 20 is a version-only increment requested for Google Play; the functional and live hardware results below were obtained with code 19. The published [0.1.15 APK](https://github.com/Alexs-Piano-Service/aps-notecast/releases/tag/v0.1.15) was downloaded and its manifest verified as 0.1.15/code 18. Its SHA-256 is `a47d4039cefed215cb6a4fdecd054f3cf374a5b9b512f43ff26fbb202350005b`; its signing-certificate SHA-256 is `cd69f430592c6025fad5662746b91b96bd5f684d599750fa950ea2d385cc3346`.

The existing `v0.1.15` GitHub tag points to commit `bab6b655ca1b5f2aff76dce1fb5fae36d1a14249`, whose [Gradle configuration](https://github.com/Alexs-Piano-Service/aps-notecast/blob/v0.1.15/app/build.gradle.kts) declares 0.1.13/code 16. The uploaded APK and tagged source therefore disagree on version. For 0.1.16, create the tag from the exact reviewed commit used to build the APK and AAB. The existing tag has not been changed. F-Droid metadata still stops at 0.1.2/code 3 and needs a verified source tag before an F-Droid release; store-console release state was not inspected.

The review fixed unsafe restore of unrelated or incomplete JSON, rejected incomplete exports when a managed MIDI file is missing, corrected misleading translations, localized two previously English-only About labels, and repaired signing-file password handling. Regression tests first reproduced four restore failures, then passed after validation was added. Existing version-1 backups, linked-file backups, artwork, rollback after partial writes, and explicitly empty backups remain covered.

Repeatable checks:

```bash
python3 scripts/check-translations.py
python3 -m unittest discover -s scripts/hardware_test/tests
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug \
  :app:assembleHardwareTest :app:testHardwareTestUnitTest :app:lintHardwareTest \
  :app:assembleRelease :app:bundleRelease :app:lintRelease
```

Automated result: all 273 unit tests passed in each of the debug and hardware-test variants, all 71 Python harness tests passed, and debug/hardware-test APK plus optimized release APK/AAB builds succeeded. Debug, hardware-test, and release lint reported no errors; 444 debug / 444 hardware-test / 446 release warnings remain, mostly existing ellipsis typography, plural candidates, icons, style suggestions, and dependency update notices. These warnings were not suppressed or treated as proof of a device-level pass.

Locally signed candidate artifacts were built at `app/build/outputs/apk/release/aps-notecast-release-signed.apk` and `app/build/outputs/bundle/release/aps-notecast-release-signed.aab`. After the version-code increment, both artifacts were rebuilt and their embedded manifests confirmed 0.1.16/code 20 with application ID `com.alexanderpeppe.notecast`. Both artifact certificates match the published 0.1.15 certificate above. APK v2/v3 verification and AAB signature verification passed. Checksums are in the generated `build/release-review/0.1.16-SHA256SUMS` and `build/release-review/0.1.16-code20-SHA256SUMS`; artifact metadata is in `build/release-review/0.1.16-code20-artifacts.json`. These candidates include the working-tree changes; rebuild after committing the reviewed source before creating a release tag.

Translation coverage is 651/651 strings for each of Spanish, French, German, Italian, Portuguese, Brazilian Portuguese, Dutch, Polish, Japanese, Korean, Simplified Chinese, and Bulgarian, alongside default English. Format arguments and locale declarations match. Targeted wording corrections are not a complete native-speaker review. Store listing text is currently English only.

The signing scripts were also exercised against real unsigned APK/AAB files in a disposable staging directory with a no-op Gradle wrapper and disposable JKS keys. Both signed and verified with unexported shell assignments, spaces/punctuation in passwords, matching or separate key passwords, and rejected incorrect passwords. No fixture keys are distributed.

Before distribution, complete these remaining release checks:

1. Install the signed candidate over 0.1.15 on a test device and verify the existing library, playlists, linked-file permissions, song mixes, title preference, and pending recordings survive. Compare the candidate signing certificate with the fingerprint above.
2. On the optimized release, exercise import/export/restore, folder artwork, linked-file repair, per-song mixes, title-source changes, background notification controls, and recording recovery. Use a disposable library when deliberately testing bad backups; confirm the restore error preserves its songs and playlists.
3. Switch app language and check long selection buttons, mixer labels, the About screen, and notifications in portrait/landscape with a larger font size. Get fluent-speaker review for release-critical text.
4. The live BLE/USB transport checks are recorded below. Observe actual piano key/pedal and acoustic behavior separately, and complete power-loss/radio-loss recovery checks. These were not established by computer MIDI capture.
5. Confirm version-code availability in the intended store, date the changelog, commit the reviewed changes, rebuild/sign from that commit, and create the matching tag and release assets. Publishing and tagging are separate from this preparation.

## Live MIDI test run — 2026-12-05

The attached Pixel 6 Pro (Android 17) used the separate `com.alexanderpeppe.notecast.hardware` installation. The adapter advertised itself as **WIDI Core**. Both directions were verified through the computer's **U4MIDI WC MIDI 3** port, ALSA `28:2`: Android → BLE → adapter → computer for playback, and computer → adapter → BLE → Android for recording. The normal app installation and library were left unchanged.

The suite now contains 54 playback scenarios and four recording fixtures. Playback checks compare actual receiver message count, order, channels, and values against Android's send trace; static cases also check source note-on/off timing within 200 ms relative to the first note. Zero-velocity note-on and zero-velocity note-off are normalized as equivalent. Recording checks compare source events with captured events and independently parse the exported SMF, including timing within one 480-PPQ tick. Timing results describe relative spacing, including host buffering, rather than one-way Bluetooth latency.

Two failures found during testing were corrected:

- After 35 passes in the first run, Android rejected playback starts made by an ADB provider call while the app was in the background. The host now wakes and foregrounds the existing activity before starting playback or recording. The original failures remain in `build/hardware-test/2026-12-05-baseline-suite/`.
- The 1,152-note stress fixture delivered all source note events, but cleanup generated thousands of redundant note-offs because it counted cumulative note-ons even after their releases. The receiver captured 3,463 of 5,456 channel messages, with the first mismatch after the musical passage. Cleanup now keeps each pitch's peak overlapping voice count. Two unit regressions failed before the fix and passed afterward. The same live stress case then delivered **3,248/3,248** channel messages; stopping a 128-voice chord delivered **1,072/1,072**, and subsequent baseline playback delivered **876/876**. Failure evidence is in `2026-12-05-extended-suite/`; focused passing evidence is in `2026-12-05-cleanup-fix/`.

The recording bridge also protects takes by recording identity: stale test commands cannot read or cancel a replacement user take. Unit tests cover active/pending recording refusal, failed starts, replacement-take preservation, and restoration after failure. Test helpers and the ContentProvider are absent from the optimized release.

The complete playback run passed **54/54 scenarios**, matching **65,664 received channel messages** over approximately 25 minutes with no cleanup errors. All 35 static source-timing checks passed the 200 ms tolerance. Maximum observed relative note-on deviation between the Android schedule and host observation was 44.881 ms; this includes buffering and is not one-way latency. Coverage includes all 16 output channels, mute/solo and routing, pedals, tempo/transpose, overlapping notes, pause/Stop/seek, live controls, playlist modes, instrument locks, song-mix isolation/reset, expressive MIDI, sustained traffic, and the 128-voice Stop regression.

Generated evidence is under `build/hardware-test/2026-12-05-final-suite/`, with an independent capture recheck in `build/hardware-test/2026-12-05-verified.json`. The exact tested APK is archived beside the full-run report and identified in `device.json`. The subsequent test build adds only the recording-generation guard; recording, reconnect, and screen-off checks use that build and retain its fingerprint separately. Both builds contain the same production playback fix.

Final recording passed **4/4 fixtures** and **2,366 messages**, including all 16 input channels and the 1,152-note dense fixture. Raw capture and exported SMF checks passed; maximum relative event timing deviation was **21.376 ms**. No active/pending recording or cleanup error remained. Evidence: `build/hardware-test/2026-12-05-final-recording/`.

Manual disconnect/reconnect passed **3/3 cycles**, each reconnecting the exact adapter and passing independently captured baseline playback (**2,628 messages** total). Manual disconnect remained disconnected during a three-second observation before each explicit reconnect. Volume 88 and inactive playback/recording state were restored each time. Evidence: `build/hardware-test/2026-12-05-final-reconnect/`.

The first screen-off run delivered its complete dense fixture, but the next two starts were rejected while the lock screen prevented the app from reaching the foreground. The host now requests normal keyguard dismissal, checks whether authentication is still needed, and fails before starting playback or recording if the phone remains locked. A host regression covers that guard. Initial results remain in `build/hardware-test/2026-12-05-screen-off/` (one pass, two denied starts). After the keyguard guard was added, `build/hardware-test/2026-12-05-screen-off-final/` contains one pass and one explicit unlock-required failure; the third iteration was not run. In total, **two full screen-off stress runs passed**, each matching **3,248 messages**, with every musical note and cleanup message received. Unattended restarts on this authentication-locked phone remain unavailable; unlock between single runs.

The final device check confirmed WIDI connected, playback idle, volume restored to 88, no active session or recording, no pending take, no temporary fixture files, and no recording-recovery file. The consolidated result is `build/hardware-test/2026-12-05-summary.json`. Reports retain raw traces, received MIDI, and JSON/JUnit outcomes. This is transport evidence for the attached phone and adapter, not an observation of piano key, pedal, or acoustic response.

## Folder playlists, album artwork, and instrument lock

Device check (2026-09-20): Pixel 6 Pro, Android 17, separate `com.alexanderpeppe.notecast.hardware` build. Verified folder picker/import, distinct folder playlist names, full-screen covers in portrait and landscape, tap-to-hide controls, next-track cover changes across folders, pause/Stop, and instrument search with the keyboard open. Confirmed the mixer shows the chosen Violin lock on both melodic channels. These visual checks used MIDI fixtures with program events and no notes; they do not verify audible instrument output. Screenshots are generated under `build/visual-checks/`.

Automated unit tests cover folder grouping, artwork persistence and backup compatibility, bounded artwork decoding, and instrument-lock settings and MIDI output. Run `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug` before the device checks below.

1. Create a test folder with MIDI files, an empty subfolder, two album subfolders, and different `cover.jpg` / `folder.png` images. Include uppercase extensions, an invalid MIDI file, and a corrupt image. Use **Add MIDI → Import folder as playlists**. Check that each folder with valid MIDI gets one playlist in filename order and skipped files are reported. Cancel the picker and verify nothing changes.
2. Play an imported playlist and open artwork from the playback bar. Verify portrait/landscape display, hidden system bars, tap-to-toggle controls, pause/resume, previous/next, Stop, and Back/Close. Combine tracks from different folders into a playlist and confirm artwork follows the current track, including a track without artwork.
3. Restart the app, then back up and restore the test library. Verify playlists and images survive. Restore a backup created before artwork support and verify playback remains available. Delete one of several tracks sharing artwork and confirm the remaining tracks retain their cover.
4. Lock a melodic instrument in Settings or the mixer. Play files with different programs and bank changes, including one without any program events. Verify the selected sound survives seek, pause/resume, next/previous, and restart. Check channel 10 percussion with a MIDI monitor and a receiver. Unlock and verify original programs and per-song overrides return.
5. While notes are sounding, change the lock and verify releases remain clean. Enable **Merge all instruments** and verify it clears the lock and uses Acoustic Grand Piano; choosing a lock again disables merge mode.

## On-demand Disklavier suite

With the isolated NoteCast Hardware Test build on an ADB-connected Android device
and connected to the Disklavier's MIDI adapter, use
`python3 scripts/test-disklavier.py status`, `list`, and `run` to inspect the
connection, select cases, and run the playback checks.
See [the hardware MIDI testing guide](docs/hardware-midi-testing.md) for explicit
build/install commands, focused runs, reports, and receiver verification. The
suite sends real notes and pedals only when invoked. On Linux, add
`--capture-port CLIENT:PORT` to compare the app's channel-message output with MIDI
received at a computer input. Physical key, pedal, and acoustic behavior still
requires observation on the instrument.

## Library recovery and MIDI recording regressions

Run the automated regressions with `./gradlew :app:testDebugUnitTest`. `MidiRepositoryRecoveryTest` uses disposable temporary directories under Robolectric to check malformed JSON, invalid catalog structure, read failures, atomic backup recovery, blocked mutations, and retry after repair. `MidiStreamParserTest` checks every possible callback partition of representative streams, all channel message classes, interleaved real-time bytes, SysEx continuation, timestamps, separate inputs, and a MIDI file write/read round trip. Android's [MidiReceiver contract](https://developer.android.com/reference/android/media/midi/MidiReceiver) permits splitting data between callbacks and requires receivers to copy retained bytes.

For an app startup check, use only a disposable emulator or debug installation, never a real library:

1. Import a test song, give it a custom title, and add it to a playlist. Back up the installation's data and stop the app.
2. Save an additional copy of `library.json`, replace it with malformed JSON, and record the malformed file's checksum.
3. Restart. Confirm the library shows a recovery error and Retry loading library instead of a demo-only catalog. Retry and attempt an import; confirm the app stays responsive and reports the error.
4. Stop the app. Confirm the malformed metadata checksum and existing MIDI files are unchanged.
5. Restore the saved metadata and restart (or tap Retry loading library). Confirm the custom title and playlist membership survive.

The parser tests validate reconstruction and saved bytes. Validate actual recording timing, stop/cancel, and disconnect/reconnect behavior separately with a MIDI device; these tests do not establish how often a WIDI device splits callbacks.

## Seek state, End of Track, and title encoding regressions

The synthetic MIDI files in `app/src/test/resources/midi/` reproduce the reported examples. Import them into a test installation:

- `notecast_seek_program_state.mid`: channel 4 selects program byte 40 at the start and 73 at ten seconds. Play past twelve seconds, then seek to two seconds; the next note must use program 40. Repeat with an instrument override and a channel assignment, then seek to zero. The override and destination must remain effective.
- `notecast_end_of_track_silence.mid`: the note ends at one second and the track ends at four seconds. Confirm a four-second duration, progress through the silent interval, and no transition to the next playlist item before that interval ends. Pause at two seconds, wait, resume, and seek within the silence; the remaining silence must follow the playback clock.
- `notecast_utf8_title.mid`: the imported title must be `Café`.

`MidiFileParserTest` also covers a tempo change during trailing silence, longer conductor tracks, silent tracks, SMPTE timing, and legacy title encodings. `MidiSeekIndexTest` compares cached seeks with a complete replay of source state and checks bank/program ordering, override priority, controllers, parameter messages, pitch bend, reset controllers, note bookkeeping, and continuous/binary pedal restoration. `MidiPlaybackClockTest` checks pause and seek during the silent ending without depending on wall-clock sleeps.

For continuous pedals, use a file with an intermediate CC64 value, pause/resume within that interval, and seek backward into it. Confirm that the original value is sent again; repeat in binary mode and confirm the thresholded value. Test with the actual receiving instrument as well as the automated tests.

State reconstruction covers MIDI channel state and uses General MIDI defaults where defined. Device-specific SysEx settings and unspecified device-specific initial controller/NRPN values cannot be inferred from the file. Controller and parameter numbers follow the [MIDI Association reference](https://midi.org/midi-1-0-control-change-messages).

## Large-library performance regression

Run this matrix when changing library loading, search, sorting, paging, playlists, or repository persistence. Use the same physical device, Android version, build type, display mode, and page size for before/after comparisons. A release or profileable build gives meaningful timing data; a debug build is suitable only for correctness checks.

Use a disposable app installation. Create deterministic `library.json` fixtures containing 1,000, 10,000, and 50,000 files. Spread titles across A-Z and `#`, give 10 percent of the files a shared search term, give one file a unique term, and include both a large playlist and several small playlists. Set the fixture's name-normalization version to the current repository version so a migration does not distort normal startup measurements. Metadata-only entries are sufficient for list tests, but do not play or export them because their MIDI files do not exist.

For a debug build, a fixture can be installed without exercising the importer:

```bash
adb shell am force-stop com.alexanderpeppe.notecast
adb push /path/to/library.json /data/local/tmp/notecast-library.json
adb shell run-as com.alexanderpeppe.notecast cp /data/local/tmp/notecast-library.json files/library.json
```

For each fixture, run every scenario at least five times and report the median. Record `TotalTime` for a process-cold launch:

```bash
adb shell am force-stop com.alexanderpeppe.notecast
adb shell am start -W -n com.alexanderpeppe.notecast/com.alexanderpeppe.pianobeam.MainActivity
```

Reset frame statistics immediately before the scrolling and paging scenarios, then inspect them afterward. Capture an Android Studio or Perfetto system trace for any run with a long or frozen frame.

```bash
adb shell dumpsys gfxinfo com.alexanderpeppe.notecast reset
# Perform the scenario on the device.
adb shell dumpsys gfxinfo com.alexanderpeppe.notecast
adb shell dumpsys meminfo com.alexanderpeppe.notecast
```

Exercise the following scenarios at every fixture size:

1. Launch after a force-stop, then launch twice more with unchanged metadata to cover both first-read and cached-read behavior.
2. Scroll continuously from the first file through at least ten screens in list and alphabetical modes while playback progress is updating.
3. With page sizes 50 and 500, visit the first, middle, and final pages. Verify that boundaries contain no duplicates or omissions and that the final partial page is correct.
4. Search for the common term, the unique term, and a term with no matches, then clear the query quickly. Verify that older background results never replace the newest query.
5. Expand the large playlist, scroll through its tracks, collapse it, and expand it again. Also search playlists by playlist name and track title.
6. Open Add files to playlist, search, select and deselect files, and confirm the selection. Check that scrolling remains responsive as the selected set grows.
7. Rename and delete a file, add and remove playlist tracks, and batch-import several files. Relaunch after each operation and verify that the persisted catalog matches the UI.

A run passes when catalog order and page boundaries are correct, search never presents stale results, actions survive relaunch, and no operation produces an ANR or multi-second UI freeze. For performance comparisons, treat a greater than 10 percent regression in median launch time, peak memory, or reported janky-frame rate on the 1,000-file fixture as a failure. The 10,000- and 50,000-file fixtures should show bounded page-composition cost, no main-thread metadata reads or writes in the trace, and a clear improvement over the pre-change baseline. Record device and build details with the measurements rather than comparing numbers from different devices.

## Recommended first test file

Use a short, simple piano MIDI file before testing dense or expressive files. A C-major scale MIDI file is ideal because it makes stuck notes, missing note-off events, and timing problems obvious.

## MIDI connection integrity test

Use this sequence when validating a new build against one or more real WIDI, compatible BLE MIDI, or Android USB MIDI adapters. Normal users do not need to forget devices before every use; the forget/remove steps are only for clean-slate testing.

### Setup

1. Install the latest available APS NoteCast build on the Android device.
2. Put the phone near the adapters and the receiving instrument.
3. Close other MIDI or Bluetooth MIDI apps that might hold the adapter connection.
4. Turn Bluetooth on.
5. Open APS NoteCast and grant Bluetooth/Nearby Devices permissions.
6. Select a short, simple MIDI file and keep the receiving instrument at a safe volume.

### Clean-slate device state

1. Stop any active playback in APS NoteCast.
2. In Android Bluetooth settings, open each test adapter and choose Forget or Unpair.
3. In APS NoteCast, open the MIDI connection panel.
4. Remove each saved MIDI adapter from APS NoteCast.
5. Power-cycle each adapter.

### First adapter

1. Open the MIDI connection panel.
2. Tap Scan.
3. If the target adapter appears with Connect enabled, tap Connect.
4. If the target adapter does not appear, or appears but cannot connect, open Android Bluetooth settings.
5. **Pair the adapter there only if Android requires it, return to APS NoteCast, then tap Scan again.**
6. Tap Connect on the target adapter.
7. Confirm APS NoteCast shows the adapter as Connected.
8. Play the short test MIDI file.
9. Confirm music reaches the receiving instrument.
10. Tap Stop before the file ends.
11. Confirm all notes and pedals stop.
12. Tap Stop again if any note or pedal remains active.

### Second adapter and switching

1. Power on the second adapter and keep the first adapter powered on.
2. Open the MIDI connection panel.
3. Tap Scan.
4. Connect to the second adapter, using Android Bluetooth settings only if Scan cannot produce a connectable device.
5. Confirm APS NoteCast shows the second adapter as Connected.
6. Play the short test MIDI file.
7. Confirm only the intended receiving instrument responds.
8. Tap Stop and confirm all notes and pedals stop.
9. Reconnect to the first adapter from the MIDI connection panel.
10. Keep both adapters powered on and confirm the quick reconnect action connects to the adapter named in its panel, not the other saved adapter.
11. Play the short test MIDI file again.
12. Tap Stop and confirm all notes and pedals stop.

### Reconnect integrity

1. With one adapter connected, tap Disconnect.
2. Confirm playback controls no longer send music until a device is connected.
3. Tap Connect on the saved adapter, or tap Scan if APS NoteCast says the saved adapter is not currently available.
4. Confirm the adapter reconnects without opening Android Bluetooth settings.
5. Play the short test MIDI file.
6. Tap Stop and confirm all notes and pedals stop.
7. Force a lost connection by powering off the connected adapter.
8. Confirm APS NoteCast marks the device disconnected or reports connection loss.
9. Power the adapter back on.
10. Confirm APS NoteCast reconnects automatically if auto-reconnect is enabled, or reconnects after Scan/Connect if manual reconnect is required.
11. Play and stop the short test MIDI file one final time.

### Pass criteria

1. Scan finds powered, nearby adapters after permissions are granted.
2. **Android pairing is only required when Android will not expose or open the adapter without pairing.**
3. Connect, disconnect, reconnect, and device switching leave APS NoteCast showing the same device that actually receives MIDI.
4. Music never continues after Stop.
5. Tapping Stop again clears any stuck notes or pedals.
6. Switching adapters does not leave the previous adapter receiving new playback.
7. Unexpected adapter power loss is reflected in the app instead of leaving a stale Connected state.

## Pedal regression test

Use at least one expressive player-piano roll and one dense classical MIDI file with pedal data. Good regression candidates are the Piano Man track that previously showed inconsistent pedal engagement and a Rachmaninoff etude with pedal events before the first note.

1. In Settings, leave Stable pedal values enabled.
2. Leave Fold pedals into piano channel enabled.
3. Select the acoustic piano's actual MIDI input channel, then leave Fold channel 2 into the piano input enabled unless testing an unusual receiver.
4. Connect the WIDI, BLE MIDI adapter, or USB MIDI adapter that feeds the receiving instrument.
5. Play the first test file and watch the sustain pedal throughout the first minute.
6. Confirm pedal motion changes at musical points instead of rapidly fluttering or staying down through unrelated passages.
7. Pause during a sustained section and confirm sustain releases while paused.
8. Resume and confirm sustain returns if the playback position is still inside that sustained section.
9. Pause when sustain is not active and confirm it stays released.
10. Stop during a sustained section and confirm sustain releases and does not return.
11. Tap Stop again and confirm sustain, sostenuto, and soft pedal are released.
12. Repeat with the second test file.
13. Disable Fold pedals into piano channel and repeat if validating source-channel preservation.
14. Disable Stable pedal values only when testing a receiver known to handle continuous pedal curves correctly.

### Pedal pass criteria

1. Sustain output is binary 0/127 by default.
2. Pause temporarily releases sustain and resume restores it only when the current playback position calls for sustain.
3. Stop, second-tap Stop cleanup, seek, skip, and song completion send pedal-off cleanup.
4. Pedal-only channels can drive the selected acoustic piano input channel.
5. Channel 3 is treated as piano-only only when it carries pedal/controller data without instrument note events.

### Per-song channel mixes

Use two MIDI files with different instruments sharing a source channel, such as an oboe on channel 3 in song A and a saxophone on channel 3 in song B.

1. Play song A, lower channel 3 in the mixer, and mute another part. Close the mixer without any Save action. Play song B and verify it retains the default mix; give it a different channel 3 level and Solo selection in Advanced MIDI.
2. Switch A → B → A, including through a playlist, and verify each song restores its own volume, mute, and solo selections in both the controls and MIDI output. Repeat with Legacy volume scaling and Standard MIDI volume, using separate output channels for independent CC7 levels.
3. Close and reopen the app, replay both songs, and verify their mixes persist. Rename song A and add it to another playlist; its mix should follow it. Repeat with a linked playlist track.
4. Change a mix while paused, then seek and resume. Verify the saved mix applies and muted parts do not leave held notes or pedals active.
5. Choose **Reset song mix** in the mixer, then repeat through Advanced MIDI. Verify only the active song returns to the current default channel volumes, mutes, and solos, immediately and after restarting the app. Its instrument/output assignments and the other song's mix must remain intact.
6. With playback stopped, change default channel controls in Advanced MIDI. Verify an unedited or reset song uses the new defaults while saved mixes remain unchanged. Main Volume should still affect all songs.

### Pedal routing with Mute and Solo

Run `./gradlew :app:testDebugUnitTest --tests '*NoteCastPedalRoutingTest'` for the service regressions. Verify the following with a MIDI monitor and the receiving instrument before release:

1. Use a file with piano notes and CC64 on source channel 2. Route it to output channel 1 and solo only source channel 2. Both notes and sustain must reach output channel 1, even when source channel 1 is muted or not soloed.
2. Use a file with piano notes on channel 1 and CC64 on channel 3, with no notes anywhere on channel 3. Enable Fold pedals into piano channel and solo only channel 1. Both CC64 on (127 in binary mode) and off (0) must reach the piano output. Repeat with an explicit output assignment for the piano.
3. Pause/resume and seek inside the sustained passage. Sustain must release during pause and restore at the new position only when that position calls for it. Change Solo during a held pedal and confirm no pedal remains stranded on an old output.
4. Mute the pedal-only source and confirm its pedal contribution stops. Disable folding and confirm the pedal-only source follows its own Solo setting. Add notes to channel 3 and confirm its pedals no longer bypass Solo.
5. Solo only a non-piano part on a separate output, or mute the soloed piano. The excluded pedal-only source must not engage sustain on the piano output.

## MIDI channel routing regression test

Use a MIDI monitor or multitimbral receiver so source and output channels, program changes, CC7 volume, and pedal messages can be observed independently. Use one short file with notes on at least channels 1, 2, 3, and 10; include distinct programs, CC7 values, and sustain changes. Also keep a file with a sustained passage for the paused-routing checks.

1. Set Acoustic piano input channel to a value other than 1 and verify the setting commits once when an option is selected, not while browsing the list.
2. Start playback and open the mixer. Confirm every row shows `Source Ch X → Output Ch Y` and that Automatic reports the output it would use after clearing an override.
3. Assign source channel 1 to an unused output channel. Confirm subsequent notes, note-offs, program changes, CC7, and pedals use the selected output while mute, solo, and volume remain associated with source channel 1.
4. Open the output picker and choose an output marked as used by another source. Confirm the help and option label warn that both sources now share program, controller, pedal, pitch-bend, and Standard MIDI volume state; route back to an unused output before continuing independent-state checks.
5. Change that assignment to a second output during active notes. Confirm the old output receives cleanup, the new output receives setup, and neither output has a stuck note or pedal.
6. Select Automatic and confirm the source returns to the configured piano-routing behavior. Set an explicit identity assignment and confirm it can override automatic piano routing.
7. Assign another source to a different output, close and reopen the mixer, restart the song, and relaunch the app. Confirm both per-song assignments persist and do not affect a different song.
8. Use Clear song routing and confirm every row returns to Automatic without clearing instrument overrides. Separately clear song instruments and confirm channel assignments remain.
9. Change an instrument override on a reassigned source during playback. Confirm cleanup/setup occurs once and the selected program is sent on the effective output channel.
10. Select each acoustic piano input channel needed by the test receiver. Run the chromatic-scale and pedal diagnostics and confirm notes and pedal messages use that selected channel rather than channel 1.
11. Select Standard MIDI volume, then enable Merge all instruments to the piano input. Confirm all 16 possible source channels, including channel 10, route to the selected piano input and the receiver remains on Acoustic Grand Piano. Confirm instrument/output pickers and per-row volume sliders are disabled, per-source mute remains enabled, and Main Volume changes the shared level.
12. While merge-all playback is active, exercise source program changes, bank selects, CC7, sustain, pitch bend, and all-notes-off events. Confirm no source program replaces Acoustic Grand Piano, cleanup does not strand notes or sustain, and the UI accurately treats channel-wide controller state as shared rather than independently adjustable per source.
13. Disable merge-all during playback and confirm source routing/program behavior is restored without restarting the song and without stuck notes.
14. Pause inside a sustained passage, change the acoustic piano input channel or a source assignment, and wait briefly. Confirm sustain remains released while paused.
15. Resume and confirm sustain is restored only on the new effective output when the playhead is inside a sustained section. Repeat while not inside a sustained section and confirm no sustain-on is synthesized.
16. Seek backward and forward after a routing change, then skip to another song. Confirm program, CC7, and pedal state are correct at the destination and cleanup reaches both old and new outputs.

### Routing pass criteria

1. The canonical route shown in the mixer matches every emitted channel message class.
2. A live settings change produces one cleanup/setup transition, with note-off and pedal-off on the old destination before setup on the new destination.
3. Per-song assignments persist independently and Automatic/identity assignments have distinct behavior.
4. Merge-all keeps one Acoustic Grand Piano destination, clearly identifies channel-wide controller and Standard MIDI volume state as shared, and uses Main Volume for the shared level.
5. Pause, resume, seek, skip, stop, and second-tap Stop never leave notes or pedals active on an old or new destination.

## Test sequence

1. Confirm WIDI appears in scan results.
2. Connect to WIDI.
3. Play a simple file.
4. Stop mid-file and confirm all notes stop.
5. Tap Stop again and confirm no notes or pedals remain active.
6. Pause and resume mid-file, then confirm no notes hang.
7. Play the same file three times in a row.
8. Create a three-song playlist.
9. Drag a MIDI file onto the playlist folder and confirm it appears in the playlist.
10. Play the playlist sequentially, then with Shuffle.
11. Use Skip Next and Skip Previous during playlist playback.
12. Record a short phrase from BLE MIDI input and confirm the saved file appears in the library.
13. Let the playlist finish without touching the phone.
14. Turn the phone screen off during playback and confirm foreground playback continues.
15. Move the phone farther away and determine a practical distance limit.

## Phone volume control regression

1. Connect a MIDI receiver, start playback, and press the phone's volume-up and volume-down buttons. Confirm Main Volume moves in five-percent increments and the phone's local media volume does not change.
2. Hold each volume button and confirm Main Volume stops at 0 or 100 without wrapping or moving past the limit.
3. In Standard MIDI volume mode, confirm each change reaches the receiver as a CC7 level change. In Legacy volume scaling mode, confirm subsequent notes use the new velocity scaling.
4. Pause playback and repeat the button test, then turn the screen off during playback and repeat it once more. Confirm the app volume changes in both cases.
5. Change Main Volume with the on-screen slider, then press a phone volume button. Confirm the hardware adjustment continues from the slider's value.
6. Stop playback. While APS NoteCast remains in the foreground, confirm the buttons still control Main Volume. Leave the app and confirm the buttons return to controlling the phone's normal media volume.

## Signs of trouble

- Notes continue after Stop: inspect whether MIDI input is actually routed to the piano and whether second-tap Stop cleanup messages are being received.
- Device does not appear: power-cycle WIDI, verify the app has Nearby Devices permission, and make sure another app is not already holding the WIDI connection.
- Timing feels uneven: test with the phone near the adapter, disable battery restrictions, and try a less dense MIDI file.
- Playback stops when screen turns off: verify the foreground notification appears and Android battery optimization is disabled for the app.
