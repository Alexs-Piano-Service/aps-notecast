"""Explicit expected wire behavior for the playback options exposed by NoteCast."""
from __future__ import annotations

from dataclasses import dataclass, field

from .fixtures import BASIC, CHORD, DENSE, EXPRESSIVE, FAN_IN, INSTRUMENT, OVERLAP, PEDAL_LEVELS, SOURCE_PEDAL, STRESS, Fixture


BASE_SETTINGS = {
    "playbackAdvanceMode": "stop_after_playlist", "repeatMode": "off",
    "shufflePlaylistsByDefault": False, "volumeControlMode": "legacy_volume_scaling",
    "pedalOutputMode": "standard_controllers", "pedalValueMode": "binary",
    "foldChannel2IntoPianoChannel": True, "foldPedalsIntoPianoChannel": True,
    "acousticPianoInputChannel": 1, "mergeAllInstrumentsToPianoChannel": False,
    "lockedInstrumentProgram": None,
    "velocityScalingEnabled": False, "minimumNoteVelocity": 32, "tempoPercent": 100,
    "transposeSemitones": 0, "excludeDrumChannelFromTranspose": True,
    "channelControls": [], "songChannelControls": [], "songInstrumentOverrides": [], "songChannelAssignments": [],
}


def notes(channels=(1, 1, 4, 10), pitches=(60, 64, 67, 36), velocities=(40, 48, 56, 48)):
    return [(channel, pitch, velocity) for channel, pitch, velocity in zip(channels, pitches, velocities)
            if channel is not None and velocity > 0]


def pedals(channels=(1,), value=127):
    return [(channel, controller, value) for controller in (64, 66, 67, 69) for channel in channels]


@dataclass
class Case:
    name: str
    description: str
    settings: dict = field(default_factory=dict)
    expected_notes: list = field(default_factory=notes)
    expected_pedals: list | None = field(default_factory=pedals)
    fixture: Fixture = BASIC
    volume: int = 100
    kind: str = "static"
    messages: tuple[tuple[int, ...], ...] = ()
    programs: dict = field(default_factory=dict)
    assignments: dict = field(default_factory=dict)
    song_controls: list | None = None
    coverage: tuple[str, ...] = ()


