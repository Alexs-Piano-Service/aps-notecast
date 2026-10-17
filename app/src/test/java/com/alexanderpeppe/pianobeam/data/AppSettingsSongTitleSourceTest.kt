package com.alexanderpeppe.pianobeam.data

import android.content.Context
import com.alexanderpeppe.pianobeam.settings.AppSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppSettingsSongTitleSourceTest {
    @Test
    fun missingPreferencePreservesExistingMidiTitleBehavior() {
        val context = RuntimeEnvironment.getApplication()

        assertEquals(SongTitleSource.MidiTitle, AppSettings().songTitleSource)
        assertEquals(SongTitleSource.MidiTitle, AppSettingsStore(context).settings.value.songTitleSource)
    }

    @Test
    fun titleSourceChangesArePublishedAndSurviveReloadingTheStore() {
        val context = RuntimeEnvironment.getApplication()
        val store = AppSettingsStore(context)

        for (source in listOf(SongTitleSource.FileName, SongTitleSource.MidiTitle)) {
            store.updateSettings(store.settings.value.copy(songTitleSource = source))

            assertEquals(source, store.settings.value.songTitleSource)
            assertEquals(source, AppSettingsStore(context).settings.value.songTitleSource)
        }
    }

    @Test
    fun unknownPreferenceFallsBackToMidiTitles() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("pianobeam_settings", Context.MODE_PRIVATE)
            .edit().putString("song_title_source", "unknown_title_source").commit()

        assertEquals(SongTitleSource.MidiTitle, AppSettingsStore(context).settings.value.songTitleSource)
    }
}
