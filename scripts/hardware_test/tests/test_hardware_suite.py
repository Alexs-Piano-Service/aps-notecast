"""Offline oracle/transport/cleanup tests. These never invoke ADB or play a device."""
from __future__ import annotations

import argparse
import base64
import contextlib
import io
import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from hardware_test.cases import CASES, CASE_BY_NAME
from hardware_test.checks import (assert_notes, assert_note_timing, assert_pedal_release_timing,
                                  assert_pedals, assert_quiet, assert_trace)
from hardware_test.fixtures import BASIC, DENSE, FIXTURES, SOURCE_PEDAL, variable_length
from hardware_test.protocol import AdbBridge, BridgeError, choose_serial, decode_response
from hardware_test.runner import Session, cycle_count, expected_timing, main, run


class CliBoundsTest(unittest.TestCase):
    def test_cycle_count_cannot_outlast_the_short_pause_fixture(self):
        self.assertEqual(cycle_count("1"), 1)
        self.assertEqual(cycle_count("3"), 3)
        for count in ("0", "4", "100"):
            with self.assertRaises(argparse.ArgumentTypeError):
                cycle_count(count)


def record(data, sequence=1, at_ms=0, error=None):
    return {"sequence": sequence, "timeNs": at_ms * 1_000_000,
            "timestampNs": at_ms * 1_000_000, "data": list(data), "error": error}


def trace(*events):
    return [record(data, index + 1, at) for index, (at, data) in enumerate(events)]


def envelope(result=None, error=None):
    response = {"ok": error is None, "result": result} if error is None else {"ok": False, "error": error}
    return "Result: Bundle[{result=" + base64.b64encode(json.dumps(response).encode()).decode() + "}]"


class ProtocolTest(unittest.TestCase):
    def test_playback_and_recording_start_from_foreground_without_recreating_top_activity(self):
        for command in ("play", "record-start"):
            with patch("hardware_test.protocol.subprocess.run") as process:
                process.side_effect = [subprocess.CompletedProcess([], 0, "A\tdevice\n", ""),
                                       subprocess.CompletedProcess([], 0, "", ""),
                                       subprocess.CompletedProcess([], 0, "", ""),
                                       subprocess.CompletedProcess([], 0, "inputRestricted=false", ""),
                                       subprocess.CompletedProcess([], 0, "Status: ok", ""),
                                       subprocess.CompletedProcess([], 0, envelope({}), "")]
                AdbBridge().command(command)
                calls = [call.args[0] for call in process.call_args_list]
                self.assertEqual(calls[1][-2:], ["keyevent", "224"])
                self.assertEqual(calls[2][-2:], ["wm", "dismiss-keyguard"])
                self.assertIn("--activity-single-top", calls[4])
                self.assertIn("--activity-clear-top", calls[4])
                self.assertIn("content", calls[5])

    def test_failed_activity_start_does_not_issue_playback(self):
        with patch("hardware_test.protocol.subprocess.run") as process:
            process.side_effect = [subprocess.CompletedProcess([], 0, "A\tdevice\n", ""),
                                   subprocess.CompletedProcess([], 0, "", ""),
                                   subprocess.CompletedProcess([], 0, "", ""),
                                   subprocess.CompletedProcess([], 0, "inputRestricted=false", ""),
                                   subprocess.CompletedProcess([], 0, "Error: Activity not found", "")]
            with self.assertRaisesRegex(BridgeError, "foreground"):
                AdbBridge().command("play")
            self.assertEqual(process.call_count, 5)

    def test_authentication_lock_stops_before_starting_activity_or_midi(self):
        with patch("hardware_test.protocol.subprocess.run") as process:
            process.side_effect = [subprocess.CompletedProcess([], 0, "A\tdevice\n", ""),
                                   subprocess.CompletedProcess([], 0, "", ""),
                                   subprocess.CompletedProcess([], 0, "", ""),
                                   subprocess.CompletedProcess([], 0, "inputRestricted=true", "")]
            with self.assertRaisesRegex(BridgeError, "Unlock the connected test device"):
                AdbBridge().command("play")
            self.assertEqual(process.call_count, 4)

    def test_selects_only_ready_device(self):
        output = "List of devices attached\nA\tunauthorized\nB\tdevice product:test\n"
        self.assertEqual(choose_serial(output, None), "B")
        with self.assertRaisesRegex(BridgeError, "not ready"):
            choose_serial(output, "A")

    def test_multiple_ready_devices_requires_explicit_serial(self):
        output = "List of devices attached\nA\tdevice\nB\tdevice\n"
        with self.assertRaisesRegex(BridgeError, "exactly one"):
            choose_serial(output, None)
        self.assertEqual(choose_serial(output, "B"), "B")

    def test_decodes_real_bundle_format(self):
        self.assertEqual(decode_response(envelope({"connected": True})), {"connected": True})

    def test_rejects_provider_errors_and_malformed_results(self):
        for output in ("No result found", "result=!!!!", "result=AAAA", envelope(error="expired session"), envelope([])):
            with self.subTest(output=output), self.assertRaises(BridgeError):
                decode_response(output)

    def test_shell_never_receives_unencoded_user_data(self):
        with patch("hardware_test.protocol.subprocess.run") as process:
            process.side_effect = [subprocess.CompletedProcess([], 0, "List of devices attached\nA\tdevice\n", ""),
                                   subprocess.CompletedProcess([], 0, envelope({}), "")]
            bridge = AdbBridge()
            dangerous = "$(touch /tmp/unwanted); `exit`\n'\""
            bridge.command("load", name=dangerous)
            arguments = process.call_args.args[0]
            self.assertNotIn(dangerous, arguments)
            request = json.loads(base64.b64decode(arguments[-1]))
            self.assertEqual(request["name"], dangerous)
            self.assertFalse(process.call_args.kwargs.get("shell", False))

    def test_timeout_is_an_explicit_failure(self):
        with patch("hardware_test.protocol.subprocess.run", side_effect=subprocess.TimeoutExpired("adb", 20)):
            with self.assertRaisesRegex(BridgeError, "timed out"):
                AdbBridge()

    def test_zero_exit_provider_stderr_is_preserved(self):
        with patch("hardware_test.protocol.subprocess.run") as process:
            process.side_effect = [subprocess.CompletedProcess([], 0, "List of devices attached\nA\tdevice\n", ""),
                                   subprocess.CompletedProcess([], 0, "", "Error: Could not find provider")]
            bridge = AdbBridge()
            with self.assertRaisesRegex(BridgeError, "Could not find provider"):
                bridge.command("status")

    def test_package_override_changes_authority_without_shell_injection(self):
        with patch("hardware_test.protocol.subprocess.run") as process:
            process.side_effect = [subprocess.CompletedProcess([], 0, "A\tdevice\n", ""),
                                   subprocess.CompletedProcess([], 0, envelope({}), "")]
            AdbBridge(package="com.alexanderpeppe.notecast").command("status")
            self.assertIn("content://com.alexanderpeppe.notecast.hardwaretest", process.call_args.args[0])
        with self.assertRaisesRegex(BridgeError, "Invalid Android package"):
            AdbBridge(package="com.example;reboot")


