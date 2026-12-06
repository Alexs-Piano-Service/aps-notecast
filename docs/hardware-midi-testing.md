# On-demand Disklavier MIDI tests

The hardware suite runs short, generated MIDI passages through NoteCast's playback
service on an Android device connected to a Yamaha Disklavier or a MIDI test route.
It checks routing, pedals, playback controls, and MIDI cleanup using messages submitted
successfully to Android's connected MIDI port. Run it when the instrument and
Android device are available; ordinary builds and unit tests do not start it.

A passing trace establishes the app's output at the Android MIDI API boundary.
Confirm key motion, sound, and pedal motion on the Disklavier separately. A BLE or
USB send can succeed before the receiving instrument has processed the message.

## Prepare the device

Use Python 3.10 or newer and Android SDK platform-tools (`adb`) on the host.
Python uses only its standard library. Building the app requires the SDK and JDK
described in [Building APS NoteCast](building.md).

1. Connect the Android device to the host, enable USB debugging, and authorize the
   host. Confirm the selected device appears as `device` in `adb devices -l`.
2. Build and install the isolated hardware-test APK from the repository root:

   ```bash
   ./gradlew :app:assembleHardwareTest
   adb -s SERIAL install -r app/build/outputs/apk/hardwareTest/app-hardwareTest.apk
   adb -s SERIAL shell am start -n com.alexanderpeppe.notecast.hardware/com.alexanderpeppe.pianobeam.MainActivity
   ```

   Replace `SERIAL` with the device serial. The **NoteCast Hardware Test** app has
   its own package and app data, so it can coexist with the normal NoteCast
   installation and library. Close the normal app's MIDI connection before using
   the test app with the same adapter.
3. Open **NoteCast Hardware Test**, grant its connection permissions, and connect
   the BLE or USB MIDI adapter feeding the Disklavier. Confirm the app shows that
   adapter as connected. Once permissions are granted and the device appears in
   the app's adapter list, the runner can inspect and connect it without UI taps:

   ```bash
   python3 scripts/test-disklavier.py devices --serial SERIAL
   python3 scripts/test-disklavier.py connect ADAPTER_ADDRESS --serial SERIAL
   ```

   Copy `ADAPTER_ADDRESS` from the device's `address` field in `devices` output;
   it identifies the app's BLE or USB MIDI device. `connect` waits for that exact
   device to report connected. It does not grant Android permissions or run MIDI
   playback.
   ADB is the test-control connection; the app's selected MIDI adapter is the
   instrument connection.
4. Stop playback and recording. Place the instrument at a suitable test volume and
   keep the keyboard and pedals clear. Running the suite sends notes and pedal
   commands to the connected instrument.
5. Check the bridge before starting a run:

   ```bash
   python3 scripts/test-disklavier.py status --serial SERIAL
   python3 scripts/test-disklavier.py list
   ```

The control bridge exists in the isolated `hardwareTest` and ordinary `debug`
builds. A release APK cannot run this suite. The runner defaults to the isolated
package. To use an existing ordinary debug installation, pass
`--package com.alexanderpeppe.notecast` to commands accessing the app. The host
script does not install an APK unless `--install-apk` is supplied explicitly.

## Run the suite

Run every available case:

```bash
python3 scripts/test-disklavier.py run --serial SERIAL
```

To reconnect a known adapter as part of a run, pass
`--connect-address ADAPTER_ADDRESS`.

Use `list` to find case names, then select one or more with repeatable `--case`
arguments. Save reports in a named directory when comparing builds:

```bash
python3 scripts/test-disklavier.py run --serial SERIAL --case solo-rerouted-piano --case solo-pedal-only-companion --output build/hardware-test/solo-pedals
```

Other useful focused cases include `baseline`, `pedal-binary-threshold`,
`pedal-continuous`, `pedal-fan-in`, `pause-resume-repeated`,
`live-channel-assignment`, and `stop-repeated`. Instrument-lock cases exercise
program 0, program 127, precedence over song overrides, and clearing a lock.
Song-mix cases check volume, mute, solo, A/B/A isolation, and falling back to the
global mix after clearing saved song mixes. `expressive-messages` checks pitch
bend, channel/polyphonic pressure, expression, and modulation. `sustained-dense`
sends 1,152 notes (2,304 note-on/off messages) over a 31-second fixture.
`polyphonic-stop-cleanup` holds 128 voices across all 16 source channels, then
checks that Stop releases them and every cleanup message reaches the receiver.

For foreground-service coverage, use `--screen-off`; the runner confirms the
display is asleep after playback starts and restores its initial wake state
afterward. Each new playback/recording start wakes the display and brings the
test app forward, because an ADB content-provider call alone does not grant
Android permission to start a foreground service from the background. The
runner dismisses an ordinary screen lock using Android's normal keyguard command;
if authentication is required, unlock the phone before continuing. It does not
enter credentials or disable the device lock. The activity is reused so session
settings remain intact. For example:

```bash
python3 scripts/test-disklavier.py run --serial SERIAL --case sustained-dense --capture-port 28:2 --screen-off
```

