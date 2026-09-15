# Recording recovery and MIDI parser regression checks

Run `./gradlew testDebugUnitTest assembleDebug lintDebug` for the automated checks.
`NoteCastRecordingTest` injects an `IOException` at the repository write boundary by
replacing its isolated test MIDI directory with a file. Repairing that directory and
retrying must save the original MIDI bytes without recapturing any notes.

Recordings now have active, saving, and pending states. A pending recording blocks a
new take until it is saved or explicitly discarded. Export Copy writes an independent
MIDI file and keeps the original pending. Recovery runs independently of the library,
so unavailable library metadata does not prevent recovering or exporting a take.

The service writes an atomic checkpoint to its private, non-backed-up storage once
per second while capturing, and checkpoints again on finish or disconnect/destruction.
An abrupt process kill can lose events since the last completed checkpoint. A failed
checkpoint preserves the previous one and reports the failure while capture continues
in memory. A persistent recording ID prevents a retry from duplicating a song if the
library commit completed before recovery cleanup was interrupted.

Each checkpoint stores the elapsed capture time, including time since the last MIDI
event. Finish and disconnect freeze that endpoint before saving. Recovery journals
retain the original events; playable MIDI exports add outstanding note-offs and
release sustain, sostenuto, soft, and hold-2 pedals at the endpoint. End of Track
preserves trailing silence at the file's tick resolution. Older recovery journals
remain readable, using their last event time when no endpoint was stored.

Recorded track titles use UTF-8. The library retains the supplied Unicode title
independently of the MIDI track metadata.

## On-device checks

1. Connect a MIDI device, start recording with playback stopped, and play a few notes.
   Swipe NoteCast from Recents, continue playing, then reopen it. Recording should
   remain active with a foreground notification; save and verify both sets of notes.
2. Repeat during count-in and with playback running alongside recording. Stopping
   playback must not remove the recording notification or stop capture.
3. Disconnect the MIDI device during recording. Reconnect or stay disconnected:
   the captured take must offer Retry Save, Export Copy, and Discard. Export must
   work without reconnecting the device. Canceling the destination picker must leave
   the take intact.
4. Record for several seconds, then terminate the process in a debug environment
   without relying on `onDestroy`. Reopen the app. The latest checkpoint must appear
   as a pending take with its title and event count. Save it, reopen again, and verify
   that it does not appear a second time.
5. Discard a pending take, reopen the app, and confirm that it is gone and a new
   recording can start. Do not fill device storage to simulate a save failure; use
   the injected unit-test failure above.
6. Hold a key for two seconds and finish before releasing it. The export should have
   a matching note-off at the stop time and preserve the held duration. Repeat with
   sustain down, releasing the key before finishing: CC64 must reach zero at the end.
   Repeat both cases by disconnecting, and verify Retry Save and Export Copy agree.
7. Hold a key or pedal without sending new events for several checkpoint intervals,
   then terminate the process. The recovered export should end at the latest saved
   checkpoint, with the required note-offs and pedal releases. The raw recovered
   event count should still match the captured input.
8. Save recordings named `Café`, `Журавли`, `春の歌`, and `🎹 Étude`. Verify the titles
   in the library after restarting and when reimporting their exported MIDI files.

## Seeking across system resets

The seek state recognizes complete GM1/GM2 mode-on, GS reset (with a valid checksum),
and XG system-on messages. These replace modeled channel state, including notes,
pedals, banks, programs, controllers, and pitch bend. Seek does not replay earlier
SysEx. Unrecognized commands and GM mode-off do not clear cached state. Receiving
devices determine whether a reset applies; device-specific effects and changes
between synthesis modes are outside this channel-state restoration.

Use a MIDI monitor or a compatible software synth with forced instrument merging
and instrument overrides disabled. Set channel 4 sustain to 127, pitch bend to
12288, and program to 40; insert a supported reset, then seek beyond it. Sustain
should restore to 0, bend to 8192, and program to 0. Repeat for all four reset
families, and seek backward before the reset to verify the earlier values return.
Also play through the reset with merged pedal channels, release/repress the pedal,
and change routing or pause/resume: pre-reset pedal values must not return. Verify
the app's selected volume still applies after the live reset.

`MidiFileParserTest` builds equivalent MIDI fixtures in memory. Extension chunks
before and between music tracks must preserve event bytes, timestamps, and duration.
Missing declared tracks, truncated chunks, overflowing lengths, and track events
that cross chunk boundaries must fail. Type 2 files must explain that independent
patterns are unsupported and suggest exporting Type 0 or Type 1.