class OracleTest(unittest.TestCase):
    def test_correct_note_and_pedal_stream(self):
        records = trace((100, (0x90, 60, 40)), (150, (0xB0, 64, 127)),
                        (300, (0x80, 60, 0)), (400, (0xB0, 64, 0)))
        assert_trace(records)
        assert_notes(records, [(1, 60, 40)])
        assert_note_timing(records, [(1, 60, 100, 300)])
        assert_pedals(records, [(1, 64, 127)])
        assert_pedal_release_timing(records, [(1, 64, 400)], origin_ns=0)
        assert_quiet(records)

    def test_dropped_duplicate_wrong_route_or_wrong_velocity_note_fails(self):
        expected = [(1, 60, 40), (1, 64, 48)]
        for notes in ([(0x90, 60, 40)], [(0x90, 60, 40)] * 2,
                      [(0x91, 60, 40), (0x90, 64, 48)], [(0x90, 60, 39), (0x90, 64, 48)]):
            with self.subTest(notes=notes), self.assertRaises(AssertionError):
                assert_notes([record(data, index + 1) for index, data in enumerate(notes)], expected)

    def test_end_panic_cannot_hide_missing_source_note_off(self):
        records = trace((600, (0x90, 60, 40)), (2600, (0x80, 60, 0)), (2600, (0xB0, 123, 0)))
        assert_notes(records, [(1, 60, 40)])  # Count alone is intentionally insufficient.
        assert_quiet(records)
        with self.assertRaisesRegex(AssertionError, "off timing"):
            assert_note_timing(records, [(1, 60, 600, 900)])

    def test_end_panic_cannot_hide_missing_source_pedal_off(self):
        records = trace((700, (0xB0, 64, 127)), (2600, (0xB0, 64, 0)))
        assert_pedals(records, [(1, 64, 127)])
        assert_quiet(records)
        with self.assertRaisesRegex(AssertionError, "release differs"):
            assert_pedal_release_timing(records, [(1, 64, 2250)], origin_ns=0)

    def test_overlapping_same_pitch_releases_each_voice(self):
        records = trace((600, (0x90, 60, 40)), (900, (0x90, 60, 48)),
                        (1600, (0x80, 60, 0)), (2100, (0x80, 60, 0)))
        assert_note_timing(records, [(1, 60, 600, 1600), (1, 60, 900, 2100)])
        with self.assertRaises(AssertionError):
            assert_notes(records[:-1], [(1, 60, 40), (1, 60, 48)])

    def test_note_timing_honors_tempo(self):
        records = trace((1200, (0x90, 60, 40)), (1800, (0x80, 60, 0)))
        assert_note_timing(records, [(1, 60, 600, 900)], tempo=50)
        with self.assertRaises(AssertionError):
            assert_note_timing(records, [(1, 60, 600, 900)], tempo=100)

    def test_stuck_notes_and_pedals_fail(self):
        for data in ((0x90, 60, 40), (0xB0, 64, 127), (0x90, 18, 127)):
            with self.subTest(data=data), self.assertRaises(AssertionError):
                assert_quiet([record(data)])

    def test_trace_errors_and_missing_records_fail(self):
        for records in ([], [record((0x80, 60, 0), error="send failed")],
                        [record((0x80, 60, 0), 1), record((0x80, 60, 0), 3)]):
            with self.subTest(records=records), self.assertRaises(AssertionError):
                assert_trace(records)

    def test_pedal_wrong_channel_value_and_duplicates_fail(self):
        for data in ([(0xB1, 64, 127)], [(0xB0, 64, 80)], [(0xB0, 64, 127)] * 2):
            with self.subTest(data=data), self.assertRaises(AssertionError):
                assert_pedals([record(item) for item in data], [(1, 64, 127)])