On phones that require authentication after sleeping, run this once per manual
unlock. Unattended `--repeat` cannot unlock such a phone for the next playback
start; the runner reports that condition and cleans up the session.

The idle test app can also be disconnected explicitly with
`python3 scripts/test-disklavier.py disconnect --serial SERIAL`, then reconnected
with `connect`. Disconnect is rejected during a test session or an active/pending
recording. This exercises an app-requested disconnect; it does not simulate radio
loss or removing an adapter's power.

Use `--repeat` to rerun selected cases and `--cycles` (1–3) to control the
pause/resume and repeated-stop loops within each short fixture. For longer
reliability runs, increase `--repeat`:

```bash
python3 scripts/test-disklavier.py run --serial SERIAL --case pause-resume-repeated --case stop-repeated --repeat 3 --cycles 3
```

`--adb` selects a particular ADB executable, `--package` selects the test app, and
`--timeout` bounds host waits. Consult
`python3 scripts/test-disklavier.py run --help` for the defaults and complete option
list. Select a serial explicitly when more than one Android device is attached.

## Sessions and interruption

A session starts only when MIDI is connected and playback and recording are idle.
The bridge snapshots the service's settings, volume, and last-playback display,
uses temporary MIDI files for the cases, and restores those values and removes
the files at session end. These test settings are temporary service state. Keep
the session in control of playback and settings until it ends.

If the host stops responding, a watchdog ends the session after 30 seconds
without a token-authorized command and attempts MIDI cleanup and restoration.
This requires the Android process to remain alive and the MIDI connection to be
usable. If a run is interrupted, check that playback has stopped and the keys and
pedals have released; use the app's Stop control when needed. Check `status`
before starting another run.

The debug bridge is a permission-protected ContentProvider at
`content://com.alexanderpeppe.notecast.hardware.hardwaretest`. The host sends
base64-encoded JSON through `adb shell content call`; Android's `DUMP` permission restricts
access, and commands controlling an active session require its returned token.
Tokenless `status` remains available and does not renew the watchdog lease. The
script handles this protocol. For a read-only bridge check without the script:

```bash
adb -s SERIAL shell content call --uri content://com.alexanderpeppe.notecast.hardware.hardwaretest --method command --arg eyJjb21tYW5kIjoic3RhdHVzIn0=
```

The `result` value is base64-encoded JSON. A missing provider usually indicates a
release or older APK, or the wrong `--package`. A disconnected status means the
MIDI adapter still needs to be connected inside NoteCast; an authorized ADB
connection alone is insufficient.

## Read the results

By default, each run writes beneath `build/hardware-test/` in a directory named
for the run time. Keep the directory with the device, adapter, Disklavier model,
receiver channel configuration, app revision, and physical observations.

- `report.json` contains the case results and failure details.
- `report.xml` contains JUnit results for test-report viewers.
- Per-case JSON traces retain the MIDI output used by the assertions.

Review a failed case's trace before repeating it. Note-on/note-off messages,
destination channels, CC64 values, setup messages, and cleanup ordering help
distinguish a routing error from a receiver or transport problem. Host and Android
timestamps describe software scheduling and send timing; they do not measure
Disklavier key or pedal response latency.

The Android trace buffer holds up to 50,000 entries and 4 MB of MIDI payload.
The runner drains it into host reports during playback. Evicting entries already
collected by the host is harmless; losing unread entries fails the run as
incomplete evidence. Resolve the capture delay and repeat a focused case if that
happens.

## Capture received MIDI on a Linux computer

For independent delivery checks, route the Android-connected adapter's MIDI output
to a MIDI input on the computer. A USB MIDI interface or a loopback configuration
on a multi-port adapter can provide this path. The route can terminate at the
computer for transport testing, or include a MIDI Thru/splitter feeding the piano.
Avoid feeding the computer's captured input back to the same output.

This optional mode needs Linux ALSA, `aseqdump` from `alsa-utils`, and `stdbuf`
from `coreutils`. List the receiving ports, then choose the port carrying the
Android output:

```bash
aseqdump -l
python3 scripts/test-disklavier.py run --serial SERIAL --case baseline --capture-port 28:2
```

`28:2` is an example ALSA client/port pair; port numbers can change after devices
are reconnected. To capture every case, omit `--case`. The runner starts a
receive-only monitor using legacy MIDI mode and zero-based channel display,
then compares received channel messages with NoteCast's send trace. It checks
message count, order, and bytes; note-on with velocity zero is treated as
note-off with velocity zero. Missing messages, extra traffic, unsupported events,
or changed values fail the case.

The default `--capture-drain 1.0` waits for one second without channel traffic at
case boundaries so transport backlog can arrive. The accepted range is 0.1–5
seconds. MIDI clock and other system/realtime traffic do not extend that wait.

Capture adds these artifacts to the report directory:

- `CASE.received.json` contains decoded input messages, raw lines, exclusions,
  errors, and host read timestamps.
- `CASE.alsa.log` contains that case's raw monitor output.
- `capture-session.alsa.log` contains the full session's monitor output.
- Each case's `receipt` result records the number of matching channel messages.

