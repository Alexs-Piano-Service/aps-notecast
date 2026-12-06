"""On-demand hardware MIDI playback and recording runner."""
from __future__ import annotations

import argparse
import base64
import json
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from datetime import datetime, timezone

from .cases import BASE_SETTINGS, CASES, CASE_BY_NAME, Case
from .capture import AlsaCapture, CAPTURE_EVIDENCE, CaptureError, compare_channel_messages, received_note_timing
from .checks import (assert_contains, assert_effective_controller, assert_held_note_preserved,
                     assert_note_timing, assert_notes, assert_panic, assert_program_override_stable,
                     assert_pedal_hold, assert_pedal_release_timing, assert_pedals, assert_quiet, assert_trace,
                     assert_positive_pedal_timing, note_ons, positive_pedals, require)
from .fixtures import INSTRUMENT, PAUSE, PLAYLIST_A, PLAYLIST_B, Fixture
from .protocol import AdbBridge, BridgeError

EVIDENCE = "Android MIDI send completion and bytes only; physical Disklavier receipt and acoustic response are unverified."


class Session:
    def __init__(self, bridge: AdbBridge, timeout: float, cycles: int = 3,
                 capture: AlsaCapture | None = None, capture_drain: float = 1.0):
        self.bridge, self.timeout, self.cycles = bridge, timeout, cycles
        self.fixture_ids = {}
        self.records = []
        self.commands = []
        self.statuses = []
        self.cursor = 0
        self.last_dropped = 0
        self.capture, self.capture_drain = capture, capture_drain
        self.capture_mark = None
        self.screen_off = False

    def command(self, command_name: str, **fields) -> dict:
        self.commands.append({"hostMonotonic": time.monotonic(), "command": command_name,
                              **{key: value for key, value in fields.items() if key != "midiBase64"}})
        return self.bridge.command(command_name, **fields)

    def status(self) -> dict:
        status = self.command("status")
        self.statuses.append({"hostMonotonic": time.monotonic(), **status})
        require(status.get("connected"), "MIDI device disconnected during test")
        require(status.get("mode") != "Error", f"Playback error: {status.get('error')}")
        return status

    def drain(self) -> None:
        while True:
            page = self.command("trace", since=self.cursor, limit=500)
            self.records.extend(page["records"])
            require(page.get("oldestSequence", 1) <= max(1, self.cursor),
                    "Unread MIDI trace was evicted; evidence is incomplete. Run a smaller --case selection.")
            self.last_dropped = page["dropped"]
            next_cursor = page["nextSequence"]
            require(next_cursor >= self.cursor, "Trace cursor moved backwards")
            if page["records"]:
                require(page["records"][0]["sequence"] == max(1, self.cursor),
                        "Trace omitted unread MIDI output before the returned page")
                require(next_cursor > self.cursor, "Trace pagination did not advance")
            self.cursor = next_cursor
            if len(page["records"]) < 500:
                break

    def wait(self, predicate, description: str, timeout: float | None = None) -> dict:
        deadline = time.monotonic() + (timeout or self.timeout)
        while time.monotonic() < deadline:
            status = self.status()
            self.drain()
            if predicate(status):
                return status
            time.sleep(0.12)
        raise AssertionError(f"Timed out waiting for {description}; last status: {self.statuses[-1]}")

    def observe(self, seconds: float) -> list[dict]:
        deadline = time.monotonic() + seconds
        samples = []
        while time.monotonic() < deadline:
            samples.append(self.status())
            self.drain()
            time.sleep(0.12)
        return samples

    def fixture(self, fixture: Fixture) -> str:
        if fixture.name not in self.fixture_ids:
            result = self.command("load", name=fixture.name + ".mid",
                                  midiBase64=base64.b64encode(fixture.smf()).decode())
            self.fixture_ids[fixture.name] = result["itemId"]
        return self.fixture_ids[fixture.name]

    def start_case(self) -> None:
        self.records, self.commands, self.statuses = [], [], []
        self.capture_mark = self.capture.mark() if self.capture else None
        self.command("stop")
        self.command("settings", settings=BASE_SETTINGS, volumePercent=100)
        self.wait(lambda state: state["mode"] == "Idle", "idle before case")
        if self.capture:
            self.capture.wait_quiet(self.capture_drain)
        state = self.status()
        self.cursor = state["traceNextSequence"]
        self.last_dropped = state["traceDropped"]
        self.records, self.commands, self.statuses = [], [], []
        self.capture_mark = self.capture.mark() if self.capture else None

    def settings(self, settings: dict, volume: int | None = None) -> None:
        self.command("settings", settings=settings, **({"volumePercent": volume} if volume is not None else {}))

    def play(self, ids: list[str], playlist=False) -> None:
        before = len(note_ons(self.records))
        self.command("play", itemIds=ids, playlist=playlist)
        self.wait(lambda state: state["mode"] == "Playing" or
                  (state["mode"] == "Idle" and len(note_ons(self.records)) > before), "playback start or completed short phrase")
        if self.screen_off:
            self.bridge.set_screen_awake(False)

    def finish(self, timeout: float | None = None) -> None:
        self.wait(lambda state: state["mode"] == "Idle", "normal playback completion", timeout=timeout)
        self.drain()