class FixtureTest(unittest.TestCase):
    def test_smf_headers_track_length_duration_and_note_counts(self):
        # Independent minimal SMF reader checks generated transport bytes, not the generator's event list.
        for fixture in FIXTURES.values():
            with self.subTest(fixture=fixture.name):
                data = fixture.smf()
                self.assertEqual(struct.unpack(">4sIHHH", data[:14]), (b"MThd", 6, 0, 1, 1000))
                magic, length = struct.unpack(">4sI", data[14:22])
                self.assertEqual((magic, length), (b"MTrk", len(data) - 22))
                cursor, at, note_count, finished = 22, 0, 0, False
                while cursor < len(data):
                    delta = 0
                    while True:
                        byte = data[cursor]
                        cursor += 1
                        delta = (delta << 7) | (byte & 127)
                        if byte < 128:
                            break
                    at += delta
                    status = data[cursor]
                    cursor += 1
                    if status == 0xFF:
                        meta, size = data[cursor:cursor + 2]
                        cursor += 2 + size
                        finished = meta == 0x2F
                    else:
                        if status & 0xF0 == 0x90 and data[cursor + 1]:
                            note_count += 1
                        cursor += 1 if status & 0xF0 in (0xC0, 0xD0) else 2
                self.assertEqual(at, fixture.duration_ms)
                self.assertEqual(note_count, len(fixture.notes))
                self.assertTrue(finished)

    def test_solo_regressions_have_different_pedal_source_channels(self):
        self.assertEqual(CASE_BY_NAME["solo-rerouted-piano"].fixture, SOURCE_PEDAL)
        self.assertEqual(CASE_BY_NAME["solo-pedal-only-companion"].fixture, BASIC)
        self.assertTrue(any(data[0] == 0xB1 and data[1] == 64 for _, data in SOURCE_PEDAL.messages if len(data) == 3))

    def test_dense_passage_contains_48_overlapping_notes(self):
        self.assertEqual(len(DENSE.notes), 48)
        self.assertLess(DENSE.notes[1].at_ms, DENSE.notes[0].end_ms)

    def test_all_static_expectations_have_source_timing(self):
        for case in CASES:
            if case.kind in ("static", "tempo", "roll", "fan-in"):
                with self.subTest(case=case.name):
                    self.assertEqual(len(expected_timing(case)), len(case.expected_notes))

    def test_midi_delta_boundaries(self):
        self.assertEqual(variable_length(127), b"\x7f")
        self.assertEqual(variable_length(128), b"\x81\x00")
        with self.assertRaises(ValueError):
            variable_length(-1)


