package com.alexanderpeppe.pianobeam.midi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MidiFileWriterTest {
    @Test
    fun interruptedHeldNoteEndsAtCaptureEndWithoutChangingRawEvents() {
        val raw = mutableListOf(event(0, 0x93, 60, 100))
        val originalData = raw.single().data.copyOf()

        val sequence = export(raw, endTimeUs = 2_000_000)

        assertEquals(2_000_000L, sequence.durationUs)
        assertEvents(sequence, event(0, 0x93, 60, 100), event(2_000_000, 0x83, 60, 0))
        assertEquals(1, raw.size)
        assertEquals(0L, raw.single().timeUs)
        assertArrayEquals(originalData, raw.single().data)
    }

    @Test
    fun interruptedPedalsAreReleasedIncludingContinuousValues() {
        val raw = listOf(
            event(0, 0xB3, 64, 127), event(0, 0xB3, 66, 1),
            event(0, 0xB3, 67, 63), event(0, 0xB3, 69, 100),
            event(0, 0x93, 60, 100), event(500_000, 0x83, 60, 0)
        )

        val sequence = export(raw, endTimeUs = 2_000_000)

        assertEvents(sequence, *(raw + listOf(
            event(2_000_000, 0xB3, 64, 0), event(2_000_000, 0xB3, 66, 0),
            event(2_000_000, 0xB3, 67, 0), event(2_000_000, 0xB3, 69, 0)
        )).toTypedArray())
        assertEquals(2_000_000L, sequence.durationUs)
    }

    @Test
    fun cleanupCountsRepeatedNotesAndVelocityZeroReleasesPerChannel() {
        val raw = listOf(
            event(0, 0x90, 60, 100), event(0, 0x90, 60, 100),
            event(0, 0x90, 60, 100), event(0, 0x90, 60, 100),
            event(0, 0x91, 60, 100), event(0, 0x91, 61, 100),
            event(500_000, 0x90, 60, 0), event(500_000, 0x80, 60, 64),
            event(500_000, 0x91, 61, 0)
        )

        assertEvents(export(raw, endTimeUs = 2_000_000), *(raw + listOf(
            event(2_000_000, 0x80, 60, 0), event(2_000_000, 0x80, 60, 0),
            event(2_000_000, 0x81, 60, 0)
        )).toTypedArray())
    }

    @Test
    fun controllerResetReleasesPedalsButHeldNotesStillNeedNoteOffs() {
        val raw = listOf(
            event(0, 0xB0, 64, 127), event(0, 0xB0, 66, 127),
            event(0, 0x90, 60, 100), event(500_000, 0xB0, 121, 0)
        )

        assertEvents(export(raw, endTimeUs = 2_000_000),
            *(raw + event(2_000_000, 0x80, 60, 0)).toTypedArray())
    }

    @Test
    fun allNotesOffAndAllSoundOffClearNotesButPedalsStillNeedReleasing() {
        for (controller in listOf(120, 123)) {
            val raw = listOf(
                event(0, 0xB0, 64, 127), event(0, 0x90, 60, 100),
                event(500_000, 0xB0, controller, 0)
            )

            assertEvents(export(raw, endTimeUs = 2_000_000),
                *(raw + event(2_000_000, 0xB0, 64, 0)).toTypedArray())
        }
    }

    @Test
    fun systemResetsClearNotesAndPedalsBeforeExportFinalization() {
        val resets = listOf(
            intArrayOf(0xF0, 0x7E, 0x7F, 0x09, 0x01, 0xF7),
            intArrayOf(0xF0, 0x7E, 0x7F, 0x09, 0x03, 0xF7),
            intArrayOf(0xF0, 0x41, 0x10, 0x42, 0x12, 0x40, 0x00, 0x7F, 0x00, 0x41, 0xF7),
            intArrayOf(0xF0, 0x43, 0x10, 0x4C, 0x00, 0x00, 0x7E, 0x00, 0xF7)
        )
        resets.forEach { reset ->
            val raw = listOf(
                event(0, 0xB3, 64, 127), event(0, 0x93, 60, 100),
                event(500_000, *reset)
            )

            val sequence = export(raw, endTimeUs = 2_000_000)

            assertEvents(sequence, *raw.toTypedArray())
            assertEquals(2_000_000L, sequence.durationUs)
        }
    }

    @Test
    fun finishedNotesAndReleasedPedalsNeedNoExtraCleanupAndKeepTrailingSilence() {
        val raw = listOf(
            event(0, 0xB0, 64, 127), event(0, 0x90, 60, 100),
            event(500_000, 0x80, 60, 0), event(500_000, 0xB0, 64, 0)
        )

        val sequence = export(raw, endTimeUs = 2_000_000)

        assertEvents(sequence, *raw.toTypedArray())
        assertEquals(2_000_000L, sequence.durationUs)
    }

    @Test
    fun endingCannotPrecedeTheLatestCapturedEventEvenWhenEventsAreUnsorted() {
        val attack = event(0, 0x90, 60, 100)
        val release = event(2_000_000, 0x80, 60, 0)

        val sequence = export(listOf(release, attack), endTimeUs = 500_000)

        assertEvents(sequence, attack, release)
        assertEquals(2_000_000L, sequence.durationUs)
    }

    @Test
    fun silentCaptureHasExplicitDurationAndNegativeEndIsClamped() {
        val silent = export(emptyList(), endTimeUs = 2_000_000)
        assertEquals(2_000_000L, silent.durationUs)
        assertTrue(silent.events.isEmpty())
        assertEquals(0L, export(emptyList(), endTimeUs = -1).durationUs)
    }

    @Test
    fun defaultEndingStillClosesUnmatchedNotesAtTheLastEvent() {
        val raw = listOf(event(0, 0x90, 60, 100), event(500_000, 0x90, 64, 100))
        val sequence = MidiFileParser.parse(MidiFileWriter.write("Recording", raw), "Fallback.mid")

        assertEvents(sequence, *(raw + listOf(
            event(500_000, 0x80, 60, 0), event(500_000, 0x80, 64, 0)
        )).toTypedArray())
    }

    @Test
    fun recordingTitlesRoundTripAsUnicode() {
        for (title in listOf("Evening", "Café", "Журавли", "春の歌", "🎹 — Étude")) {
            val sequence = MidiFileParser.parse(MidiFileWriter.write(title, emptyList()), "Fallback.mid")
            assertEquals(title, sequence.title)
        }
    }

    private fun export(events: List<MidiFileWriter.RecordedEvent>, endTimeUs: Long) =
        MidiFileParser.parse(MidiFileWriter.write("Recording", events, endTimeUs), "Fallback.mid")

    private fun event(timeUs: Long, vararg data: Int) =
        MidiFileWriter.RecordedEvent(timeUs, ByteArray(data.size) { data[it].toByte() })

    private fun assertEvents(sequence: MidiFileParser.MidiSequence, vararg expected: MidiFileWriter.RecordedEvent) {
        assertEquals(expected.size, sequence.events.size)
        expected.zip(sequence.events).forEach { (expectedEvent, actualEvent) ->
            assertEquals(expectedEvent.timeUs, actualEvent.timeUs)
            assertArrayEquals(expectedEvent.data, actualEvent.data)
        }
    }
}