def expected_timing(case: Case) -> list[tuple[int, int, int, int]]:
    remaining = iter(case.fixture.notes)
    result = []
    for channel, pitch, _ in case.expected_notes:
        for source in remaining:
            shift = case.settings.get("transposeSemitones", 0)
            if source.channel == 10 and case.settings.get("excludeDrumChannelFromTranspose", True):
                shift = 0
            if source.pitch + shift == pitch:
                result.append((channel, pitch, source.at_ms, source.end_ms))
                break
        else:
            raise AssertionError("Invalid test specification: expected note has no fixture timing")
    return result


def run_static(session: Session, case: Case) -> None:
    item_id = session.fixture(case.fixture)
    settings = dict(case.settings)
    if case.assignments:
        settings["songChannelAssignments"] = [{"songId": item_id, "outputChannels": case.assignments}]
    if case.programs:
        settings["songInstrumentOverrides"] = [{"songId": item_id, "channelPrograms": case.programs}]
    if case.song_controls is not None:
        settings["songChannelControls"] = [{"songId": item_id, "controls": case.song_controls}]
    session.settings(settings, case.volume)
    session.play([item_id])
    session.finish(timeout=max(session.timeout, case.fixture.duration_ms / 1000 * 100 / case.settings.get("tempoPercent", 100) + 5))
    assert_notes(session.records, case.expected_notes)
    assert_note_timing(session.records, expected_timing(case), case.settings.get("tempoPercent", 100))
    if case.expected_pedals is not None:
        assert_pedals(session.records, case.expected_pedals)
    if case.expected_pedals:
        timing = expected_timing(case)
        tempo = case.settings.get("tempoPercent", 100)
        if timing:
            first_on = next(record for record in session.records if len(record["data"]) == 3
                            and record["data"][0] & 0xF0 == 0x90 and record["data"][2] > 0
                            and record["data"][1] != 18)
            origin = first_on["timestampNs"] - timing[0][2] * 1_000_000 * 100 / tempo
        else:
            first_pedal = next(record for record in session.records if len(record["data"]) == 3
                               and record["data"][0] & 0xF0 == 0xB0
                               and record["data"][1] in (64, 66, 67, 69) and record["data"][2] > 0)
            first_at = min(at for at, data in case.fixture.messages if len(data) == 3
                           and data[0] & 0xF0 == 0xB0 and data[1] in (64, 66, 67, 69) and data[2] >= 64)
            origin = first_pedal["timestampNs"] - first_at * 1_000_000 * 100 / tempo
        if case.name == "pedal-binary-threshold":
            assert_positive_pedal_timing(session.records, [(1, 64, 127, 1200)], origin, tempo)
        elif case.name == "pedal-continuous":
            assert_positive_pedal_timing(session.records, [(1, 64, 20, 600), (1, 64, 63, 900),
                                                         (1, 64, 64, 1200), (1, 64, 90, 1500)], origin, tempo)
        releases = [(channel, controller, max(at for at, data in case.fixture.messages
                     if len(data) == 3 and data[0] & 0xF0 == 0xB0 and data[1] == controller and data[2] == 0))
                    for channel, controller in sorted({(channel, controller) for channel, controller, _ in case.expected_pedals})]
        assert_pedal_release_timing(session.records, releases, origin, tempo)
    for data in case.messages:
        assert_contains(session.records, data)
    if case.name == "standard-volume":
        assert_effective_controller(session.records, 7, {1: 63, 4: 31, 10: 63})
    if case.settings.get("mergeAllInstrumentsToPianoChannel"):
        programs = [record["data"] for record in session.records
                    if len(record["data"]) == 2 and record["data"][0] & 0xF0 == 0xC0]
        require(bool(programs) and all(data == [0xC0, 0] for data in programs),
                f"Merge mode leaked a conflicting source program: {programs}")
    if case.settings.get("lockedInstrumentProgram") is not None:
        locked = case.settings["lockedInstrumentProgram"]
        for channel in {note[0] for note in case.expected_notes} - {10}:
            assert_program_override_stable(session.records, channel, locked)
        if any(note[0] == 10 for note in case.expected_notes):
            assert_program_override_stable(session.records, 10, 0)
    elif case.programs:
        for source, program in case.programs.items():
            destination = 1 if program == 0 else source
            actual = [record["data"][1] for record in session.records
                      if len(record["data"]) == 2 and record["data"][0] == 0xC0 | (destination - 1)]
            require(bool(actual) and all(value == program for value in actual),
                    f"Instrument override was overwritten on channel {destination}: {actual}")
    if case.kind == "roll":
        actual = [note for note in note_ons(session.records, include_roll=True) if note[1] == 18]
        require(actual == [(1, 18, 127)], f"Roll note-on sequence differs: {actual}")
        assert_contains(session.records, (0x80, 18, 0))
    else:
        require(not any(note[1] == 18 for note in note_ons(session.records, include_roll=True)),
                "Standard pedal mode unexpectedly sent roll note 18")
    if case.kind == "fan-in":
        assert_pedal_hold(session.records, 1_200_000_000)


