"""Pedal timing oracle regressions; synthetic traces only, without ADB or MIDI ports."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from hardware_test.checks import assert_positive_pedal_timing


ORIGIN_NS = 2_000_000_000
BINARY = [(1, 64, 127, 1200)]
CONTINUOUS = [(1, 64, 20, 600), (1, 64, 63, 900),
              (1, 64, 64, 1200), (1, 64, 90, 1500)]


def update(value, at_ms, tempo=100, channel=1, controller=64):
    return {"data": [0xB0 | (channel - 1), controller, value],
            "timestampNs": ORIGIN_NS + at_ms * 1_000_000 * 100 / tempo}


class PositivePedalTimingTest(unittest.TestCase):
    def test_binary_threshold_crossing_has_correct_time(self):
        assert_positive_pedal_timing([update(127, 1200), update(0, 2000)], BINARY, ORIGIN_NS)

    def test_below_threshold_engagement_cannot_hide_behind_deduplication(self):
        # Both wrong thresholds still emit one 127 and the correct final release.
        for premature_ms in (600, 900):
            with self.subTest(at_ms=premature_ms), self.assertRaisesRegex(AssertionError, "timing differs"):
                assert_positive_pedal_timing([update(127, premature_ms), update(0, 2000)], BINARY, ORIGIN_NS)

    def test_above_threshold_delay_fails(self):
        with self.assertRaisesRegex(AssertionError, "timing differs"):
            assert_positive_pedal_timing([update(127, 1500)], BINARY, ORIGIN_NS)

    def test_continuous_values_keep_their_individual_times(self):
        records = [update(value, at_ms) for _, _, value, at_ms in CONTINUOUS]
        assert_positive_pedal_timing(records + [update(0, 2000)], CONTINUOUS, ORIGIN_NS)

    def test_correct_continuous_values_sent_together_fail(self):
        records = [update(value, 600) for _, _, value, _ in CONTINUOUS]
        with self.assertRaisesRegex(AssertionError, "timing differs"):
            assert_positive_pedal_timing(records, CONTINUOUS, ORIGIN_NS)

    def test_wrong_value_channel_or_extra_update_fails(self):
        for records in ([update(90, 1200)], [update(127, 1200, channel=2)],
                        [update(127, 1200), update(127, 1300)], []):
            with self.subTest(records=records), self.assertRaises(AssertionError):
                assert_positive_pedal_timing(records, BINARY, ORIGIN_NS)

    def test_tempo_scales_declared_source_times(self):
        for tempo in (50, 150):
            with self.subTest(tempo=tempo):
                records = [update(value, at_ms, tempo) for _, _, value, at_ms in CONTINUOUS]
                assert_positive_pedal_timing(records, CONTINUOUS, ORIGIN_NS, tempo)


if __name__ == "__main__":
    unittest.main()