CASES = [
    Case("baseline", "All four note sources and four pedal controllers; every note released",
         coverage=("pedalOutputMode:standard_controllers",)),
    Case("fold-channel-2-off", "Source 2 keeps its source channel when automatic folding is disabled",
         {"foldChannel2IntoPianoChannel": False}, notes((1, 2, 4, 10)), pedals((1, 2)),
         coverage=("foldChannel2IntoPianoChannel",)),
    Case("piano-channel-5", "Piano notes and folded pedals use acoustic output channel 5",
         {"acousticPianoInputChannel": 5}, notes((5, 5, 4, 10)), pedals((5,)),
         coverage=("acousticPianoInputChannel",)),
    Case("pedal-fold-off", "Controller-only source 3 keeps its own pedal channel",
         {"foldPedalsIntoPianoChannel": False}, expected_pedals=pedals((3,)),
         coverage=("foldPedalsIntoPianoChannel",)),
    Case("solo-rerouted-piano", "Solo source 2 retains its own notes and pedals on output 1",
         {"channelControls": [{"channel": 2, "solo": True}]}, [(1, 64, 48)],
         fixture=SOURCE_PEDAL,
         coverage=("channelControls:solo", "foldChannel2IntoPianoChannel")),
    Case("solo-pedal-only-companion", "Solo source 1 preserves folded pedal-only source 3",
         {"channelControls": [{"channel": 1, "solo": True}]}, [(1, 60, 40)]),
    Case("mute-pedal-only-companion", "Explicit pedal-source mute overrides piano Solo accompaniment",
         {"channelControls": [{"channel": 1, "solo": True}, {"channel": 3, "muted": True}]},
         [(1, 60, 40)], [], coverage=("channelControls:muted",)),
    Case("solo-unfolded-pedals", "Solo does not admit unrelated pedal-only source when folding is off",
         {"foldPedalsIntoPianoChannel": False, "channelControls": [{"channel": 1, "solo": True}]},
         [(1, 60, 40)], []),
    Case("mute-notes", "Muted source 2 has no note-on; other sources and pedal accompaniment survive",
         {"channelControls": [{"channel": 2, "muted": True}]}, notes((1, None, 4, 10))),
    Case("merge-all", "Every note including drums merges to piano and Acoustic Grand program",
         {"mergeAllInstrumentsToPianoChannel": True}, notes((1, 1, 1, 1)),
         messages=((0xC0, 0),), coverage=("mergeAllInstrumentsToPianoChannel",)),
    Case("channel-assignment", "Explicit source 2 assignment survives automatic piano folding",
         expected_notes=notes((1, 6, 4, 10)), expected_pedals=pedals((1, 6)), assignments={2: 6},
         coverage=("songChannelAssignments",)),
    Case("identity-assignment", "Explicit source 2 identity assignment overrides automatic folding",
         expected_notes=notes((1, 2, 4, 10)), expected_pedals=pedals((1, 2)), assignments={2: 2}),
    Case("instrument-piano", "Acoustic Grand override routes source 4 notes to piano despite later source program changes",
         expected_notes=[(1, 67, 40), (1, 69, 48)], expected_pedals=[], fixture=INSTRUMENT,
         programs={4: 0}, messages=((0xC0, 0),),
         coverage=("songInstrumentOverrides",)),
    Case("instrument-nonpiano", "Source 4 instrument override emits the requested program",
         expected_notes=[(4, 67, 40), (4, 69, 48)], expected_pedals=[], fixture=INSTRUMENT,
         programs={4: 73}, messages=((0xC3, 73),)),
    Case("transpose-with-drum-exclusion", "Transpose melodic notes upward while drum pitches stay fixed",
         {"transposeSemitones": 5}, notes(pitches=(65, 69, 72, 36)),
         coverage=("transposeSemitones", "excludeDrumChannelFromTranspose:true")),
    Case("transpose-including-drums", "Negative transpose includes drums when exclusion is disabled",
         {"transposeSemitones": -5, "excludeDrumChannelFromTranspose": False},
         notes(pitches=(55, 59, 62, 31)), coverage=("excludeDrumChannelFromTranspose:false",)),
    Case("legacy-volume", "Master 50% and source-2 50% scale velocities independently",
         {"channelControls": [{"channel": 2, "volumePercent": 50}]},
         notes(velocities=(20, 12, 28, 24)), volume=50,
         coverage=("volumeControlMode:legacy_volume_scaling", "volumePercent", "channelControls:volumePercent")),
    Case("zero-volume", "Zero legacy master volume emits no musical note-ons",
         expected_notes=[], volume=0),
    Case("standard-volume", "Standard MIDI mode keeps velocities and emits scaled CC7",
         {"volumeControlMode": "standard_midi_volume", "channelControls": [{"channel": 4, "volumePercent": 50}]},
         volume=50, messages=((0xB0, 7, 63), (0xB3, 7, 31)),
         coverage=("volumeControlMode:standard_midi_volume",)),
    Case("velocity-floor", "Velocity scaling remaps note velocities with minimum 64",
         {"velocityScalingEnabled": True, "minimumNoteVelocity": 64},
         notes(velocities=(84, 88, 92, 88)), coverage=("velocityScalingEnabled", "minimumNoteVelocity")),
    Case("tempo-slow", "50% tempo doubles scheduled note spacing", {"tempoPercent": 50}, kind="tempo",
         coverage=("tempoPercent:50",)),
    Case("tempo-fast", "150% tempo reduces scheduled note spacing", {"tempoPercent": 150}, kind="tempo",
         coverage=("tempoPercent:150",)),
    Case("pedal-binary-threshold", "Below-threshold values remain off; binary on values collapse to 127",
         expected_notes=[(1, 60, 40)], expected_pedals=[(1, 64, 127)], fixture=PEDAL_LEVELS,
         coverage=("pedalValueMode:binary",)),
    Case("pedal-continuous", "Continuous pedal mode preserves 20, 63, 64 and 90",
         {"pedalValueMode": "continuous"}, [(1, 60, 40)],
         [(1, 64, value) for value in (20, 63, 64, 90)], fixture=PEDAL_LEVELS,
         coverage=("pedalValueMode:continuous",)),
    Case("pedal-roll-note-18", "Roll compatibility emits note 18 with sustain and cleans it up",
         {"pedalOutputMode": "standard_controllers_and_roll_note_18"}, kind="roll",
         coverage=("pedalOutputMode:standard_controllers_and_roll_note_18",)),
    Case("pedal-fan-in", "Releasing one pedal source does not release a second held source",
         expected_notes=[(1, 60, 40)], expected_pedals=[(1, 64, 127)], fixture=FAN_IN, kind="fan-in"),
    Case("same-pitch-overlap", "Overlapping sources on one output retain both note-on and note-off voices",
         expected_notes=[(1, 60, 40), (1, 60, 48)], expected_pedals=[], fixture=OVERLAP),
    Case("dense-note-integrity", "48 overlapping notes across four sources retain order, velocity and timely release",
         expected_notes=[(1 if note.channel == 2 else note.channel, note.pitch, note.velocity) for note in DENSE.notes],
         expected_pedals=[], fixture=DENSE),
    Case("pause-resume-repeated", "Three pause/resume cycles release notes, freeze position and restore sustain", kind="pause"),
    Case("stop-repeated", "Repeated stop and panic release every output and prevent later notes", kind="stop"),
    Case("seek-forward", "Seeking past held notes restores sustain without replaying skipped notes", kind="seek"),
    Case("live-channel-assignment", "Changing a route releases its old notes and routes future notes to the new output", kind="live-route"),
    Case("live-mute", "Live source mute releases held notes and suppresses future notes", kind="live-mute"),
    Case("live-solo", "Live solo of another source releases held notes and suppresses unselected notes", kind="live-solo"),
    Case("live-volume", "Live legacy volume affects future notes without losing note-offs", kind="live-volume"),
    Case("live-instrument", "Live instrument override emits the new program while subsequent notes continue", kind="live-instrument"),
    Case("output-channel-sweep", "A short phrase routes correctly to every output channel from 1 to 16", kind="sweep",
         coverage=("acousticPianoInputChannel:1..16",)),
    Case("playlist-advance", "Stop-after-playlist plays both tracks exactly once", kind="playlist",
         coverage=("playbackAdvanceMode:stop_after_playlist", "repeatMode:off")),
    Case("playlist-stop-current", "Stop-after-current plays only the first playlist track",
         {"playbackAdvanceMode": "stop_after_current"}, kind="playlist-current",
         coverage=("playbackAdvanceMode:stop_after_current",)),
    Case("playlist-auto-next", "Auto-play-next advances to the second playlist track",
         {"playbackAdvanceMode": "auto_play_next"}, kind="playlist",
         coverage=("playbackAdvanceMode:auto_play_next",)),
    Case("repeat-one", "Repeat-one starts the first track twice without advancing",
         {"repeatMode": "one"}, kind="repeat-one", coverage=("repeatMode:one",)),
    Case("repeat-playlist", "Repeat-playlist plays both tracks then returns to the first",
         {"repeatMode": "playlist"}, kind="repeat-playlist", coverage=("repeatMode:playlist",)),
    Case("playlist-shuffle", "Shuffled playback includes every playlist item exactly once",
         {"shufflePlaylistsByDefault": True}, kind="shuffle", coverage=("shufflePlaylistsByDefault",)),
    Case("instrument-lock", "Locked Violin survives source program changes and preserves drums",
         {"lockedInstrumentProgram": 40}, coverage=("lockedInstrumentProgram",)),
    Case("instrument-lock-zero", "Program zero is a real piano lock and preserves channel 10",
         {"lockedInstrumentProgram": 0}, notes((1, 1, 1, 10))),
    Case("instrument-lock-override-route", "Lock wins over song program while explicit output assignment remains effective",
         {"lockedInstrumentProgram": 127}, [(6, 67, 40), (6, 69, 48)], [], fixture=INSTRUMENT,
         programs={4: 0}, assignments={4: 6}),
    Case("instrument-lock-clear", "Clearing a lock restores both embedded programs on replay", kind="lock-clear"),
    Case("song-mix-volume", "Saved source volume replaces the default mix for this song",
         {"channelControls": [{"channel": 2, "volumePercent": 75}]},
         notes(velocities=(40, 12, 56, 48)), song_controls=[{"channel": 2, "volumePercent": 25}],
         coverage=("songChannelControls:volume",)),
    Case("song-mix-mute", "A saved source mute suppresses notes but retains other sources",
         expected_notes=notes((1, None, 4, 10)), song_controls=[{"channel": 2, "muted": True}],
         coverage=("songChannelControls:mute",)),
    Case("song-mix-solo", "A saved piano Solo retains its folded pedal-only accompaniment",
         expected_notes=[(1, 60, 40)], song_controls=[{"channel": 1, "solo": True}],
         coverage=("songChannelControls:solo",)),
    Case("song-mix-isolation-reset", "A/B/A restores each mix; clearing mixes restores global defaults",
         kind="song-mix", coverage=("songChannelControls:isolation", "songChannelControls:reset")),
    Case("expressive-messages", "Pitch bend, poly/channel pressure, modulation and expression arrive unchanged",
         expected_notes=[(4, 67, 48)], expected_pedals=[], fixture=EXPRESSIVE,
         messages=((0xE3, 0, 0), (0xE3, 127, 127), (0xE3, 0, 64), (0xD3, 57),
                   (0xA3, 67, 83), (0xB3, 11, 91), (0xB3, 1, 23))),
    Case("sustained-dense", "1,152 overlapping notes over 30 seconds preserve every voice and timing",
         expected_notes=[(1 if note.channel == 2 else note.channel, note.pitch, note.velocity) for note in STRESS.notes],
         expected_pedals=[], fixture=STRESS, coverage=("sustained-transport",)),
    Case("polyphonic-stop-cleanup", "Stop releases 128 simultaneous voices across all 16 source channels",
         expected_notes=[(1 if note.channel == 2 else note.channel, note.pitch, note.velocity) for note in CHORD.notes],
         expected_pedals=[], fixture=CHORD, kind="chord-stop"),
]

CASE_BY_NAME = {case.name: case for case in CASES}
