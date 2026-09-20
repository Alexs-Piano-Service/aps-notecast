"""Assertions on completed Android MIDI sends; these do not prove hardware receipt."""
from __future__ import annotations

from collections import Counter
from collections import defaultdict, deque


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def note_ons(records: list[dict], include_roll: bool = False) -> list[tuple[int, int, int]]:
    result = []
    for record in records:
        data = record["data"]
        if len(data) == 3 and data[0] & 0xF0 == 0x90 and data[2] > 0:
            if include_roll or data[1] != 18:
                result.append(((data[0] & 15) + 1, data[1], data[2]))
    return result


def assert_trace(records: list[dict]) -> None:
    require(bool(records), "No MIDI output was captured")
    previous = None
    for record in records:
        require(not record.get("error"), f"MIDI send failed: {record.get('error')}")
        data = record.get("data", [])
        require(bool(data) and all(type(value) is int and 0 <= value <= 255 for value in data),
                f"Invalid MIDI bytes: {data}")
        if previous is not None:
            require(record["sequence"] == previous + 1,
                    f"Missing or reordered trace records after sequence {previous}")
        previous = record["sequence"]


def assert_notes(records: list[dict], expected: list[tuple[int, int, int]]) -> None:
    actual = note_ons(records)
    require(actual == expected, f"Note-on sequence differs. Expected {expected}; received {actual}")
    offs = Counter()
    for record in records:
        data = record["data"]
        if len(data) == 3 and (data[0] & 0xF0 == 0x80 or (data[0] & 0xF0 == 0x90 and data[2] == 0)):
            offs[((data[0] & 15) + 1, data[1])] += 1
    for key, count in Counter((channel, pitch) for channel, pitch, _ in expected).items():
        require(offs[key] >= count, f"Missing individual note-offs for {key}: {offs[key]} < {count}")


def assert_quiet(records: list[dict]) -> None:
    active = Counter()
    pedals = {}
    for record in records:
        data = record["data"]
        if len(data) != 3:
            continue
        kind, channel = data[0] & 0xF0, (data[0] & 15) + 1
        if kind == 0x90 and data[2]:
            active[(channel, data[1])] += 1
        elif kind == 0x80 or kind == 0x90:
            active[(channel, data[1])] = max(0, active[(channel, data[1])] - 1)
        elif kind == 0xB0:
            if data[1] in (64, 66, 67, 69):
                pedals[(channel, data[1])] = data[2]
            if data[1] in (120, 123):
                for key in list(active):
                    if key[0] == channel:
                        active[key] = 0
            if data[1] == 121:
                for key in list(pedals):
                    if key[0] == channel:
                        pedals[key] = 0
    require(not any(active.values()), f"Unreleased notes: {dict(active)}")
    require(not any(pedals.values()), f"Pedals left active: {pedals}")


def positive_pedals(records: list[dict]) -> list[tuple[int, int, int]]:
    return [((data[0] & 15) + 1, data[1], data[2]) for record in records
            if len(data := record["data"]) == 3 and data[0] & 0xF0 == 0xB0
            and data[1] in (64, 66, 67, 69) and data[2] > 0]


def assert_pedals(records: list[dict], expected: list[tuple[int, int, int]]) -> None:
    actual = positive_pedals(records)
    require(actual == expected, f"Positive pedal sequence differs. Expected {expected}; received {actual}")


def assert_contains(records: list[dict], data: tuple[int, ...]) -> None:
    require(any(tuple(record["data"]) == data for record in records), f"Missing MIDI message: {data}")


def assert_panic(records: list[dict]) -> None:
    for channel in range(16):
        for controller in (64, 66, 67, 69, 120, 121, 123):
            assert_contains(records, (0xB0 | channel, controller, 0))


def assert_pedal_hold(records: list[dict], minimum_ns: int) -> None:
    sustain = [record for record in records if len(record["data"]) == 3
               and record["data"][0] == 0xB0 and record["data"][1] == 64]
    onset = next((index for index, record in enumerate(sustain) if record["data"][2] > 0), None)
    require(onset is not None, "Sustain was never enabled")
    release = next((record for record in sustain[onset + 1:] if record["data"][2] == 0), None)
    require(release is not None, "Sustain was never released")
    elapsed = release["timestampNs"] - sustain[onset]["timestampNs"]
    require(elapsed >= minimum_ns, f"Sustain released prematurely after {elapsed / 1e6:.0f}ms")