def run_live(session: Session, case: Case) -> None:
    # A long held interval avoids letting ADB roundtrips cross the action window.
    # After the live operation, seek near the future phrase to keep the case short.
    fixture = PAUSE
    item_id = session.fixture(fixture)
    tail_us = (fixture.notes[1].at_ms - 500) * 1000
    session.play([item_id])
    session.wait(lambda state: state["progressUs"] >= 1_100_000 and len(note_ons(session.records)) >= 1,
                 "first held note and pedal")
    expected = [(1, 60, 40), (1, 64, 48), (1, 67, 56)]
    if case.kind == "pause":
        for _ in range(session.cycles):
            session.command("pause")
            paused = session.wait(lambda state: state["mode"] == "Paused", "pause")
            # Waiting for quiet checks completion of async note cleanup as well as the UI state.
            session.wait(lambda state: quiet_now(session.records), "pause cleanup")
            start = len(session.records)
            statuses = session.observe(0.4)
            require(all(state["mode"] == "Paused" for state in statuses), "Pause did not remain active")
            positions = [state["progressUs"] for state in statuses] + [paused["progressUs"]]
            require(max(positions) - min(positions) <= 200_000, "Playback position advanced while paused")
            require(not note_ons(session.records[start:]), "Musical note-on sent while paused")
            require(not positive_pedals(session.records[start:]), "Pedal was re-enabled while paused")
            start = len(session.records)
            session.command("resume")
            session.wait(lambda state: state["mode"] == "Playing"
                         and (1, 64, 127) in positive_pedals(session.records[start:]), "resume with sustain restore")
        session.command("seek", progressUs=tail_us)
        session.finish()
    elif case.kind == "stop":
        for cycle in range(session.cycles):
            if cycle:
                session.play([item_id])
                session.wait(lambda state: state["progressUs"] >= 1_100_000,
                             "held note before another active stop")
            start = len(session.records)
            session.command("stop")
            session.wait(lambda state: state["mode"] == "Idle", "stop")
            assert_quiet(session.records)
            assert_contains(session.records[start:], (0x80, 60, 0))
            assert_panic(session.records[start:])
            # Stop must pass its own release assertions before independent Panic is tested.
            start = len(session.records)
            session.command("panic")
            session.drain()
            assert_panic(session.records[start:])
            assert_quiet(session.records)
        start = len(session.records)
        session.observe(0.6)
        require(not note_ons(session.records[start:]), "Notes continued after stopping")
        expected = [(1, 60, 40)] * session.cycles
    elif case.kind == "seek":
        start = len(session.records)
        session.command("seek", progressUs=tail_us)
        session.wait(lambda state: state["progressUs"] >= tail_us
                     and (1, 64, 127) in positive_pedals(session.records[start:]), "seek sustain restoration")
        session.finish()
    else:
        start = len(session.records)
        if case.kind == "live-route":
            session.settings({"songChannelAssignments": [{"songId": item_id, "outputChannels": {"2": 6}}]})
            expected = [(1, 60, 40), (6, 64, 48), (6, 67, 56)]
        elif case.kind == "live-mute":
            session.settings({"channelControls": [{"channel": 2, "muted": True}]})
            expected = [(1, 60, 40)]
        elif case.kind == "live-solo":
            session.settings({"channelControls": [{"channel": 4, "solo": True}]})
            expected = [(1, 60, 40)]
        elif case.kind == "live-volume":
            session.settings({}, 50)
            session.drain()
            assert_held_note_preserved(session.records[start:], 1, 60)
            expected = [(1, 60, 40), (1, 64, 24), (1, 67, 28)]
        elif case.kind == "live-instrument":
            session.settings({"songInstrumentOverrides": [{"songId": item_id, "channelPrograms": {"2": 73}}]})
        if case.kind in ("live-route", "live-mute", "live-solo", "live-instrument"):
            session.wait(lambda state: any(record["data"] == [0x80, 60, 0]
                                          for record in session.records[start:]), "old-route note release", timeout=2.5)
        if case.kind == "live-route":
            session.wait(lambda state: (6, 64, 127) in positive_pedals(session.records[start:]),
                         "sustain restoration on live route", timeout=5)
        if case.kind == "live-instrument":
            session.wait(lambda state: any(record["data"] == [0xC0, 73] for record in session.records[start:]),
                         "live instrument program before seek", timeout=5)
            assert_program_override_stable(session.records[start:], 1, 73)
        session.command("seek", progressUs=tail_us)
        session.finish()
        if case.kind == "live-instrument":
            assert_program_override_stable(session.records[start:], 1, 73)
        if case.kind == "live-route":
            transition = session.records[start:]
            old_off = next((index for index, record in enumerate(transition) if record["data"] == [0xB0, 64, 0]), None)
            new_on = next((index for index, record in enumerate(transition) if record["data"] == [0xB5, 64, 127]), None)
            require(old_off is not None and new_on is not None and old_off < new_on,
                    "Live route failed to release old sustain before restoring sustain on the new output")
    assert_notes(session.records, expected)
    if len(expected) == 3 and case.kind != "stop":
        # The held first note may be intentionally cut by pause, seek or route cleanup.
        # Future notes still need their own timely releases, not only a final panic.
        future = [record for record in session.records if len(record["data"]) == 3
                  and record["data"][0] & 0xF0 in (0x80, 0x90)
                  and record["data"][1] in (64, 67)]
        assert_note_timing(future, [(expected[index][0], note.pitch, note.at_ms, note.end_ms)
                                   for index, note in enumerate(fixture.notes) if index > 0])


