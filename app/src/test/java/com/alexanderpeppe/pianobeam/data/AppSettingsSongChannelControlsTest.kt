package com.alexanderpeppe.pianobeam.data

import android.content.Context
import com.alexanderpeppe.pianobeam.settings.AppSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppSettingsSongChannelControlsTest {
    @Test
    fun oldSettingsRemainDefaultsUntilASongIsEdited() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("pianobeam_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("channel_3_muted", true)
            .putBoolean("channel_3_solo", true)
            .putInt("channel_3_volume", 42)
            .commit()

        val settings = AppSettingsStore(context).settings.value
        assertTrue(settings.songChannelControls.isEmpty())
        for (songId in listOf("new-song", "", null)) {
            assertEquals(MidiChannelControl(3, muted = true, solo = true, volumePercent = 42),
                settings.channelControlsForSong(songId).first { it.channel == 3 })
        }
    }

    @Test
    fun songsKeepIndependentMixesWhenReturningToThemAndReloading() {
        val context = RuntimeEnvironment.getApplication()
        val store = AppSettingsStore(context)
        val oboe = MidiChannelControl(3, muted = true, volumePercent = 35)
        val saxophone = MidiChannelControl(3, solo = true, volumePercent = 90)
        store.updateSettings(store.settings.value.withSongChannelControl("oboe-song", oboe))
        store.updateSettings(store.settings.value.withSongChannelControl("sax-song", saxophone))
        store.updateSettings(store.settings.value.withSongChannelControl("oboe-song", oboe.copy(muted = false)))

        val reloaded = AppSettingsStore(context).settings.value
        assertEquals(oboe.copy(muted = false), reloaded.channelControlsForSong("oboe-song")[2])
        assertEquals(saxophone, reloaded.channelControlsForSong("sax-song")[2])
        assertEquals(defaultChannelControls(), reloaded.channelControlsForSong("new-song"))
        assertEquals(defaultChannelControls(), reloaded.channelControls)
    }

    @Test
    fun firstEditSnapshotsEveryChannelAndNeutralMixRemainsSaved() {
        val defaults = defaultChannelControls().map {
            if (it.channel == 4) it.copy(muted = true, volumePercent = 25) else it
        }
        val settings = AppSettings(channelControls = defaults)
            .withSongChannelControl("song", MidiChannelControl(3, volumePercent = 50))
            .withSongChannelControl("song", MidiChannelControl(3))
            .copy(channelControls = defaultChannelControls())

        assertEquals(16, settings.channelControlsForSong("song").size)
        assertEquals(MidiChannelControl(4, muted = true, volumePercent = 25),
            settings.channelControlsForSong("song")[3])
        assertEquals(MidiChannelControl(3), settings.channelControlsForSong("song")[2])
        assertEquals(defaultChannelControls(), settings.channelControlsForSong("another-song"))

        val context = RuntimeEnvironment.getApplication()
        val store = AppSettingsStore(context)
        store.updateSettings(AppSettings().withSongChannelControl("neutral-song", MidiChannelControl(3)))
        val reloaded = AppSettingsStore(context).settings.value.copy(channelControls = defaults)
        assertEquals(defaultChannelControls(), reloaded.channelControlsForSong("neutral-song"))
        assertFalse(reloaded.songChannelControls.isEmpty())
    }

    @Test
    fun clearingOneMixPersistsAndRestoresDefaultsWithoutChangingOtherSongSettings() {
        val context = RuntimeEnvironment.getApplication()
        val defaults = defaultChannelControls().map {
            when (it.channel) {
                3 -> it.copy(muted = true, volumePercent = 70)
                4 -> it.copy(solo = true, volumePercent = 85)
                else -> it
            }
        }
        val settings = AppSettings(channelControls = defaults)
            .withSongChannelControl("song-a", MidiChannelControl(3, volumePercent = 40))
            .withSongChannelControl("song-b", MidiChannelControl(4, muted = true))
            .withSongInstrumentOverride("song-a", 3, 68)
            .withSongInstrumentOverride("song-b", 4, 65)
            .withSongChannelAssignment("song-a", 3, 8)
            .withSongChannelAssignment("song-b", 4, 9)
        AppSettingsStore(context).updateSettings(settings)

        val resetStore = AppSettingsStore(context)
        resetStore.updateSettings(resetStore.settings.value.withClearedSongChannelControls("song-a"))

        val reloaded = AppSettingsStore(context).settings.value
        assertEquals(listOf("song-b"), reloaded.songChannelControls.map { it.songId })
        assertEquals(defaults, reloaded.channelControlsForSong("song-a"))
        assertEquals(defaults, reloaded.channelControls)
        assertEquals(settings.channelControlsForSong("song-b"), reloaded.channelControlsForSong("song-b"))
        assertEquals(settings.songInstrumentOverrides, reloaded.songInstrumentOverrides)
        assertEquals(settings.songChannelAssignments, reloaded.songChannelAssignments)
    }

    @Test
    fun invalidEditsAreRejectedAndVolumesAreClamped() {
        val settings = AppSettings()
        assertSame(settings, settings.withSongChannelControl(" ", MidiChannelControl(3)))
        assertSame(settings, settings.withSongChannelControl("song", MidiChannelControl(0)))
        assertSame(settings, settings.withSongChannelControl("song", MidiChannelControl(17)))
        assertEquals(0, settings.withSongChannelControl("song", MidiChannelControl(3, volumePercent = -50))
            .channelControlsForSong("song")[2].volumePercent)
        assertEquals(100, settings.withSongChannelControl("song", MidiChannelControl(3, volumePercent = 500))
            .channelControlsForSong("song")[2].volumePercent)
    }

    @Test
    fun malformedStorageFallsBackAndInvalidEntriesDoNotAffectValidSongs() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("pianobeam_settings", Context.MODE_PRIVATE)
        preferences.edit().putString("song_channel_controls", "broken json").commit()
        assertTrue(AppSettingsStore(context).settings.value.songChannelControls.isEmpty())

        preferences.edit().putString("song_channel_controls", """
            [null, {"song_id":""}, {"song_id":"missing-controls"},
             {"song_id":"song", "controls":[
                null, {"channel":0,"muted":true}, {"channel":17,"solo":true},
                {"channel":3,"volume_percent":-1},
                {"channel":3,"muted":true,"solo":true,"volume_percent":150}
             ]}]
        """.trimIndent()).commit()

        val settings = AppSettingsStore(context).settings.value
        assertEquals(listOf("song"), settings.songChannelControls.map { it.songId })
        assertEquals((1..16).toList(), settings.channelControlsForSong("song").map { it.channel })
        assertEquals(MidiChannelControl(3, muted = true, solo = true, volumePercent = 100),
            settings.channelControlsForSong("song")[2])
        assertEquals(MidiChannelControl(4), settings.channelControlsForSong("song")[3])
    }

    @Test
    fun storeNormalizesDirectSettingsUpdates() {
        val context = RuntimeEnvironment.getApplication()
        val store = AppSettingsStore(context)
        store.updateSettings(AppSettings(songChannelControls = listOf(
            SongChannelControls("", listOf(MidiChannelControl(3, muted = true))),
            SongChannelControls("song", listOf(MidiChannelControl(3, muted = true))),
            SongChannelControls("song", listOf(MidiChannelControl(3, volumePercent = -10), MidiChannelControl(20)))
        )))

        val reloaded = AppSettingsStore(context).settings.value
        assertEquals(listOf("song"), reloaded.songChannelControls.map { it.songId })
        assertEquals(16, reloaded.channelControlsForSong("song").size)
        assertEquals(MidiChannelControl(3, volumePercent = 0), reloaded.channelControlsForSong("song")[2])
    }
}
