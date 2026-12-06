# Changelog

All notable changes to APS NoteCast are documented here.

## 0.1.16 - Unreleased

### Added

- Channel volume, mute, and solo changes now save automatically per library song or linked playlist track and return on future playback and app restarts, without modifying MIDI files. The mixer and Advanced MIDI settings show which song is being adjusted and offer Reset song mix to restore its defaults; idle Advanced MIDI controls retain the default mix for songs without saved settings.
- Playlists can add MIDI files directly from the device picker as saved links, without copying them into the general library. Linked tracks keep their playlist positions when unavailable and can be repaired with Locate file; backups retain link metadata.
- Song titles in Settings → Library can use saved MIDI titles or import filenames, applying to existing imports, playlist rows, alphabetical sorting, and playback controls without changing files or saved titles.

### Changed

- Release builds now shrink unused resources alongside R8 code optimization, using Android Gradle Plugin 9.0.1 and Gradle 9.1.0.
- Migrated to AGP's built-in Kotlin support while retaining Kotlin and Compose compiler 2.3.21; release scripts now always use the repository's Gradle wrapper.
- Localized the About screen's public-service description and removal-policy label in all 12 translations, with a repeatable locale coverage and format-argument check.

### Fixed

- Playback cleanup now releases the peak overlapping voices for each pitch instead of accumulating every repeated note in the song, preventing large redundant MIDI bursts after long passages.
- Invalid or incomplete library backups now fail without replacing the catalog or deleting existing MIDI files. Restore validates file content and playlist structure while retaining support for older backups and intentionally empty libraries.
- Backup export now reports a failure when a library MIDI file is missing instead of producing an incomplete backup.
- Corrected translations for selecting and deselecting visible files, switching adapters, seeking, piano test scales, and MIDI channel labels.
- APK signing now accepts signing files without exported variables and separate key passwords. Both release signers pass passwords through the environment instead of command-line values.

## 0.1.15 - 2026-09-20

### Added

- Folder import creates a playlist for each folder containing MIDI files, including subfolders, with filename ordering and progress reporting.
- Folder cover images follow tracks into playlists and library backups, with a full-screen artwork viewer and playback controls.
- A persistent instrument lock in Settings and the mixer keeps the same melodic instrument across songs, seeking, and embedded program changes while preserving channel 10 percussion.

## 0.1.14 - 2026-09-20

### Fixed

- Soloing a piano part now retains folded pedal data from separate pedal-only channels. Explicitly muted channels remain excluded, and pedal sources with notes still follow their own Solo setting.
- Seeking now restores source bank/program, controllers, parameter values, pitch bend, and pedal state from cached checkpoints before playback continues with the current routing and overrides.
- MIDI duration includes End-of-Track silence and tempo changes during that silence; pause and seek remain active while waiting for the song to end.
- UTF-8 MIDI titles now decode before legacy encoding fallbacks, with regression coverage for Latin-1, Windows-1252, and Shift-JIS text.
- Unreadable library metadata now reports a recovery error and blocks catalog changes, preserving existing data instead of replacing it with bundled demos.
- MIDI recording now preserves running status, partial messages, and SysEx across input callbacks, including interleaved real-time bytes.
- The header logo now remains clearly visible in dark mode.

### Added

- An on-demand Disklavier playback test suite with an isolated Android test app, focused cases, MIDI send traces, and JSON/JUnit reports.
- Per-song MIDI output-channel assignments in the mixer, including automatic-route reset controls.
- A selectable acoustic-piano input channel and an optional mode that merges every source channel into one Acoustic Grand Piano part.
- USB MIDI adapters exposed by Android now appear in the adapter list and can be connected like Bluetooth MIDI devices.
- Mutopia Project is now available as a selectable External MIDI source alongside Kuhmann.
- External MIDI source definitions can now be extended from bundled per-source JSON files or app-local JSON files.
- Standalone external MIDI directory JSON generator for source/database maintainers.

### Changed