def quiet_now(records: list[dict]) -> bool:
    try:
        assert_quiet(records)
        return True
    except AssertionError:
        return False


def run_playlist(session: Session, case: Case) -> None:
    ids = [session.fixture(PLAYLIST_A), session.fixture(PLAYLIST_B)]
    session.settings(case.settings)
    session.play(ids, playlist=True)
    expected = [(1, 60, 40), (1, 64, 40)]
    if case.kind in ("repeat-one", "repeat-playlist"):
        target = 2 if case.kind == "repeat-one" else 3
        session.wait(lambda state: len(note_ons(session.records)) >= target, "repeated track")
        session.command("stop")
        session.wait(lambda state: state["mode"] == "Idle", "stop repeating playlist")
        observed = note_ons(session.records)
        require(len(observed) >= target, "Repeat ended before the requested number of tracks")
        expected = [(1, 60 if target == 2 or index % 2 == 0 else 64, 40) for index in range(len(observed))]
    else:
        session.finish()
        if case.kind == "playlist-current":
            expected = expected[:1]
        elif case.kind == "shuffle":
            require(sorted(note_ons(session.records)) == sorted(expected),
                    "Shuffle lost, duplicated or changed playlist notes")
            expected = note_ons(session.records)
    assert_notes(session.records, expected)


