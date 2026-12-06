"""Computer -> MIDI cable -> BLE -> Android recording, with independent SMF validation."""
from __future__ import annotations

import base64
from datetime import datetime, timezone
import json
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import time

from .capture import compare_channel_messages
from .checks import require
from .fixtures import BASIC, EXPRESSIVE, STRESS, Fixture, Note
from .protocol import AdbBridge

CHANNELS = Fixture("sixteen-channel-input", 6000, tuple(
    Note(500 + index * 300, 700 + index * 300, index + 1, 48 + index, 32 + index)
    for index in range(16)))
RECORD_FIXTURES = {fixture.name: fixture for fixture in (BASIC, EXPRESSIVE, CHANNELS, STRESS)}
RECORD_EVIDENCE = "Computer-sent MIDI independently captured by Android over the connected MIDI input; raw events and exported SMF validated."


def fixture_events(fixture: Fixture) -> list[dict]:
    events = [(at, list(data)) for at, data in fixture.messages]
    for note in fixture.notes:
        events.extend(((note.at_ms, [0x90 | (note.channel - 1), note.pitch, note.velocity]),
                       (note.end_ms, [0x80 | (note.channel - 1), note.pitch, 0])))
    return [{"timeUs": at * 1000, "data": data} for at, data in sorted(events, key=lambda event: event[0])]


def read_smf(data: bytes) -> list[dict]:
    """Independent strict reader for the format-0, PPQ files produced by recording export."""
    require(len(data) >= 22 and data[:4] == b"MThd", "Invalid SMF header")
    length, format_, tracks, ppq = struct.unpack_from(">IHHH", data, 4)
    require(length == 6 and format_ == 0 and tracks == 1 and 0 < ppq < 0x8000,
            "Expected a format-0 PPQ recording")
    require(data[14:18] == b"MTrk" and struct.unpack_from(">I", data, 18)[0] == len(data) - 22,
            "Invalid or truncated SMF track")
    offset, tempo, elapsed, running = 22, 500000, 0.0, None
    events = []

    def take(count):
        nonlocal offset
        require(offset + count <= len(data), "Truncated SMF event")
        result = data[offset:offset + count]
        offset += count
        return result

    def vlq():
        value = 0
        for _ in range(4):
            byte = take(1)[0]
            value = (value << 7) | (byte & 127)
            if byte < 128:
                return value
        raise AssertionError("Invalid SMF variable length quantity")

    while offset < len(data):
        elapsed += vlq() * tempo / ppq
        first = take(1)[0]
        if first < 128:
            require(running is not None, "SMF running status without a channel status")
            offset -= 1
            status = running
        else:
            status = first
        if status == 0xFF:
            running = None
            kind = take(1)[0]
            payload = take(vlq())
            if kind == 0x51:
                require(len(payload) == 3 and int.from_bytes(payload, "big") > 0, "Invalid SMF tempo")
                tempo = int.from_bytes(payload, "big")
            if kind == 0x2F:
                require(not payload and offset == len(data), "Invalid SMF end of track")
                return events
        elif status in (0xF0, 0xF7):
            running = None
            events.append({"timeUs": elapsed, "data": [status, *take(vlq())]})
        else:
            require(0x80 <= status <= 0xEF, "Unsupported SMF status")
            running = status
            payload = take(1 if status & 0xF0 in (0xC0, 0xD0) else 2)
            require(all(byte < 128 for byte in payload), "Invalid SMF channel data")
            events.append({"timeUs": elapsed, "data": [status, *payload]})
    raise AssertionError("SMF is missing end of track")


def validate_recording(fixture: Fixture, snapshot: dict) -> dict:
    expected, actual = fixture_events(fixture), snapshot["events"]
    comparison = compare_channel_messages(expected, actual)
    require(len(actual) == len(expected), "Unexpected non-channel events in recording")
    require(actual[0]["timeUs"] == 0, "Auto-trim did not anchor the first input event at zero")
    require(all(b["timeUs"] >= a["timeUs"] for a, b in zip(actual, actual[1:])),
            "Recording timestamps moved backwards")
    errors = [abs(got["timeUs"] - want["timeUs"] + expected[0]["timeUs"]) / 1000
              for want, got in zip(expected, actual)]
    require(max(errors) <= 200, f"Recorded event timing differs by {max(errors):.1f} ms (limit 200 ms)")
    exported = read_smf(base64.b64decode(snapshot["midiBase64"], validate=True))
    compare_channel_messages(actual, exported)
    require(len(exported) == len(actual), "Export introduced unexpected non-channel events")
    require(all(-0.001 <= raw["timeUs"] - midi["timeUs"] < 1042 for raw, midi in zip(actual, exported)),
            "Exported SMF timing differs by more than one 480-PPQ tick")
    return {"matchedChannelMessages": comparison["matchedChannelMessages"],
            "maxRelativeEventDeviationMs": max(errors), "timingToleranceMs": 200,
            "exportedSmf": "passed", "evidence": RECORD_EVIDENCE}


