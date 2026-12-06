package com.alexanderpeppe.pianobeam.service

import android.content.Context
import android.media.midi.MidiManager
import android.os.Looper
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.PedalOutputMode
import com.alexanderpeppe.pianobeam.midi.MidiPedalFanInState
import com.alexanderpeppe.pianobeam.midi.MidiSourceNoteLedger
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NoteCastRecordingTest.TestMidiManager::class])
class NoteCastPlaybackResetTest {
    private lateinit var controller: ServiceController<NoteCastService>
    private lateinit var service: NoteCastService
    private val resets = listOf(
        midi(0xF0, 0x7E, 0x7F, 0x09, 0x01, 0xF7),
        midi(0xF0, 0x7E, 0x7F, 0x09, 0x03, 0xF7),
        midi(0xF0, 0x41, 0x10, 0x42, 0x12, 0x40, 0x00, 0x7F, 0x00, 0x41, 0xF7),
        midi(0xF0, 0x43, 0x10, 0x4C, 0x00, 0x00, 0x7E, 0x00, 0xF7)
    )
    private val gmModeOff = midi(0xF0, 0x7E, 0x7F, 0x09, 0x02, 0xF7)

    @Before
    fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).setSystemService(
            Context.MIDI_SERVICE, Shadow.newInstanceOf(MidiManager::class.java)
        )
        controller = Robolectric.buildService(NoteCastService::class.java).create()
        service = controller.get()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (service.state.value.recording.isRecovering && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("Timed out loading service recovery state", service.state.value.recording.isRecovering)
        field("appSettings").set(service, AppSettings(
            acousticPianoInputChannel = 3,
            mergeAllInstrumentsToPianoChannel = true,
            foldPedalsIntoPianoChannel = false,
            pedalOutputMode = PedalOutputMode.StandardControllersAndRollNote18
        ))
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
    }

    @Test
    fun resetsClearMergedPedalsRollNoteLatchAndSourceVoices() {
        resets.forEach { reset ->
            val pedals = MidiPedalFanInState()
            val roll = newRollState()
            assertMessages(messages(midi(0xB3, 64, 127), roll, pedals), midi(0xB2, 64, 127), midi(0x92, 18, 127))
            assertTrue(messages(midi(0xB4, 64, 127), roll, pedals).isEmpty())
            val ledger = field("sourceNoteLedger").get(service) as MidiSourceNoteLedger
            ledger.recordNoteOn(sourceChannel = 4, note = 60, outputChannel = 3)
            ledger.primeSilentNoteOn(sourceChannel = 4, note = 61)

            assertMessages(messages(reset, roll, pedals), reset)

            assertEquals(0, pedals.rawValue(4, 64))
            assertEquals(0, pedals.rawValue(5, 64))
            assertNull(ledger.consumeNoteOff(4, 60))
            // A pre-reset silent voice must not swallow a new voice's matching release.
            ledger.recordNoteOn(sourceChannel = 4, note = 61, outputChannel = 3)
            assertEquals(3, ledger.consumeNoteOff(4, 61))
            assertMessages(messages(midi(0xB3, 64, 127), roll, pedals), midi(0xB2, 64, 127), midi(0x92, 18, 127))
            // The old channel-5 press cannot keep the merged pedal down after this release.
            assertMessages(messages(midi(0xB3, 64, 0), roll, pedals), midi(0xB2, 64, 0), midi(0x82, 18, 0))
        }
    }

    @Test
    fun transmittedResetsClearTrackedNotesAndPedalUiOnEveryChannel() {
        resets.forEach { reset ->
            track(midi(0x93, 60, 100))
            track(midi(0x97, 67, 100))
            track(midi(0xB3, 64, 127))
            track(midi(0xB7, 64, 127))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, activeNotes().size)
            assertTrue(service.state.value.playback.sustainPedalPressed)

            track(reset)
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(activeNotes().isEmpty())
            assertFalse(service.state.value.playback.sustainPedalPressed)
        }
    }

    @Test
    fun unsupportedSysExPreservesPedalRoutingSourceVoicesAndTrackedState() {
        val pedals = MidiPedalFanInState()
        val roll = newRollState()
        messages(midi(0xB3, 64, 127), roll, pedals)
        messages(midi(0xB4, 64, 127), roll, pedals)
        val ledger = field("sourceNoteLedger").get(service) as MidiSourceNoteLedger
        ledger.recordNoteOn(sourceChannel = 4, note = 60, outputChannel = 3)
        track(midi(0x92, 60, 100))
        track(midi(0xB2, 64, 127))

        assertMessages(messages(gmModeOff, roll, pedals), gmModeOff)
        track(gmModeOff)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(127, pedals.rawValue(4, 64))
        assertEquals(127, pedals.rawValue(5, 64))
        assertEquals(3, ledger.consumeNoteOff(4, 60))
        assertEquals(1, activeNotes().size)
        assertTrue(service.state.value.playback.sustainPedalPressed)
        assertTrue(messages(midi(0xB3, 64, 0), roll, pedals).isEmpty())
        assertMessages(messages(midi(0xB4, 64, 0), roll, pedals), midi(0xB2, 64, 0), midi(0x82, 18, 0))
    }

    @Test
    fun recognizedResetsAreProcessedAtTheirPlaybackTime() {
        val method = NoteCastService::class.java.getDeclaredMethod("scheduleAheadNsForEvent", ByteArray::class.java)
            .apply { isAccessible = true }
        resets.forEach { reset -> assertEquals(0L, method.invoke(service, reset)) }
        assertTrue(method.invoke(service, gmModeOff) as Long > 0L)
    }

    @Test
    fun repeatedReleasedNotesDoNotAccumulateAnUnboundedCleanupBurst() {
        repeat(100) {
            track(midi(0x90, 60, 80))
            track(midi(0x80, 60, 0))
        }
        val notes = activeNotes()
        assertEquals(1, notes.size)
        assertEquals("Retain one safety release, not the entire song's note-on history", 1, noteCount(notes.single()!!))
    }

    @Test
    fun cleanupPreservesPeakOverlappingVoicesButDoesNotSumSuccessiveStacks() {
        repeat(20) {
            repeat(3) { track(midi(0x90, 60, 80)) }
            track(midi(0x80, 60, 0))
            repeat(2) { track(midi(0x90, 60, 0)) }
        }
        assertEquals(3, noteCount(activeNotes().single()!!))
        track(midi(0xB0, 123, 0))
        assertTrue(activeNotes().isEmpty())
        track(midi(0x90, 60, 80))
        assertEquals(1, noteCount(activeNotes().single()!!))
    }

    private fun noteCount(note: Any): Int = note.javaClass.getDeclaredField("count")
        .apply { isAccessible = true }.getInt(note)

    private fun messages(data: ByteArray, roll: Any, pedals: MidiPedalFanInState): List<ByteArray> {
        val method = NoteCastService::class.java.declaredMethods.single { it.name == "playbackMessagesForEvent" }
            .apply { isAccessible = true }
        return (method.invoke(service, data, roll, pedals) as List<*>).map { message ->
            requireNotNull(message).javaClass.getDeclaredField("data").apply { isAccessible = true }.get(message) as ByteArray
        }
    }

    private fun newRollState(): Any = NoteCastService::class.java.declaredClasses
        .single { it.simpleName == "RollSustainNoteState" }
        .getDeclaredConstructor(NoteCastService::class.java)
        .apply { isAccessible = true }
        .newInstance(service)

    private fun track(data: ByteArray) {
        NoteCastService::class.java.getDeclaredMethod("trackPlaybackNoteState", ByteArray::class.java)
            .apply { isAccessible = true }.invoke(service, data)
    }

    private fun activeNotes(): List<*> = NoteCastService::class.java.getDeclaredMethod("activePlaybackNotesSnapshot")
        .apply { isAccessible = true }.invoke(service) as List<*>

    private fun field(name: String) = NoteCastService::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun assertMessages(actual: List<ByteArray>, vararg expected: ByteArray) {
        assertEquals(expected.map { it.toList() }, actual.map { it.toList() })
    }

    private fun midi(vararg values: Int): ByteArray = values.map(Int::toByte).toByteArray()
}