def run_sweep(session: Session) -> None:
    item_id = session.fixture(PLAYLIST_A)
    for channel in range(1, 17):
        start = len(session.records)
        session.settings({"acousticPianoInputChannel": channel})
        session.play([item_id])
        session.finish()
        assert_notes(session.records[start:], [(channel, 60, 40)])
        assert_note_timing(session.records[start:], [(channel, 60, 500, 750)])


def run_lock_clear(session: Session) -> None:
    item_id = session.fixture(INSTRUMENT)
    session.settings({"lockedInstrumentProgram": 73})
    session.play([item_id])
    session.finish()
    assert_notes(session.records, [(4, 67, 40), (4, 69, 48)])
    assert_program_override_stable(session.records, 4, 73)
    start = len(session.records)
    session.settings({"lockedInstrumentProgram": None})
    session.play([item_id])
    session.finish()
    replay = session.records[start:]
    assert_notes(replay, [(4, 67, 40), (4, 69, 48)])
    program = None
    programs_at_notes = []
    for record in replay:
        data = record["data"]
        if data[0] == 0xC3:
            program = data[1]
        if len(data) == 3 and data[0] == 0x93 and data[2] > 0:
            programs_at_notes.append(program)
    require(programs_at_notes == [40, 41], f"Unlock failed to restore embedded programs: {programs_at_notes}")


def run_song_mix(session: Session) -> None:
    first, second = session.fixture(PLAYLIST_A), session.fixture(PLAYLIST_B)
    session.settings({"channelControls": [{"channel": 1, "volumePercent": 50}],
                      "songChannelControls": [
                          {"songId": first, "controls": [{"channel": 1, "volumePercent": 25}]},
                          {"songId": second, "controls": [{"channel": 1, "volumePercent": 75}]}]})
    session.play([first, second, first], playlist=True)
    session.finish()
    assert_notes(session.records, [(1, 60, 10), (1, 64, 30), (1, 60, 10)])
    start = len(session.records)
    session.settings({"songChannelControls": []})
    session.play([first, second], playlist=True)
    session.finish()
    assert_notes(session.records[start:], [(1, 60, 20), (1, 64, 20)])


def execute_case(session: Session, case: Case) -> None:
    session.start_case()
    if case.kind in ("static", "tempo", "roll", "fan-in"):
        run_static(session, case)
    elif case.kind in ("playlist", "playlist-current", "repeat-one", "repeat-playlist", "shuffle"):
        run_playlist(session, case)
    elif case.kind == "sweep":
        run_sweep(session)
    elif case.kind == "lock-clear":
        run_lock_clear(session)
    elif case.kind == "song-mix":
        run_song_mix(session)
    elif case.kind == "chord-stop":
        session.play([session.fixture(case.fixture)])
        session.wait(lambda state: len(note_ons(session.records)) == len(case.expected_notes), "all chord voices")
        start = len(session.records)
        session.command("stop")
        session.wait(lambda state: state["mode"] == "Idle", "stop with held chord")
        assert_notes(session.records, case.expected_notes)
        assert_panic(session.records[start:])
    else:
        run_live(session, case)
    assert_trace(session.records)
    assert_quiet(session.records)