Static cases also check received note-on/off timing against the source fixture,
with a 200 ms tolerance relative to the first note. `receipt.noteTiming` reports
relative note-on deviation between Android scheduling and host observation;
cleanup bursts are excluded from this diagnostic. Fewer than two notes are
reported as insufficient for that measurement. These checks detect large timing
errors; they are not a measurement of one-way Bluetooth latency.

The comparison covers MIDI channel messages. It excludes SysEx, system/realtime
events, and ALSA subscription metadata, so it does not establish that those
messages were forwarded. Host read timestamps include process and buffering
delays and cannot measure wire latency or the piano's response. A passing capture
establishes delivery to the selected computer input; physical key and pedal
behavior still needs observation on the instrument.

## Test computer-to-Android recording

Connect the computer's MIDI output to the Bluetooth adapter's MIDI input. This
is a separate direction from the playback capture route: a MIDI Thru output alone
does not establish an input path. Use `aplaymidi -l` to identify the sending ALSA
port; it may differ from the capture port.

```bash
python3 scripts/test-disklavier.py record --serial SERIAL --send-port 28:2
```

This explicit command starts a temporary recording in the isolated test app,
sends source files through `aplaymidi`, reads the captured events and exported SMF,
and cancels the take. It restores session settings without adding songs to the
library. Existing active or pending recordings prevent a session from starting;
the bridge can cancel only the recording generation started by its session. A
replacement take started through the UI is preserved and causes stale test
commands to fail.

The default four fixtures cover notes/programs and four pedal controllers,
expressive MIDI messages, all 16 input channels, and sustained dense input.
Select a fixture with repeatable `--case` (see `record --help`) or use `--repeat`.
Assertions check exact channel-message order and bytes, the first event's trimmed
timestamp, monotonic timestamps, relative event timing within 200 ms, and the
exported MIDI file's bytes and timing within one 480-PPQ tick. The independent SMF
reader checks file framing, tempo, running status, and end-of-track. SysEx and
system/realtime input are outside these fixtures' coverage.

The report directory includes source `.source.mid` files, captured event `.json`
files, exported `.recorded.mid` files, and JSON/JUnit summaries. Missing input,
sender errors, malformed exports, timing failures, and cleanup failures return a
nonzero exit status. The session watchdog also cancels a session-owned recording
if host control is lost while the Android process remains alive.

## Verify the receiving instrument

For a physical sustain check, use a piano-channel case and observe that a brief
note continues sounding after its key releases while sustain remains engaged,
then stops after pedal-off. Check that pause releases the pedal, resume restores
it only inside a sustained passage, and Stop leaves every key and pedal released.
Repeat the two solo-routing regressions: a soloed piano source routed to another
channel, and a soloed piano accompanied by pedal data on a separate channel.

Also use NoteCast's **Pedal Test On** with its test chord enabled, followed by
**Pedal Test Off**, to compare the suite against the app's diagnostic behavior.
Record what the piano actually did alongside the automated report.

Some routing cases deliberately use outputs other than the configured acoustic
piano channel. In particular, `output-channel-sweep` sends the same short phrase
on each of the 16 outputs. A channel that the Disklavier ignores may produce no
sound while the app-send assertion passes; verify that route with a MIDI monitor.

For independent wire evidence, place a MIDI monitor or capture interface on the
route to the Disklavier and compare its capture with the app trace. A MIDI Thru or
splitter can preserve the instrument connection while exposing the transmitted
stream. A loopback to another MIDI input can check the transport path, but an
instrument's MIDI Out is not necessarily an echo of its MIDI In. Disable MIDI Thru
on the capture route if it would feed messages back into the same output. Use
`--capture-port` for the automated ALSA comparison described above; captures from
other tools need manual comparison.

## Scope

The suite exercises playback options through the running service and its real MIDI
output port. The relevant coverage includes source mute/solo, output assignments,
folding and merging, instrument setup, volume, tempo/transpose, pedal value/output
modes, pause/resume, seek, cleanup, and playlist advance, repeat, and shuffle.
`list` is the current case inventory; running selected cases establishes only
their listed coverage.

Playback `run` does not test recording; `record` covers input capture and SMF
export, but not the recording save UI or library persistence. Neither command
establishes UI behavior, catalog import or persistence, library search performance,
pairing and adapter discovery, extended battery/Doze behavior, or physical
disconnect/reconnect behavior. `--screen-off` checks ongoing playback with the
display asleep, and `disconnect` exercises an app-requested disconnect. Continue
the corresponding procedures in [TESTING.md](../TESTING.md) and
[recording recovery checks](recording-recovery-testing.md). Receiver-specific
program support, non-piano channels, half-pedal interpretation, and roll-note pedal
behavior also need observation on the configured instrument.

## Check the runner without hardware

Run the host-side regression tests from the repository root:

```bash
python3 -m unittest discover -s scripts/hardware_test/tests -v
```

These tests use synthetic traces and mocked ADB responses. `list`, `--help`, and
the host tests can run without an Android device or an instrument and do not send
MIDI. They validate the runner itself; a real `run` is still needed to test the
Android playback path and its connected output.