def play_input(bridge, player: str, port: str, path: Path, duration: float, timeout: float) -> None:
    process = subprocess.Popen([player, "-p", port, str(path)], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
    deadline = time.monotonic() + duration + timeout
    try:
        while process.poll() is None:
            status = bridge.command("status")  # Renew the lease during long input fixtures.
            require(status.get("connected") and status.get("recording", {}).get("active"),
                    "MIDI disconnected or recording stopped during input")
            require(time.monotonic() < deadline, "MIDI sender timed out")
            time.sleep(0.15)
        _, error = process.communicate(timeout=2)
        require(process.returncode == 0, f"MIDI sender failed: {error.strip()}")
        time.sleep(0.5)  # Let the last BLE packet reach the recording callback.
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=2)
        if process.stderr:
            process.stderr.close()


def run_record(args) -> int:
    from .runner import git_identity, write_reports

    output = Path(args.output or f"build/hardware-test/record-{datetime.now(timezone.utc):%Y%m%d-%H%M%S}").resolve()
    output.mkdir(parents=True, exist_ok=True)
    report = {"startedUtc": datetime.now(timezone.utc).isoformat(), "source": git_identity(),
              "evidence": RECORD_EVIDENCE, "sendPort": args.send_port, "cases": [], "cleanupErrors": []}
    begun, active, failed = False, False, False
    try:
        require(re.fullmatch(r"\d+:\d+", args.send_port), "--send-port must be an ALSA client:port pair")
        player = shutil.which("aplaymidi")
        require(player, "Recording tests require aplaymidi (alsa-utils)")
        bridge = AdbBridge(args.adb, args.serial, args.timeout, package=args.package)
        report.update(serial=bridge.serial, package=args.package, device=bridge.command("status"))
        bridge.begin()
        begun = True
        for iteration in range(1, args.repeat + 1):
            for name in args.case or RECORD_FIXTURES:
                fixture = RECORD_FIXTURES[name]
                label = f"record-{name}" + (f"-{iteration}" if args.repeat > 1 else "")
                result = {"name": label, "outcome": "passed", "error": None}
                started = time.monotonic()
                print(f"  {label} ...", end="", flush=True)
                try:
                    source = output / (label + ".source.mid")
                    source.write_bytes(fixture.smf())
                    active = True  # A partial start must still be cancelled by end/cleanup.
                    bridge.command("record-start")
                    play_input(bridge, player, args.send_port, source, fixture.duration_ms / 1000, args.timeout)
                    snapshot = bridge.command("record-snapshot")
                    (output / (label + ".json")).write_text(json.dumps(snapshot, indent=2) + "\n")
                    (output / (label + ".recorded.mid")).write_bytes(base64.b64decode(snapshot["midiBase64"]))
                    result["recording"] = validate_recording(fixture, snapshot)
                except (Exception, KeyboardInterrupt) as error:
                    result.update(outcome="failed", error=str(error) or type(error).__name__)
                    failed = True
                    raise
                finally:
                    result["durationSeconds"] = time.monotonic() - started
                    report["cases"].append(result)
                    write_reports(output, report)
                    print(f" {result['outcome'].upper()}" + (f": {result['error']}" if result["error"] else ""), flush=True)
                    if active:
                        bridge.command("record-cancel")
                        active = False
    except (Exception, KeyboardInterrupt) as error:
        report["sessionError"] = str(error) or type(error).__name__
        failed = True
        print(f"Recording suite stopped: {report['sessionError']}", file=sys.stderr)
    finally:
        if begun:
            try:
                report["finalDevice"] = bridge.end()  # Also cancels any session-owned partial take.
            except Exception as error:
                report["cleanupErrors"].append(str(error))
                failed = True
        report["finishedUtc"] = datetime.now(timezone.utc).isoformat()
        write_reports(output, report)
        print(f"Reports: {output}", flush=True)
    return int(failed)