def write_reports(output: Path, report: dict) -> None:
    output.mkdir(parents=True, exist_ok=True)
    (output / "report.json").write_text(json.dumps(report, indent=2) + "\n")
    failures = sum(result["outcome"] != "passed" for result in report["cases"])
    suite = ET.Element("testsuite", name="NoteCast Disklavier hardware",
                       tests=str(len(report["cases"])), failures=str(failures),
                       errors=str(bool(report.get("sessionError")) + len(report.get("cleanupErrors", []))))
    properties = ET.SubElement(suite, "properties")
    ET.SubElement(properties, "property", name="evidence", value=report.get("evidence", EVIDENCE))
    for result in report["cases"]:
        element = ET.SubElement(suite, "testcase", classname="notecast.hardware",
                                name=result["name"], time=f"{result['durationSeconds']:.3f}")
        if result["outcome"] != "passed":
            ET.SubElement(element, "failure", message=result["error"]).text = result["error"]
    for error in ([report["sessionError"]] if report.get("sessionError") else []) + report.get("cleanupErrors", []):
        element = ET.SubElement(suite, "testcase", classname="notecast.hardware", name="session-cleanup")
        ET.SubElement(element, "error", message=error).text = error
    suite.set("tests", str(len(suite.findall("testcase"))))
    ET.indent(suite)
    ET.ElementTree(suite).write(output / "report.xml", encoding="utf-8", xml_declaration=True)


def git_identity() -> dict:
    try:
        def git(*args):
            return subprocess.check_output(["git", *args], text=True, stderr=subprocess.DEVNULL,
                                           cwd=Path(__file__).resolve().parents[2], timeout=5).strip()
        return {"revision": git("rev-parse", "HEAD"), "dirty": bool(git("status", "--porcelain"))}
    except (OSError, subprocess.SubprocessError):
        return {"revision": None, "dirty": None}


def same_midi_address(requested: str, actual: str | None) -> bool:
    if actual is None:
        return False
    # Android reports a connected Bluetooth MAC without the selection-list prefix.
    first, second = requested.removeprefix("midi-bt:"), actual.removeprefix("midi-bt:")
    mac = r"(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}"
    if re.fullmatch(mac, first) and re.fullmatch(mac, second):
        return first.casefold() == second.casefold()
    return requested == actual


def connect_device(bridge: AdbBridge, address: str, timeout: float) -> dict:
    bridge.command("connect", address=address)
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status = bridge.command("status")
        if status.get("connected") and same_midi_address(address, status.get("address")):
            return status
        time.sleep(0.2)
    raise BridgeError(f"MIDI connection to {address!r} did not complete within {timeout:g}s; status: {status}")


