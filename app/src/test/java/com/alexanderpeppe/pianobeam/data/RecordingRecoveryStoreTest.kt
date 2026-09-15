package com.alexanderpeppe.pianobeam.data

import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataOutputStream
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecordingRecoveryStoreTest {
    @get:Rule val directory = TemporaryFolder()
    private val file get() = File(directory.root, "recording.recovery")
    private val recording = PendingRecording("Café 日本語", listOf(
        MidiFileWriter.RecordedEvent(123, byteArrayOf(0x90.toByte(), 60, 100)),
        MidiFileWriter.RecordedEvent(500_123, byteArrayOf(0x80.toByte(), 60, 0))
    ), endTimeUs = 2_000_000)

    @Test
    fun recoveryRoundTripsOriginalTitleTimestampsAndMidiBytes() {
        RecordingRecoveryStore(file).write(recording)
        val recovered = RecordingRecoveryStore(file).read()!!
        assertEquals(recording.title, recovered.title)
        assertEquals(recording.id, recovered.id)
        assertEquals(recording.endTimeUs, recovered.endTimeUs)
        assertEquals(2_000_000L, recovered.durationUs)
        assertEquals(recording.events.map { it.timeUs }, recovered.events.map { it.timeUs })
        recording.events.zip(recovered.events).forEach { (expected, actual) -> assertArrayEquals(expected.data, actual.data) }
        assertArrayEquals(recording.midiBytes(), recovered.midiBytes())
        val exported = MidiFileParser.parse(recovered.midiBytes(), "Recovered.mid")
        assertEquals(2, exported.events.size)
        assertEquals(recording.title, exported.title)
        assertEquals(2_000_000L, exported.durationUs)
    }

    @Test
    fun checkpointAdvancesEndingTimeWithoutAddingCapturedEvents() {
        val store = RecordingRecoveryStore(file)
        store.write(recording)
        store.write(recording.copy(endTimeUs = 4_000_000))

        val recovered = store.read()!!
        assertEquals(4_000_000L, recovered.endTimeUs)
        assertEquals(recording.events.size, recovered.events.size)
        assertEquals(recording.events.map { it.timeUs }, recovered.events.map { it.timeUs })
        assertEquals(4_000_000L, MidiFileParser.parse(recovered.midiBytes(), "Recovered.mid").durationUs)
    }

    @Test
    fun recoveryPreservesRawUnfinishedCaptureAndFinalizesOnlyTheExport() {
        val original = PendingRecording("Held note", listOf(
            MidiFileWriter.RecordedEvent(0, byteArrayOf(0xB3.toByte(), 64, 127)),
            MidiFileWriter.RecordedEvent(0, byteArrayOf(0x93.toByte(), 60, 100))
        ), endTimeUs = 2_000_000)
        val store = RecordingRecoveryStore(file)
        store.write(original)
        val recoveryBytes = file.readBytes()

        val recovered = store.read()!!
        val exported = MidiFileParser.parse(recovered.midiBytes(), "Recovered.mid")
        assertEquals(2, recovered.events.size)
        original.events.zip(recovered.events).forEach { (expected, actual) -> assertArrayEquals(expected.data, actual.data) }
        assertEquals(4, exported.events.size)
        assertEquals(listOf(2_000_000L, 2_000_000L), exported.events.takeLast(2).map { it.timeUs })
        assertArrayEquals(byteArrayOf(0x83.toByte(), 60, 0), exported.events[2].data)
        assertArrayEquals(byteArrayOf(0xB3.toByte(), 64, 0), exported.events[3].data)
        assertArrayEquals(recoveryBytes, file.readBytes())
        assertEquals(2, store.read()!!.events.size)
    }

    @Test
    fun legacyCheckpointFallsBackToLastEventTime() {
        DataOutputStream(file.outputStream()).use { output ->
            output.writeInt(1)
            output.writeUTF(recording.id)
            output.writeUTF(recording.title)
            output.writeInt(recording.events.size)
            recording.events.forEach { event ->
                output.writeLong(event.timeUs)
                output.writeInt(event.data.size)
                output.write(event.data)
            }
        }

        val recovered = RecordingRecoveryStore(file).read()!!
        assertEquals(recording.id, recovered.id)
        assertEquals(recording.title, recovered.title)
        assertEquals(500_123L, recovered.endTimeUs)
        assertEquals(500_123L, recovered.durationUs)
        recording.events.zip(recovered.events).forEach { (expected, actual) -> assertArrayEquals(expected.data, actual.data) }
    }

    @Test
    fun endingTimeNeverTruncatesLaterCapturedEvents() {
        val earlierEnding = recording.copy(endTimeUs = 100_000)
        assertEquals(500_123L, earlierEnding.durationUs)
        RecordingRecoveryStore(file).write(earlierEnding)
        assertEquals(500_123L, RecordingRecoveryStore(file).read()!!.endTimeUs)
    }

    @Test
    fun failedCheckpointPreservesLastCompleteCapture() {
        val store = RecordingRecoveryStore(file)
        store.write(recording)
        val bytes = file.readBytes()
        // DataOutputStream.writeUTF throws IOException after startWrite, without exhausting storage.
        assertThrows(IOException::class.java) { store.write(recording.copy(title = "x".repeat(70_000))) }
        assertArrayEquals(bytes, file.readBytes())
        assertArrayEquals(recording.midiBytes(), RecordingRecoveryStore(file).read()!!.midiBytes())
    }

    @Test
    fun incompleteAtomicWriteRestoresLastCommittedCheckpoint() {
        RecordingRecoveryStore(file).write(recording)
        File("${file.path}.new").writeText("incomplete checkpoint")
        assertArrayEquals(recording.midiBytes(), RecordingRecoveryStore(file).read()!!.midiBytes())
    }

    @Test
    fun corruptRecoveryIsPreservedUntilExplicitDiscard() {
        file.writeText("broken recovery")
        assertThrows(IllegalArgumentException::class.java) { RecordingRecoveryStore(file).read() }
        assertEquals("broken recovery", file.readText())
        RecordingRecoveryStore(file).delete()
        assertNull(RecordingRecoveryStore(file).read())
    }
}
