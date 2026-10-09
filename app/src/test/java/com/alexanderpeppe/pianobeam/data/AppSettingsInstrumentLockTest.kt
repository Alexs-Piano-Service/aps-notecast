package com.alexanderpeppe.pianobeam.data

import android.content.Context
import com.alexanderpeppe.pianobeam.settings.AppSettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppSettingsInstrumentLockTest {
    @Test
    fun lockPersistsIncludingProgramZeroAndCanBeCleared() {
        val context = RuntimeEnvironment.getApplication()
        val store = AppSettingsStore(context)
        assertNull(store.settings.value.lockedInstrumentProgram)

        for (program in listOf(0, 48, 127)) {
            store.updateSettings(store.settings.value.copy(lockedInstrumentProgram = program))
            assertEquals(program, AppSettingsStore(context).settings.value.lockedInstrumentProgram)
        }

        store.updateSettings(store.settings.value.copy(lockedInstrumentProgram = null))
        assertNull(AppSettingsStore(context).settings.value.lockedInstrumentProgram)
    }

    @Test
    fun invalidProgramsDoNotActivateAnInstrumentLock() {
        val context = RuntimeEnvironment.getApplication()
        val store = AppSettingsStore(context)
        for (program in listOf(-1, 128, Int.MAX_VALUE)) {
            store.updateSettings(store.settings.value.copy(lockedInstrumentProgram = program))
            assertNull(store.settings.value.lockedInstrumentProgram)
            assertNull(AppSettingsStore(context).settings.value.lockedInstrumentProgram)

            context.getSharedPreferences("pianobeam_settings", Context.MODE_PRIVATE)
                .edit().putInt("locked_instrument_program", program).commit()
            assertNull(AppSettingsStore(context).settings.value.lockedInstrumentProgram)
        }
    }

    @Test
    fun lockOverridesDifferentSongsWithoutOverwritingTheirSavedChoices() {
        val settings = AppSettings(lockedInstrumentProgram = 40)
            .withSongInstrumentOverride("song-a", 4, 8)
            .withSongInstrumentOverride("song-b", 4, 56)
        for (song in listOf("song-a", "song-b", "unconfigured", null)) {
            for (channel in (1..16).filter { it != 10 }) {
                assertEquals(40, settings.effectiveInstrumentOverrideForSong(song, channel))
            }
        }
        val unlocked = settings.copy(lockedInstrumentProgram = null)
        assertEquals(8, unlocked.effectiveInstrumentOverrideForSong("song-a", 4))
        assertEquals(56, unlocked.effectiveInstrumentOverrideForSong("song-b", 4))
        assertNull(unlocked.effectiveInstrumentOverrideForSong("unconfigured", 4))
    }

    @Test
    fun percussionRetainsItsSavedKitOverrideAndMergeModeRetainsPriority() {
        val settings = AppSettings(lockedInstrumentProgram = 40)
        assertNull(settings.effectiveInstrumentOverrideForSong("song", 10))
        assertEquals(16, settings.withSongInstrumentOverride("song", 10, 16)
            .effectiveInstrumentOverrideForSong("song", 10))
        assertNull(settings.copy(mergeAllInstrumentsToPianoChannel = true)
            .effectiveInstrumentOverrideForSong("song", 4))
        assertNull(settings.effectiveInstrumentOverrideForSong("song", 0))
        assertNull(settings.effectiveInstrumentOverrideForSong("song", 17))
    }
}