- The quick reconnect action now connects only to the adapter named in the connection dialog.
- Pedal controllers now fold into the detected piano output channel by default, with a Pedal Options switch to preserve source channels.
- Pedal curves now default to stable 0/127 output using the standard MIDI pedal threshold, with continuous pedal output still available in settings.
- Sustain pedal state now restores on resume when pausing in the middle of a sustained passage.
- Kuhmann is now presented as an external noncommercial MIDI source with copyright and DMCA/removal guidance.
- Bundled demo MIDI files now come from Mutopia Project public-domain sources.
- Recommended battery settings now appear as a one-time startup dialog instead of inside the connection wizard.
- Channel 2 routing now follows the selected acoustic-piano input channel and remains a default-on playback setting.
- General MIDI files can now switch between Alphabetical sections and the All Songs list.
- Alphabetical MIDI sections now include an independent expand/collapse-all button beside the Alphabetical view selector.
- External MIDI Piano/Ensemble filtering now treats channel 3 as piano-only only when it is pedal/controller-only, not when it carries instrument notes.
- External MIDI source documentation now describes the modular source schema, search endpoint contract, and custom hosted-directory setup.
- External MIDI search now keeps rights details in the source subtitle and About/policy links instead of extra controls in the search dialog.
- Selecting another song or playlist during playback now switches cleanly, playlist track selection can start from that track, and volume changes avoid note-off cleanup on each slider movement.
- The loading, splash, and header logos now use crisp transparent variations of the radiation mark instead of the regular APS logo.
- Attached USB MIDI adapters now appear before Bluetooth and saved adapters in the MIDI adapter picker.
- Settings now includes a confirmed purge action for deleting the entire local MIDI library and playlists.

## 0.1.7

### Added

- Pedal output mode for systems that also expect sustain as piano roll note 18.
- Sustain pedal test chord to verify that Pedal Test On holds notes until Pedal Test Off.
- Localized battery/background playback guidance, including Xiaomi/POCO/HyperOS wording.

### Changed

- Pedal-only MIDI channels now route pedal controllers to likely piano output channels.
- Imported MIDI and ZIP names are cleaned up more consistently, including smart quotes and separator text.

### Fixed

- Song completion sends full note, pedal, all-sound-off, reset-controller, and all-notes-off cleanup.

## 0.1.6

### Changed

- Improved playback scheduling to reduce UI-triggered MIDI jitter.
- Mixer instrument changes now apply immediately during playback.

### Fixed

- Pause, stop, and panic stop now send note-off cleanup for active notes.

## 0.1.5

### Added

- ZIP imports that create playlists from bundled MIDI files.
- Cached Kuhmann searches with automatic Piano Only/Ensemble re-filtering.

### Changed

- Ensemble Kuhmann search results now only show multi-channel ensemble candidates.
- Disklavier playback now routes MIDI channels 1/2 and Acoustic Grand Piano parts to MIDI channel 1.

## 0.1.4

### Added

- BLE MIDI connection monitoring that updates the UI when a device is lost.
- Timed reconnect attempts after unexpected disconnects.
- Reconnect timeout setting.
- Library playlist add-file sheet with multi-select.
- File and playlist rename actions.
- Playlist clone action.
- MIDI file export/share.
- Library backup/restore.
- Playback behavior settings for repeat, stop-after-current, stop-after-playlist, auto-play next, and shuffle default.
- Tempo and transpose controls.
- Optional channel 10 transpose exclusion.
- Advanced per-channel mute, solo, and volume controls.
- Recording settings for silence trim, count-in, metronome count-in, target playlist, and discard confirmation.
- App info branding for Alex's Piano Service LLC, address, and website.
- Apache 2.0 license, notice, contributing guide, security policy, and expanded README.
- Android locale declarations for the requested app languages plus Bulgarian.
- App-wide font size setting.

### Changed

- Buttons now use rectangular Material shapes.
- The record action uses a redder visual treatment.
- The connection pill has more balanced visual padding.
- The main screen keeps advanced MIDI controls in settings to stay compact.
- Startup splash styling now uses the NoteCast loading mark instead of the launcher preview.

### Fixed

- Manual disconnect suppresses auto-reconnect, while unexpected disconnects can reconnect.
- Recording count-in cancellation is handled safely.