def run(args) -> int:
    timestamp = datetime.now(timezone.utc).strftime("%Y%m%d-%H%M%S")
    output = Path(args.output or f"build/hardware-test/{timestamp}").resolve()
    output.mkdir(parents=True, exist_ok=True)
    selected = [CASE_BY_NAME[name] for name in args.case] if args.case else CASES
    evidence_kind = CAPTURE_EVIDENCE if args.capture_port else EVIDENCE
    report = {"startedUtc": datetime.now(timezone.utc).isoformat(), "evidence": evidence_kind,
              "source": git_identity(), "serial": args.serial, "cases": [], "cleanupErrors": [],
              "cycles": args.cycles, "repeat": args.repeat, "selectedCases": [case.name for case in selected]}
    session = None
    capture = None
    begun = False
    restore_screen = None
    exit_code = 1
    try:
        bridge = AdbBridge(args.adb, args.serial, args.timeout, package=args.package)
        report["serial"] = bridge.serial
        report["package"] = args.package
        if args.install_apk:
            bridge.install(str(Path(args.install_apk).resolve(strict=True)))
        if args.connect_address:
            connect_device(bridge, args.connect_address, args.timeout)
        initial = bridge.command("status")
        report["device"] = initial
        require(initial.get("connected"), "Connect the Yamaha Disklavier MIDI device in NoteCast before running this suite")
        require(not initial.get("sessionActive"), "Another hardware-test session is already active")
        if args.capture_port:
            capture = AlsaCapture(args.capture_port)
            capture.start()
            report["capture"] = {"port": args.capture_port, "drainSeconds": args.capture_drain,
                                 "evidence": CAPTURE_EVIDENCE}
        if getattr(args, "screen_off", False):
            restore_screen = bridge.screen_awake()
            report["screenOff"] = True
        begin = bridge.begin()
        begun = True
        session = Session(bridge, args.timeout, args.cycles, capture, args.capture_drain)
        session.screen_off = getattr(args, "screen_off", False)
        report["session"] = {key: value for key, value in begin.items() if key != "token"}
        print(f"Running {len(selected) * args.repeat} cases on {bridge.serial}. {evidence_kind}", flush=True)
        for iteration in range(1, args.repeat + 1):
            for case in selected:
                label = case.name if args.repeat == 1 else f"{case.name}-{iteration}"
                print(f"  {label} ...", end="", flush=True)
                started = time.monotonic()
                result = {"name": label, "description": case.description, "coverage": list(case.coverage),
                          "outcome": "passed", "error": None, "traceFile": label + ".json"}
                fatal = False
                try:
                    execute_case(session, case)
                except Exception as error:
                    result.update(outcome="failed", error=str(error))
                    fatal = isinstance(error, BridgeError)
                except (KeyboardInterrupt, SystemExit) as error:
                    result.update(outcome="interrupted", error=f"Interrupted: {error}")
                    fatal = True
                finally:
                    try:
                        cleanup_start = len(session.records)
                        session.command("stop")
                        session.command("panic")
                        session.drain()
                        assert_trace(session.records[cleanup_start:])
                        assert_quiet(session.records)
                        if result["outcome"] == "passed":
                            assert_trace(session.records)
                    except Exception as error:
                        result.update(outcome="failed", error=f"{result.get('error') or ''} Cleanup: {error}".strip())
                        fatal = True
                    if capture and session.capture_mark is not None:
                        try:
                            capture.wait_quiet(args.capture_drain)
                            received = capture.snapshot(session.capture_mark)
                            result["receipt"] = compare_channel_messages(session.records, received)
                            result["receipt"]["noteTiming"] = received_note_timing(session.records, received)
                            if case.kind in ("static", "tempo", "roll", "fan-in"):
                                observed = [{"data": record["data"], "timestampNs": record["hostReadMonotonicNs"]}
                                            for record in received if record.get("data") is not None]
                                assert_note_timing(observed, expected_timing(case),
                                                   case.settings.get("tempoPercent", 100))
                                result["receipt"]["fixtureNoteTiming"] = "passed" if case.expected_notes else "no_notes_expected"
                        except Exception as error:
                            result.update(outcome="failed", error=f"{result.get('error') or ''} Receipt: {error}".strip())
                            received = capture.snapshot(session.capture_mark)
                        result["receivedFile"] = label + ".received.json"
                        result["rawCaptureFile"] = label + ".alsa.log"
                        (output / result["receivedFile"]).write_text(json.dumps(received, indent=2) + "\n")
                        (output / result["rawCaptureFile"]).write_text("\n".join(record["raw"] for record in received) + "\n")
                    result["durationSeconds"] = time.monotonic() - started
                    evidence = {**result, "evidence": evidence_kind, "records": session.records,
                                "commands": session.commands, "statuses": session.statuses,
                                "settings": {**BASE_SETTINGS, **case.settings}, "masterVolume": case.volume}
                    (output / result["traceFile"]).write_text(json.dumps(evidence, indent=2) + "\n")
                    report["cases"].append(result)
                    write_reports(output, report)
                    print(f" {result['outcome'].upper()}" + (f": {result['error']}" if result["error"] else ""), flush=True)
                if fatal:
                    raise BridgeError(result["error"])
        exit_code = int(any(result["outcome"] != "passed" for result in report["cases"]))
    except (Exception, KeyboardInterrupt) as error:
        report["sessionError"] = str(error) or type(error).__name__
        print(f"Hardware suite stopped: {report['sessionError']}", file=sys.stderr)
    finally:
        if begun:
            for action in (lambda: bridge.command("stop"), bridge.end):
                try:
                    action()
                except Exception as error:
                    report["cleanupErrors"].append(str(error))
            if report["cleanupErrors"]:
                exit_code = 1
                print("Cleanup could not be confirmed: " + "; ".join(report["cleanupErrors"]), file=sys.stderr)
        if capture:
            capture.close()
            (output / "capture-session.alsa.log").write_text("\n".join(record["raw"] for record in capture.snapshot()) + "\n")
        if restore_screen is not None:
            try:
                bridge.set_screen_awake(restore_screen)
            except Exception as error:
                report["cleanupErrors"].append(str(error))
                exit_code = 1
        report["finishedUtc"] = datetime.now(timezone.utc).isoformat()
        write_reports(output, report)
        print(f"Reports: {output}", flush=True)
    return exit_code


