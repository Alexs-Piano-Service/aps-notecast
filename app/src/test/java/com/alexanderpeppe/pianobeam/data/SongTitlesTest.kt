package com.alexanderpeppe.pianobeam.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SongTitlesTest {
    @Test
    fun filenamePreferenceReplacesUntitledAndPreservesUnicodeAndInnerDots() {
        for (extension in listOf(".mid", ".MID", ".MiDi")) {
            val item = song(title = "Untitled", originalName = "Étude No. 3.夜曲$extension")
            assertEquals("Étude No. 3.夜曲", item.displayTitle(SongTitleSource.FileName))
            assertEquals("Untitled", item.displayTitle(SongTitleSource.MidiTitle))
        }
    }

    @Test
    fun togglingRestoresEditedTitleWithoutChangingTheLibraryItem() {
        val item = song(title = "My edited performance", originalName = "original.mid")
        val original = item.copy()

        assertEquals("My edited performance", item.displayTitle(SongTitleSource.MidiTitle))
        assertEquals("original", item.displayTitle(SongTitleSource.FileName))
        assertEquals("My edited performance", item.displayTitle(SongTitleSource.MidiTitle))
        assertEquals(original, item)
    }

    @Test
    fun blankFilenameFallsBackToSavedTitle() {
        for (name in listOf("", " \t ", ".mid", " .MIDI ")) {
            val item = song(title = "Recorded performance", originalName = name)
            assertEquals("Recorded performance", item.displayTitle(SongTitleSource.FileName))
        }
    }

    @Test
    fun blankSavedTitleFallsBackToOriginalFilename() {
        for (title in listOf("", " \t ")) {
            val item = song(title = title, originalName = "Concert.MIDI")
            assertEquals("Concert", item.displayTitle(SongTitleSource.MidiTitle))
        }
    }

    @Test
    fun unavailableTitleAndOriginalNameFallBackToStoredFilename() {
        val item = song(title = " ", originalName = "", storedFileName = "stored-song.mid")
        for (source in SongTitleSource.values()) {
            assertEquals("stored-song.mid", item.displayTitle(source))
        }
    }

    @Test
    fun missingAndNonMidiExtensionsArePreserved() {
        for (name in listOf("Concert", "Concert.part.1", "Concert.mid.backup")) {
            assertEquals(name, song(originalName = name).displayTitle(SongTitleSource.FileName))
        }
    }

    @Test
    fun missingAllNamesStillProducesATitle() {
        val item = song(title = "", originalName = "", storedFileName = "")
        assertEquals(item.id, item.displayTitle(SongTitleSource.FileName))
        assertEquals("Untitled", item.copy(id = "").displayTitle(SongTitleSource.MidiTitle))
    }

    private fun song(
        title: String = "Embedded title",
        originalName: String = "original.mid",
        storedFileName: String = "stored-song.mid"
    ) = MidiLibraryItem(
        id = "song-1",
        title = title,
        originalName = originalName,
        storedFileName = storedFileName,
        durationUs = 1_000_000,
        importedAtMs = 1
    )
}
