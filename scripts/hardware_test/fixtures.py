"""Small, deterministic SMFs and their independently declared source notes."""
from __future__ import annotations

from dataclasses import dataclass
import struct


@dataclass(frozen=True)
class Note:
    at_ms: int
    end_ms: int
    channel: int
    pitch: int
    velocity: int


@dataclass(frozen=True)
class Fixture:
    name: str
    duration_ms: int
    notes: tuple[Note, ...]
    messages: tuple[tuple[int, tuple[int, ...]], ...] = ()

    def smf(self) -> bytes:
        events = [(0, bytes.fromhex("ff51030f4240"))]  # 1,000,000 us / quarter; 1 tick = 1 ms.
        events.extend((at, bytes(data)) for at, data in self.messages)
        for note in self.notes:
            events.extend(((note.at_ms, bytes((0x90 | (note.channel - 1), note.pitch, note.velocity))),
                           (note.end_ms, bytes((0x80 | (note.channel - 1), note.pitch, 0)))))
        events.append((self.duration_ms, bytes.fromhex("ff2f00")))
        track = bytearray()
        previous = 0
        for at, data in sorted(events, key=lambda item: item[0]):
            track.extend(variable_length(at - previous))
            track.extend(data)
            previous = at
        return struct.pack(">4sIHHH", b"MThd", 6, 0, 1, 1000) + struct.pack(">4sI", b"MTrk", len(track)) + track


def variable_length(value: int) -> bytes:
    if not 0 <= value <= 0x0FFFFFFF:
        raise ValueError("Invalid MIDI delta time")
    result = [value & 127]
    while value > 127:
        value >>= 7
        result.insert(0, 128 | (value & 127))
    return bytes(result)


def cc(channel: int, controller: int, value: int) -> tuple[int, ...]:
    return (0xB0 | (channel - 1), controller, value)


BASIC = Fixture("routing", 2600, (
    Note(600, 850, 1, 60, 40), Note(1050, 1300, 2, 64, 48),
    Note(1500, 1750, 4, 67, 56), Note(1950, 2200, 10, 36, 48)),
    ((0, (0xC0, 0)), (0, (0xC1, 40)), (0, (0xC3, 40)), (0, (0xC9, 0))) + tuple(
        event for index, controller in enumerate((64, 66, 67, 69))
        for event in ((700 + index * 30, cc(3, controller, 80)),
                      (2250 + index * 30, cc(3, controller, 0)))))

SOURCE_PEDAL = Fixture("source-2-pedal", BASIC.duration_ms, BASIC.notes, tuple(
    (at, ((0xB1,) + data[1:]) if data[0] == 0xB2 else data) for at, data in BASIC.messages))

PEDAL_LEVELS = Fixture("pedal-levels", 2500, (Note(500, 700, 1, 60, 40),), tuple(
    (at, cc(3, 64, value)) for at, value in ((600, 20), (900, 63), (1200, 64), (1500, 90), (2000, 0))))

FAN_IN = Fixture("pedal-fan-in", 2700, (Note(500, 2100, 1, 60, 40),), (
    (600, cc(2, 64, 100)), (900, cc(3, 64, 80)),
    (1400, cc(2, 64, 0)), (2000, cc(3, 64, 0))))

OVERLAP = Fixture("same-pitch-overlap", 2600, (
    Note(600, 1600, 1, 60, 40), Note(900, 2100, 2, 60, 48)))

LIVE = Fixture("live-routing", 8200, (
    Note(600, 4200, 2, 60, 40), Note(5000, 5500, 2, 64, 48),
    Note(6500, 7100, 2, 67, 56)),
    ((0, (0xC1, 40)), (700, cc(3, 64, 100)), (7500, cc(3, 64, 0))))

# The runner seeks beyond this held note after its pause/resume cycles. A long
# source-time window keeps slow ADB roundtrips away from the future-note checks.
PAUSE = Fixture("pause-resume-held", 304200, (
    Note(600, 300000, 2, 60, 40), Note(301000, 301500, 2, 64, 48),
    Note(302500, 303100, 2, 67, 56)),
    ((0, (0xC1, 40)), (700, cc(3, 64, 100)), (303500, cc(3, 64, 0))))

PLAYLIST_A = Fixture("playlist-a", 1300, (Note(500, 750, 1, 60, 40),))
PLAYLIST_B = Fixture("playlist-b", 1300, (Note(500, 750, 1, 64, 40),))

DENSE = Fixture("dense-passage", 5000, tuple(
    Note(600 + index * 75, 880 + index * 75, (1, 2, 4, 10)[index % 4],
         48 + index % 12, 40 + index % 9) for index in range(48)))

INSTRUMENT = Fixture("instrument-override", 2400, (
    Note(600, 900, 4, 67, 40), Note(1500, 1800, 4, 69, 48)),
    ((0, (0xC3, 40)), (1200, (0xC3, 41))))

# Below DIN MIDI bandwidth, but sustained across many BLE connection intervals.
# Unique velocities/pitches expose dropped, reordered or duplicated messages.
STRESS = Fixture("sustained-dense", 31000, tuple(
    Note(1000 + index * 25, 1200 + index * 25, (1, 2, 4, 10)[index % 4],
         36 + index % 48, 32 + index % 64) for index in range(1152)))

EXPRESSIVE = Fixture("expressive-messages", 3200, (
    Note(800, 2400, 4, 67, 48),), (
    (0, (0xC3, 40)), (1000, (0xE3, 0, 0)), (1200, (0xE3, 127, 127)),
    (1400, (0xE3, 0, 64)), (1600, (0xD3, 57)), (1800, (0xA3, 67, 83)),
    (2000, cc(4, 11, 91)), (2200, cc(4, 1, 23))))

# Stop while all voices remain held; exercises cleanup of genuine polyphony.
CHORD = Fixture("polyphonic-held", 301000, tuple(
    Note(600, 300000, channel, 48 + note, 40 + note)
    for channel in range(1, 17) for note in range(8)))

FIXTURES = {fixture.name: fixture for fixture in
            (BASIC, SOURCE_PEDAL, PEDAL_LEVELS, FAN_IN, OVERLAP, LIVE, PAUSE, PLAYLIST_A, PLAYLIST_B, DENSE, INSTRUMENT,
             STRESS, EXPRESSIVE, CHORD)}
