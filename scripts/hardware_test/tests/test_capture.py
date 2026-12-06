"""ALSA parser and receive-comparison tests, with no ALSA device or MIDI traffic."""
import sys
from pathlib import Path
import unittest
from unittest.mock import patch
import argparse
import contextlib
import io
import json
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from hardware_test.capture import CaptureError, compare_channel_messages, normalize_message, parse_line, received_note_timing
from hardware_test.runner import run


class AlsaParserTest(unittest.TestCase):
    def test_common_legacy_raw_channel_events(self):
        examples = {
            "Note on                 0, note 60, velocity 40": [0x90, 60, 40],
            "Note off               15, note 60": [0x8F, 60, 0],
            "Note off                1, note 60, velocity 23": [0x81, 60, 23],
            "Control change          2, controller 64, value 127": [0xB2, 64, 127],
            "Program change          3, program 73": [0xC3, 73],
            "Polyphonic aftertouch   4, note 60, value 9": [0xA4, 60, 9],
            "Channel aftertouch      5, value 12": [0xD5, 12],
            "Pitch bend              6, value -8192": [0xE6, 0, 0],
            "Pitch bend              6, value 0": [0xE6, 0, 64],
            "Pitch bend              6, value 8191": [0xE6, 127, 127],
        }
        for body, expected in examples.items():
            with self.subTest(body=body):
                parsed = parse_line(" 28:2   " + body + "\n", 123456)
                self.assertEqual(parsed["data"], expected)
                self.assertIsNone(parsed["error"])
                self.assertEqual(parsed["source"], "28:2")
                self.assertEqual(parsed["hostReadMonotonicNs"], 123456)

    def test_realtime_is_explicitly_excluded_but_raw_is_retained(self):
        for body in ("Clock", "Active Sensing", "Start", "System exclusive           F0 7E 7F 09 01 F7"):
            parsed = parse_line("28:2 " + body)
            self.assertIn("system/realtime", parsed["excluded"])
            self.assertIn(body, parsed["raw"])
            self.assertIsNone(parsed["data"])

    def test_unknown_or_malformed_channel_events_fail_instead_of_disappearing(self):
        for body in ("Control change 0, controller 7, value 999", "Note on 16, note 60, velocity 40",
                     "Note on 0, note 60, velocity 42.5%", "Non-reg. parameter 0, parameter 3, value 9"):
            self.assertIsNotNone(parse_line("28:2 " + body)["error"])

    def test_only_zero_velocity_note_on_is_normalized(self):
        self.assertEqual(normalize_message([0x92, 60, 0]), (0x82, 60, 0))
        self.assertEqual(normalize_message([0x82, 60, 9]), (0x82, 60, 9))


class ReceiveComparisonTest(unittest.TestCase):
    def test_relative_note_timing_ignores_clock_offset_and_cleanup_bursts(self):
        sent = [{"data": [0x90, 60, 40], "timestampNs": 1_000_000_000},
                {"data": [0x90, 64, 40], "timestampNs": 1_500_000_000},
                {"data": [0xB0, 123, 0], "timestampNs": 2_000_000_000}]
        received = [parse_line("28:2 Note on 0, note 60, velocity 40", 99_000_000_000),
                    parse_line("28:2 Note on 0, note 64, velocity 40", 99_500_000_000),
                    parse_line("28:2 Control change 0, controller 123, value 0", 102_000_000_000)]
        self.assertEqual(received_note_timing(sent, received)["maxAbsoluteDeviationMs"], 0)
        received[1]["hostReadMonotonicNs"] += 300_000_000
        self.assertEqual(received_note_timing(sent, received)["maxAbsoluteDeviationMs"], 300)

    def test_insufficient_probes_are_not_a_timing_pass(self):
        sent = [{"data": [0x80, 60, 0]}]
        received = [parse_line("28:2 Note off 0, note 60")]
        self.assertEqual(received_note_timing(sent, received)["status"], "insufficient_notes")
        with self.assertRaises(CaptureError):
            received_note_timing(sent, [])

    def test_equivalent_note_off_matches_original_data_is_preserved(self):
        received = [parse_line("28:2 Note on 0, note 60, velocity 40"),
                    parse_line("28:2 Note on 0, note 60, velocity 0"), parse_line("28:2 Active Sensing")]
        result = compare_channel_messages([{"data": [0x90, 60, 40]}, {"data": [0x80, 60, 0]}], received)
        self.assertEqual(result["matchedChannelMessages"], 2)
        self.assertEqual(result["excludedReceivedRecords"], 1)
        self.assertEqual(received[1]["data"], [0x90, 60, 0])

    def test_lost_extra_reordered_or_changed_messages_fail(self):
        sent = [{"data": [0x90, 60, 40]}, {"data": [0x80, 60, 0]}]
        onset, release = parse_line("28:2 Note on 0, note 60, velocity 40"), parse_line("28:2 Note off 0, note 60")
        for received in ([onset], [onset, release, release], [release, onset],
                         [parse_line("28:2 Note on 1, note 60, velocity 40"), release]):
            with self.subTest(received=received), self.assertRaises(CaptureError):
                compare_channel_messages(sent, received)


class CaptureIntegrationTest(unittest.TestCase):
    def test_case_receipt_artifacts_and_session_cleanup(self):
        from test_hardware_suite import FakeBridge, record

        class FakeCapture:
            closed = False

            def start(self):
                pass

            def wait_quiet(self, _seconds):
                pass

            def mark(self):
                return 0

            def snapshot(self, _start=0):
                return [parse_line("28:2 Note off 0, note 60"), parse_line("28:2 Note off 0, note 60"),
                        parse_line("28:2 Control change 0, controller 64, value 0")]

            def close(self):
                self.closed = True

        def execute(session, _case):
            session.capture_mark = 0
            session.records = [record((0x80, 60, 0))]
            session.cursor = 2

        capture = FakeCapture()
        with tempfile.TemporaryDirectory() as directory:
            args = argparse.Namespace(adb="adb", serial=None, timeout=20, output=directory,
                                      package="com.example.test", install_apk=None, connect_address=None,
                                      capture_port="28:2", capture_drain=1, case=["stop-repeated"], repeat=1, cycles=3)
            with patch("hardware_test.runner.AdbBridge", return_value=FakeBridge()), \
                    patch("hardware_test.runner.AlsaCapture", return_value=capture), \
                    patch("hardware_test.runner.execute_case", side_effect=execute), \
                    contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(run(args), 0)
            report = json.loads((Path(directory) / "report.json").read_text())
            self.assertEqual(report["cases"][0]["receipt"]["matchedChannelMessages"], 3)
            self.assertTrue((Path(directory) / "stop-repeated.received.json").exists())
            self.assertTrue((Path(directory) / "stop-repeated.alsa.log").exists())
            self.assertTrue((Path(directory) / "capture-session.alsa.log").exists())
            self.assertTrue(capture.closed)

    def test_unknown_received_event_and_failed_send_cannot_pass(self):
        for sent, received in (([{"data": [0x80, 60, 0]}], [parse_line("28:2 Event type 999")]),
                               ([{"data": [0x80, 60, 0], "error": "failed"}], [])):
            with self.assertRaises(CaptureError):
                compare_channel_messages(sent, received)


if __name__ == "__main__":
    unittest.main()
