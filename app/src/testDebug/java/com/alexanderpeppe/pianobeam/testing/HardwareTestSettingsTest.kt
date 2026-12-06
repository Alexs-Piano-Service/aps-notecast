package com.alexanderpeppe.pianobeam.testing

import com.alexanderpeppe.pianobeam.data.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HardwareTestSettingsTest {
    private fun patch(json: String, current: AppSettings = AppSettings()): AppSettings =
        HardwareTestSettings.patch(current, JSONObject(json), setOf("fixture"))

    @Test fun allPlaybackScalarsRoundTripWithoutChangingUnrelatedSettings() {
        val expected = AppSettings(
            themeMode = AppThemeMode.Dark, autoReconnectEnabled = false,
            playbackAdvanceMode = PlaybackAdvanceMode.AutoPlayNext, repeatMode = RepeatMode.Playlist,
            shufflePlaylistsByDefault = true, volumeControlMode = VolumeControlMode.StandardMidiVolume,
            pedalOutputMode = PedalOutputMode.StandardControllersAndRollNote18,
            pedalValueMode = PedalValueMode.Continuous, foldChannel2IntoPianoChannel = false,
            foldPedalsIntoPianoChannel = false, acousticPianoInputChannel = 16,
            mergeAllInstrumentsToPianoChannel = true, velocityScalingEnabled = false,
            minimumNoteVelocity = 1, tempoPercent = 150, transposeSemitones = -12,
            excludeDrumChannelFromTranspose = false
        )
        val base = AppSettings(themeMode = AppThemeMode.Dark, autoReconnectEnabled = false)
        assertEquals(expected, HardwareTestSettings.patch(base, HardwareTestSettings.json(expected), emptySet()))
    }

    @Test fun unknownSettingsAndUnknownEnumsFailInsteadOfDefaulting() {
        for (json in listOf("""{"tempo":100}""", """{"themeMode":"dark"}""",
            """{"pedalValueMode":"Binary"}""", """{"repeatMode":"forever"}""")) {
            assertThrows(IllegalArgumentException::class.java) { patch(json) }
        }
    }

    @Test fun instrumentLockSupportsProgramZeroAndNullAndRejectsInvalidPrograms() {
        val locked = patch("""{"lockedInstrumentProgram":0}""")
        assertEquals(0, locked.lockedInstrumentProgram)
        assertEquals(locked, HardwareTestSettings.patch(AppSettings(), HardwareTestSettings.json(locked), emptySet()))
        assertNull(patch("""{"lockedInstrumentProgram":null}""", locked).lockedInstrumentProgram)
        assertNull(HardwareTestSettings.patch(locked, HardwareTestSettings.json(AppSettings()), emptySet()).lockedInstrumentProgram)
        for (value in listOf("-1", "128", "1.5", "\"40\"", "true")) {
            assertThrows(IllegalArgumentException::class.java) { patch("""{"lockedInstrumentProgram":$value}""") }
        }
    }

    @Test fun numericStringsAndFractionsAndWrongBooleanTypesFail() {
        for (json in listOf("""{"tempoPercent":"100"}""", """{"tempoPercent":100.5}""",
            """{"transposeSemitones":null}""", """{"foldPedalsIntoPianoChannel":"true"}""")) {
            assertThrows(IllegalArgumentException::class.java) { patch(json) }
        }
    }

    @Test fun outOfRangeSettingsFailInsteadOfBeingClamped() {
        for ((key, value) in listOf("tempoPercent" to 49, "tempoPercent" to 151,
            "transposeSemitones" to -13, "transposeSemitones" to 13,
            "minimumNoteVelocity" to 0, "minimumNoteVelocity" to 128,
            "acousticPianoInputChannel" to 0, "acousticPianoInputChannel" to 17)) {
            assertThrows(IllegalArgumentException::class.java) { patch("""{"$key":$value}""") }
        }
    }

    @Test fun channelControlsReplaceAllChannelsAndDefaultUnspecifiedChannels() {
        val original = AppSettings(channelControls = defaultChannelControls().map { it.copy(muted = true) })
        val result = patch("""{"channelControls":[{"channel":2,"solo":true,"volumePercent":65}]}""", original)
        assertEquals(MidiChannelControl(2, solo = true, volumePercent = 65), result.channelControls[1])
        assertEquals(MidiChannelControl(1), result.channelControls[0])
        assertEquals(16, result.channelControls.size)
    }

    @Test fun duplicateOrInvalidChannelControlsAreRejected() {
        for (json in listOf(
            """{"channelControls":[{"channel":2},{"channel":2}]}""",
            """{"channelControls":[{"channel":17}]}""",
            """{"channelControls":[{"channel":1,"volumePercent":101}]}""",
            """{"channelControls":[{"channel":1,"mute":true}]}""")) {
            assertThrows(IllegalArgumentException::class.java) { patch(json) }
        }
    }

    @Test fun fixtureOverridesPreserveRealSongEntriesAndIdentityAssignments() {
        val original = AppSettings()
            .withSongInstrumentOverride("real-song", 4, 11)
            .withSongChannelAssignment("real-song", 3, 9)
        val result = patch("""{"songInstrumentOverrides":[{"songId":"fixture","channelPrograms":{"2":127}}],
            "songChannelAssignments":[{"songId":"fixture","outputChannels":{"2":2}}]}""", original)
        assertEquals(mapOf(4 to 11), result.instrumentOverridesForSong("real-song"))
        assertEquals(mapOf(3 to 9), result.channelAssignmentsForSong("real-song"))
        assertEquals(mapOf(2 to 127), result.instrumentOverridesForSong("fixture"))
        assertEquals(mapOf(2 to 2), result.channelAssignmentsForSong("fixture"))
        val cleared = patch("""{"songInstrumentOverrides":[],"songChannelAssignments":[]}""", result)
        assertEquals(original, cleared)
    }

    @Test fun externalSongIdsAndInvalidSongChannelMapsFail() {
        for (json in listOf(
            """{"songChannelAssignments":[{"songId":"real-song","outputChannels":{"1":2}}]}""",
            """{"songChannelAssignments":[{"songId":"fixture","outputChannels":{"01":2}}]}""",
            """{"songChannelAssignments":[{"songId":"fixture","outputChannels":{"1":0}}]}""",
            """{"songInstrumentOverrides":[{"songId":"fixture","channelPrograms":{"1":128}}]}""")) {
            assertThrows(IllegalArgumentException::class.java) { patch(json) }
        }
    }

    @Test fun fixtureMixesReplaceDefaultsAndClearWithoutChangingRealSongs() {
        val original = AppSettings().withSongChannelControl("real-song", MidiChannelControl(2, muted = true))
        val result = patch("""{"songChannelControls":[{"songId":"fixture","controls":[
            {"channel":2,"solo":true,"volumePercent":25}]}]}""", original)
        assertEquals(original.channelControlsForSong("real-song"), result.channelControlsForSong("real-song"))
        assertEquals(MidiChannelControl(2, solo = true, volumePercent = 25), result.channelControlsForSong("fixture")[1])
        assertEquals(MidiChannelControl(1), result.channelControlsForSong("fixture")[0])
        assertEquals(result, HardwareTestSettings.patch(original,
            JSONObject().put("songChannelControls", HardwareTestSettings.json(result)
                .getJSONArray("songChannelControls").let { array ->
                    org.json.JSONArray().put((0 until array.length()).map { array.getJSONObject(it) }
                        .single { it.getString("songId") == "fixture" })
                }), setOf("fixture")))
        assertEquals(original, patch("""{"songChannelControls":[]}""", result))
    }

    @Test fun invalidSongMixesCannotTouchRealSongsOrSilentlyClampValues() {
        for (json in listOf(
            """{"songChannelControls":[{"songId":"real-song","controls":[]}]}""",
            """{"songChannelControls":[{"songId":"fixture","controls":[{"channel":2,"volumePercent":101}]}]}""",
            """{"songChannelControls":[{"songId":"fixture","controls":[{"channel":2},{"channel":2}]}]}""",
            """{"songChannelControls":[{"songId":"fixture","controls":[],"unexpected":true}]}""")) {
            assertThrows(IllegalArgumentException::class.java) { patch(json) }
        }
    }
}