def positive_int(value: str) -> int:
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("must be at least 1")
    return number


def cycle_count(value: str) -> int:
    number = positive_int(value)
    if number > 3:
        raise argparse.ArgumentTypeError("must be between 1 and 3; use --repeat for longer reliability runs")
    return number


def parser() -> argparse.ArgumentParser:
    from .recording import RECORD_FIXTURES
    root = argparse.ArgumentParser(description="On-demand NoteCast/Disklavier tests. `run` plays MIDI on the connected device.")
    commands = root.add_subparsers(dest="command", required=True)
    commands.add_parser("list", help="list test cases without accessing ADB")
    descriptions = {"status": "read debug-app connection status", "devices": "list MIDI devices known to the app",
                    "connect": "connect to a known MIDI device without screen taps", "disconnect": "disconnect the idle test app",
                    "run": "play test MIDI and validate Android output",
                    "record": "send computer MIDI and validate Android recording and SMF export"}
    for name, description in descriptions.items():
        command = commands.add_parser(name, help=description)
        command.add_argument("--adb", default="adb", help="ADB executable (default: adb)")
        command.add_argument("--serial", help="ADB device serial; required when multiple devices are ready")
        command.add_argument("--package", default=AdbBridge.DEFAULT_PACKAGE,
                             help="Android application ID (default: isolated hardware-test build)")
        command.add_argument("--timeout", type=float, default=20, help="ADB and scenario wait timeout in seconds (default: 20)")
        if name == "connect":
            command.add_argument("address", help="exact address returned by `devices`")
        if name == "record":
            command.add_argument("--send-port", required=True, help="ALSA output client:port wired to the Bluetooth adapter MIDI input")
            command.add_argument("--case", choices=list(RECORD_FIXTURES), action="append", help="input fixture; repeatable, default: all")
            command.add_argument("--output", help="report directory")
            command.add_argument("--repeat", type=positive_int, default=1)
        if name == "run":
            command.add_argument("--screen-off", action="store_true", help="test playback with the screen asleep; restore its initial wake state afterward")
            command.add_argument("--case", choices=list(CASE_BY_NAME), action="append", help="run only this case; repeatable")
            command.add_argument("--output", help="report directory (default: build/hardware-test/UTC-timestamp)")
            command.add_argument("--install-apk", help="explicitly install this debug APK with adb install -r before testing")
            command.add_argument("--connect-address", help="connect this known MIDI address before running (useful after --install-apk)")
            command.add_argument("--capture-port", help="receive-only ALSA client:port for independent MIDI receipt comparison (Linux)")
            command.add_argument("--capture-drain", type=float, default=1.0,
                                 help="seconds of receive quiet at case boundaries (default: 1)")
            command.add_argument("--repeat", type=positive_int, default=1, help="repeat every selected case this many times")
            command.add_argument("--cycles", type=cycle_count, default=3,
                                 help="pause/resume and repeated-stop cycles per short fixture (1-3; use --repeat for longer runs)")
    return root


def main(argv=None) -> int:
    args = parser().parse_args(argv)
    if args.command == "list":
        for case in CASES:
            print(f"{case.name:32} {case.description}")
        return 0
    if args.timeout <= 0:
        parser().error("--timeout must be positive")
    if args.command == "run" and not 0.1 <= args.capture_drain <= 5:
        parser().error("--capture-drain must be between 0.1 and 5 seconds")
    if args.command in ("status", "devices", "connect", "disconnect"):
        try:
            bridge = AdbBridge(args.adb, args.serial, args.timeout, package=args.package)
            result = connect_device(bridge, args.address, args.timeout) if args.command == "connect" else bridge.command(args.command)
            print(json.dumps({"serial": bridge.serial, **result}, indent=2))
            return 0
        except BridgeError as error:
            print(str(error), file=sys.stderr)
            return 1
    # Treat termination like Ctrl-C so the finally blocks attempt stop and snapshot restoration.
    def terminate(_signum, _frame):
        raise KeyboardInterrupt("termination signal")
    signal.signal(signal.SIGTERM, terminate)
    if args.command == "record":
        from .recording import run_record
        return run_record(args)
    return run(args)
