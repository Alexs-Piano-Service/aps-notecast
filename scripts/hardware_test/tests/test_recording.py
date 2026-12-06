"""Independent recording oracle and failure cleanup tests; no hardware access."""
import base64
import contextlib
import io
import json
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from hardware_test.capture import CaptureError
from hardware_test.fixtures import BASIC, EXPRESSIVE, variable_length
from hardware_test.recording import fixture_events, play_input, read_smf, run_record, validate_recording
from hardware_test.runner import parser


class RecordingOracleTest(unittest.TestCase):
    def snapshot(self, fixture=BASIC):
        events = fixture_events(fixture)
        # BASIC/EXPRESSIVE start with a program change at zero, as auto-trim does.
        return {"events": events, "midiBase64": base64.b64encode(fixture.smf()).decode()}

    def test_fixture_channel_events_and_export_agree(self):
        for fixture in (BASIC, EXPRESSIVE):
            result = validate_recording(fixture, self.snapshot(fixture))
            self.assertEqual(result["maxRelativeEventDeviationMs"], 0)
            self.assertEqual(result["matchedChannelMessages"], len(fixture_events(fixture)))

    def test_missing_duplicate_wrong_channel_and_reordered_events_fail(self):
        for transform in (lambda events: events[:-1], lambda events: events + events[-1:],
                          lambda events: list(reversed(events))):
            snapshot = self.snapshot()
            snapshot["events"] = transform(snapshot["events"])
            with self.assertRaises(CaptureError):
                validate_recording(BASIC, snapshot)
        snapshot = self.snapshot()
        snapshot["events"][0]["data"][0] = 0xC5
        with self.assertRaises(CaptureError):
            validate_recording(BASIC, snapshot)

    def test_timing_stall_fails_even_when_all_bytes_arrive(self):
        snapshot = self.snapshot()
        for event in snapshot["events"][4:]:
            event["timeUs"] += 300000
        with self.assertRaisesRegex(AssertionError, "timing differs"):
            validate_recording(BASIC, snapshot)

    def test_export_loss_fails_even_when_raw_capture_is_complete(self):
        snapshot = self.snapshot()
        snapshot["midiBase64"] = base64.b64encode(EXPRESSIVE.smf()).decode()
        with self.assertRaises(CaptureError):
            validate_recording(BASIC, snapshot)

    def test_auto_trim_and_monotonicity_are_required(self):
        snapshot = self.snapshot()
        snapshot["events"][0]["timeUs"] = 100
        with self.assertRaisesRegex(AssertionError, "Auto-trim"):
            validate_recording(BASIC, snapshot)
        snapshot = self.snapshot()
        snapshot["events"][-1]["timeUs"] = 0
        with self.assertRaisesRegex(AssertionError, "backwards"):
            validate_recording(BASIC, snapshot)

    def test_parser_handles_running_status_tempo_and_multibyte_delta(self):
        track = (bytes.fromhex("00ff510307a12000903c40") + variable_length(480)
                 + bytes.fromhex("3c0000e0004000ff2f00"))
        data = struct.pack(">4sIHHH4sI", b"MThd", 6, 0, 1, 480, b"MTrk", len(track)) + track
        self.assertEqual(read_smf(data), [{"timeUs": 0, "data": [0x90, 60, 64]},
                                        {"timeUs": 500000, "data": [0x90, 60, 0]},
                                        {"timeUs": 500000, "data": [0xE0, 0, 64]}])

    def test_parser_rejects_truncated_missing_end_and_invalid_vlq(self):
        valid = BASIC.smf()
        for invalid in (b"", valid[:-1], valid + b"\0", valid[:22] + b"\x80" * (len(valid) - 22)):
            with self.subTest(size=len(invalid)), self.assertRaises(AssertionError):
                read_smf(invalid)
        track = bytes.fromhex("00903c40")
        missing_end = struct.pack(">4sIHHH4sI", b"MThd", 6, 0, 1, 480, b"MTrk", len(track)) + track
        with self.assertRaisesRegex(AssertionError, "end of track"):
            read_smf(missing_end)


class RecordingCleanupTest(unittest.TestCase):
    def test_disconnect_and_sender_timeout_terminate_and_reap_sender(self):
        for connected in (False, True):
            process = Mock()
            process.poll.return_value = None
            bridge = Mock()
            bridge.command.return_value = {"connected": connected, "recording": {"active": True}}
            with patch("hardware_test.recording.subprocess.Popen", return_value=process), \
                    patch("hardware_test.recording.time.monotonic", side_effect=[0, 99]):
                with self.assertRaisesRegex(AssertionError, "disconnected|timed out"):
                    play_input(bridge, "aplaymidi", "28:2", Path("test.mid"), 1, 2)
            process.terminate.assert_called_once()
            process.wait.assert_called_once_with(timeout=2)
            process.stderr.close.assert_called_once()

    def test_sender_error_interrupt_and_failed_cancel_always_end_session(self):
        for error in (RuntimeError("Invalid ALSA port"), KeyboardInterrupt("stop")):
            for cancel_fails in (False, True):
                commands = []
                class Bridge:
                    serial = "offline"
                    def __init__(self, *args, **kwargs): pass
                    def begin(self): commands.append("begin")
                    def end(self): commands.append("end"); return {}
                    def command(self, name, **kwargs):
                        commands.append(name)
                        if name == "record-cancel" and cancel_fails:
                            raise RuntimeError("cancel unavailable")
                        return {}
                with tempfile.TemporaryDirectory() as directory, patch("hardware_test.recording.AdbBridge", Bridge), \
                        patch("hardware_test.recording.shutil.which", return_value="aplaymidi"), \
                        patch("hardware_test.recording.play_input", side_effect=error), \
                        contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    args = parser().parse_args(["record", "--send-port", "28:2", "--case", BASIC.name, "--output", directory])
                    self.assertEqual(run_record(args), 1)
                    self.assertEqual(commands[-1], "end")
                    self.assertIn("record-cancel", commands)
                    self.assertEqual(json.loads((Path(directory) / "report.json").read_text())["cases"][0]["outcome"], "failed")


if __name__ == "__main__":
    unittest.main()