class FakeBridge:
    serial = "OFFLINE-FAKE"

    def __init__(self):
        self.calls = []
        self.pending = []

    def command(self, command_name, **fields):
        self.calls.append(command_name)
        if command_name == "load":
            return {"itemId": "fixture-id"}
        if command_name == "status":
            return {"connected": True, "sessionActive": False, "mode": "Idle",
                    "traceNextSequence": 1, "traceDropped": 0, "deviceName": "Fake"}
        if command_name == "trace":
            records, self.pending = self.pending, []
            return {"records": records, "nextSequence": records[-1]["sequence"] + 1 if records else fields.get("since", 0),
                    "dropped": 0, "oldestSequence": 1}
        if command_name == "panic":
            self.pending = [record((0x80, 60, 0), 2), record((0xB0, 64, 0), 3)]
        return {}

    def begin(self):
        self.calls.append("begin")
        return {"token": "secret-token", "leaseSeconds": 30}

    def end(self):
        self.calls.append("end")
        return {}


class LifecycleTest(unittest.TestCase):
    def test_fixture_load_transports_filename_and_caches_item(self):
        fake = FakeBridge()
        session = Session(fake, 20)
        self.assertEqual(session.fixture(BASIC), "fixture-id")
        self.assertEqual(session.fixture(BASIC), "fixture-id")
        self.assertEqual(fake.calls, ["load"])
        self.assertEqual(session.commands[0]["name"], "routing.mid")
        self.assertNotIn("midiBase64", session.commands[0])

    def test_list_never_constructs_adb_bridge(self):
        with patch("hardware_test.runner.AdbBridge") as bridge, contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(main(["list"]), 0)
            bridge.assert_not_called()

    def test_status_does_not_begin_or_play(self):
        fake = FakeBridge()
        with patch("hardware_test.runner.AdbBridge", return_value=fake), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(main(["status"]), 0)
        self.assertEqual(fake.calls, ["status"])

    def run_fake(self, directory, execute):
        args = argparse.Namespace(adb="adb", serial=None, timeout=20, output=directory, package="com.example.test",
                                  install_apk=None, connect_address=None, capture_port=None, capture_drain=1,
                                  case=["baseline"], repeat=1, cycles=3)
        fake = FakeBridge()
        with patch("hardware_test.runner.AdbBridge", return_value=fake), \
                patch("hardware_test.runner.execute_case", side_effect=execute), \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            code = run(args)
        return fake, code, json.loads((Path(directory) / "report.json").read_text())

    def test_internal_error_writes_partial_trace_failure_and_restores_session(self):
        def fail(session, _case):
            session.records = [record((0x90, 60, 40))]
            session.cursor = 2
            raise TypeError("unexpected internal failure")
        with tempfile.TemporaryDirectory() as directory:
            fake, code, report = self.run_fake(directory, fail)
            self.assertEqual(code, 1)
            self.assertEqual(report["cases"][0]["outcome"], "failed")
            self.assertIn("stop", fake.calls)
            self.assertIn("panic", fake.calls)
            self.assertEqual(fake.calls[-1], "end")
            evidence = json.loads((Path(directory) / "baseline.json").read_text())
            self.assertEqual(evidence["records"][0]["data"], [0x90, 60, 40])
            self.assertNotIn("secret-token", json.dumps(report))
            self.assertEqual(len(ET.parse(Path(directory) / "report.xml").findall(".//failure")), 1)

    def test_successful_case_writes_reports_and_restores_session(self):
        def success(session, _case):
            session.records = [record((0x80, 60, 0))]
            session.cursor = 2
        with tempfile.TemporaryDirectory() as directory:
            fake, code, report = self.run_fake(directory, success)
            self.assertEqual(code, 0)
            self.assertEqual(report["cases"][0]["outcome"], "passed")
            self.assertEqual(fake.calls[-1], "end")

    def test_send_failure_during_final_cleanup_cannot_pass(self):
        def success(session, _case):
            session.records = [record((0x80, 60, 0), error="cleanup send failed")]
            session.cursor = 2
        with tempfile.TemporaryDirectory() as directory:
            _, code, report = self.run_fake(directory, success)
            self.assertEqual(code, 1)
            self.assertEqual(report["cases"][0]["outcome"], "failed")

    def test_consumed_ring_evictions_are_allowed_but_unread_evictions_fail(self):
        class Ring(FakeBridge):
            def command(self, name, **fields):
                return {"records": [], "nextSequence": 500, "oldestSequence": 200, "dropped": 199}
        session = Session(Ring(), 20)
        session.cursor = 500
        session.drain()
        session.cursor = 100
        with self.assertRaisesRegex(AssertionError, "evicted"):
            session.drain()


if __name__ == "__main__":
    unittest.main()
