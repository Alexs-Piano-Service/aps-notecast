"""Regression tests for operation-specific assertions before recovery/seek can hide failures."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from hardware_test.cases import CASE_BY_NAME
from hardware_test.checks import (assert_effective_controller, assert_held_note_preserved,
                                  assert_program_override_stable, assert_quiet)
from hardware_test.runner import connect_device, run_live, same_midi_address


def record(data, sequence=1, at_ms=0):
    return {"data": list(data), "sequence": sequence, "timestampNs": at_ms * 1_000_000,
            "timeNs": at_ms * 1_000_000, "error": None}


class LiveSession:
    cycles = 1

    def __init__(self, behavior="normal"):
        self.behavior = behavior
        self.records = []
        self.mode = "Idle"
        self.panics = 0
        self.seeks = 0
        self.volume = 100

    def append(self, data, at_ms=1100):
        self.records.append(record(data, len(self.records) + 1, at_ms))

    def fixture(self, _fixture):
        return "fixture-id"

    def play(self, _ids):
        self.mode = "Playing"
        self.append((0x90, 60, 40), 600)
        self.append((0xB0, 64, 127), 700)

    def cleanup(self):
        self.append((0x80, 60, 0))
        for channel in range(16):
            for controller in (64, 66, 67, 69, 120, 121, 123):
                self.append((0xB0 | channel, controller, 0))

    def command(self, command_name, **_fields):
        if command_name == "stop":
            self.mode = "Idle"
            if self.behavior != "stop-without-cleanup":
                self.cleanup()
        elif command_name == "panic":
            self.panics += 1
            self.cleanup()
        elif command_name == "seek":
            self.seeks += 1
            self.cleanup()

    def settings(self, settings, volume=None):
        if volume is not None:
            self.volume = volume
            if self.behavior == "volume-releases-note":
                self.append((0x80, 60, 0))
        if "songInstrumentOverrides" in settings:
            self.append((0x80, 60, 0))
            if self.behavior != "instrument-deferred-until-seek":
                self.append((0xC0, 73))

    def wait(self, predicate, description, timeout=None):
        status = {"mode": self.mode, "progressUs": 1_100_000}
        if not predicate(status):
            raise AssertionError(description)
        return status

    def drain(self):
        pass

    def observe(self, _seconds):
        return [{"mode": self.mode, "progressUs": 0}]

    def finish(self):
        velocity = (24, 28) if self.volume == 50 else (48, 56)
        self.append((0x90, 64, velocity[0]), 301000)
        self.append((0x80, 64, 0), 301500)
        self.append((0x90, 67, velocity[1]), 302500)
        self.append((0x80, 67, 0), 303100)
        self.append((0xB0, 64, 0), 303500)
        self.mode = "Idle"


class LiveOperationTest(unittest.TestCase):
    def test_idle_without_stop_cleanup_fails_before_working_panic_can_mask_it(self):
        session = LiveSession("stop-without-cleanup")
        with self.assertRaisesRegex(AssertionError, "Unreleased notes"):
            run_live(session, CASE_BY_NAME["stop-repeated"])
        self.assertEqual(session.panics, 0)
        session.command("panic")
        assert_quiet(session.records)  # The separately working recovery could otherwise hide broken Stop.

    def test_correct_stop_and_independent_panic_both_pass(self):
        session = LiveSession()
        run_live(session, CASE_BY_NAME["stop-repeated"])
        self.assertEqual(session.panics, 1)

    def test_volume_release_fails_before_seek_cleanup(self):
        session = LiveSession("volume-releases-note")
        with self.assertRaisesRegex(AssertionError, "released held note"):
            run_live(session, CASE_BY_NAME["live-volume"])
        self.assertEqual(session.seeks, 0)

    def test_volume_can_change_without_releasing_held_note(self):
        session = LiveSession()
        run_live(session, CASE_BY_NAME["live-volume"])
        self.assertEqual(session.seeks, 1)

    def test_instrument_deferred_until_seek_fails(self):
        session = LiveSession("instrument-deferred-until-seek")
        with self.assertRaisesRegex(AssertionError, "program before seek"):
            run_live(session, CASE_BY_NAME["live-instrument"])
        self.assertEqual(session.seeks, 0)

    def test_immediate_instrument_change_cleans_old_note_and_keeps_future_notes(self):
        session = LiveSession()
        run_live(session, CASE_BY_NAME["live-instrument"])
        self.assertEqual(session.seeks, 1)


class ControllerOracleTest(unittest.TestCase):
    def test_later_cc7_overwrite_before_note_on_fails(self):
        good = [record((0xB0, 7, 63)), record((0x90, 60, 40))]
        assert_effective_controller(good, 7, {1: 63})
        bad = [good[0], record((0xB0, 7, 100)), good[1]]
        with self.assertRaisesRegex(AssertionError, "CC7 at note-on"):
            assert_effective_controller(bad, 7, {1: 63})

    def test_correct_override_followed_by_conflicting_program_fails(self):
        records = [record((0xC0, 40)), record((0xC0, 73)), record((0xC0, 73))]
        assert_program_override_stable(records, 1, 73)
        with self.assertRaisesRegex(AssertionError, "replaced"):
            assert_program_override_stable(records + [record((0xC0, 40))], 1, 73)

    def test_all_sound_or_notes_off_and_zero_velocity_release_are_detected(self):
        for data in ((0xB0, 120, 0), (0xB0, 123, 0), (0x90, 60, 0)):
            with self.subTest(data=data), self.assertRaisesRegex(AssertionError, "released held note"):
                assert_held_note_preserved([record(data)], 1, 60)


class ConnectionIdentityTest(unittest.TestCase):
    def test_bluetooth_prefix_is_canonicalized_in_either_direction(self):
        self.assertTrue(same_midi_address("midi-bt:AA:BB:CC:DD:EE:FF", "aa:bb:cc:dd:ee:ff"))
        self.assertTrue(same_midi_address("AA:BB:CC:DD:EE:FF", "midi-bt:AA:BB:CC:DD:EE:FF"))
        self.assertFalse(same_midi_address("midi-bt:AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:00"))

    def test_usb_identity_stays_exact(self):
        self.assertTrue(same_midi_address("midi:28", "midi:28"))
        self.assertFalse(same_midi_address("midi:28", "28"))
        self.assertFalse(same_midi_address("midi:28", "midi:028"))
        self.assertFalse(same_midi_address("midi:28", "midi:29"))
        self.assertFalse(same_midi_address("midi:28", None))

    def test_connect_accepts_android_plain_mac_response(self):
        class Bridge:
            def command(self, _command_name, **_fields):
                return {"connected": True, "address": "AA:BB:CC:DD:EE:FF"}
        self.assertTrue(connect_device(Bridge(), "midi-bt:AA:BB:CC:DD:EE:FF", 1)["connected"])


if __name__ == "__main__":
    unittest.main()