def assert_note_timing(records: list[dict], expected: list[tuple[int, int, int, int]],
                       tempo: int = 100, tolerance_ms: int = 200) -> None:
    """Match each voice FIFO; end-of-song panic cannot conceal a missing source release."""
    if not expected:
        return
    pending = defaultdict(deque)
    actual = []
    for record in records:
        data = record["data"]
        if len(data) != 3 or data[1] == 18:
            continue
        kind, key = data[0] & 0xF0, ((data[0] & 15) + 1, data[1])
        if kind == 0x90 and data[2]:
            voice = [*key, record["timestampNs"], None]
            pending[key].append(voice)
            actual.append(voice)
        elif (kind == 0x80 or (kind == 0x90 and data[2] == 0)) and pending[key]:
            pending[key].popleft()[3] = record["timestampNs"]
    require(len(actual) == len(expected), "Cannot match note timing: note count differs")
    scale = 1_000_000 * 100 / tempo
    origin = actual[0][2] - expected[0][2] * scale
    for voice, declared in zip(actual, expected):
        require(tuple(voice[:2]) == declared[:2], "Cannot match note timing: note identity differs")
        for index, label in ((2, "on"), (3, "off")):
            require(voice[index] is not None, f"Missing source note-off for {declared[:2]}")
            error_ms = abs(voice[index] - (origin + declared[index] * scale)) / 1_000_000
            require(error_ms <= tolerance_ms,
                    f"Note {declared[:2]} {label} timing differs by {error_ms:.0f}ms (limit {tolerance_ms}ms)")


def assert_pedal_release_timing(records: list[dict], expected: list[tuple[int, int, int]],
                                 origin_ns: float, tempo: int = 100, tolerance_ms: int = 200) -> None:
    """Check the first release after pedal-on, before any final panic can hide a dropped event."""
    for channel, controller, at_ms in expected:
        events = [record for record in records if len(record["data"]) == 3
                  and record["data"][:2] == [0xB0 | (channel - 1), controller]]
        onset = next((index for index, event in enumerate(events) if event["data"][2] > 0), None)
        require(onset is not None, f"Pedal {(channel, controller)} never turned on")
        release = next((event for event in events[onset + 1:] if event["data"][2] == 0), None)
        require(release is not None, f"Pedal {(channel, controller)} never turned off")
        error_ms = abs(release["timestampNs"] - (origin_ns + at_ms * 1_000_000 * 100 / tempo)) / 1_000_000
        require(error_ms <= tolerance_ms,
                f"Pedal {(channel, controller)} release differs by {error_ms:.0f}ms (limit {tolerance_ms}ms)")


def assert_positive_pedal_timing(records: list[dict], expected: list[tuple[int, int, int, int]],
                                 origin_ns: float, tempo: int = 100, tolerance_ms: int = 200) -> None:
    """Check positive pedal values at their declared source times, including threshold onset."""
    actual = [record for record in records if len(data := record["data"]) == 3
              and data[0] & 0xF0 == 0xB0 and data[1] in (64, 66, 67, 69) and data[2] > 0]
    require(len(actual) == len(expected),
            f"Positive pedal update count differs: expected {len(expected)}, received {len(actual)}")
    for event, (channel, controller, value, at_ms) in zip(actual, expected):
        received = ((event["data"][0] & 15) + 1, event["data"][1], event["data"][2])
        require(received == (channel, controller, value),
                f"Positive pedal update differs: expected {(channel, controller, value)}, received {received}")
        expected_ns = origin_ns + at_ms * 1_000_000 * 100 / tempo
        error_ms = abs(event["timestampNs"] - expected_ns) / 1_000_000
        require(error_ms <= tolerance_ms,
                f"Pedal {(channel, controller)} value {value} timing differs by {error_ms:.0f}ms "
                f"(limit {tolerance_ms}ms)")


def assert_held_note_preserved(records: list[dict], channel: int, pitch: int) -> None:
    for record in records:
        data = record["data"]
        if len(data) != 3 or (data[0] & 15) + 1 != channel:
            continue
        kind = data[0] & 0xF0
        released = data[1] == pitch and (kind == 0x80 or (kind == 0x90 and data[2] == 0))
        silenced = kind == 0xB0 and data[1] in (120, 123)
        require(not released and not silenced,
                f"Live volume change released held note {(channel, pitch)}: {data}")


def assert_program_override_stable(records: list[dict], channel: int, program: int) -> None:
    programs = [record["data"][1] for record in records
                if len(record["data"]) == 2 and record["data"][0] == 0xC0 | (channel - 1)]
    require(program in programs, f"Live override program {program} was not emitted on channel {channel}")
    applied = programs.index(program)
    require(all(value == program for value in programs[applied:]),
            f"Live override was replaced by another program on channel {channel}: {programs[applied:]}")


def assert_effective_controller(records: list[dict], controller: int, values: dict[int, int]) -> None:
    state = {}
    checked = 0
    for record in records:
        data = record["data"]
        if len(data) != 3:
            continue
        kind, channel = data[0] & 0xF0, (data[0] & 15) + 1
        if kind == 0xB0 and data[1] == controller:
            state[channel] = data[2]
        elif kind == 0x90 and data[2] > 0 and channel in values:
            require(state.get(channel) == values[channel],
                    f"CC{controller} at note-on on channel {channel} was {state.get(channel)}, expected {values[channel]}")
            checked += 1
    require(checked > 0, "No note-ons were checked against controller state")
