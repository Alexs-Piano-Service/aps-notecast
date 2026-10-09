package com.alexanderpeppe.pianobeam.service

import android.content.Context
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.os.Looper
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppUiState
import com.alexanderpeppe.pianobeam.data.PlaybackChannelInfo
import com.alexanderpeppe.pianobeam.data.VolumeControlMode
import com.alexanderpeppe.pianobeam.data.withSongInstrumentOverride
import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import com.alexanderpeppe.pianobeam.midi.MidiPedalFanInState
import com.alexanderpeppe.pianobeam.midi.MidiSeekIndex
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NoteCastRecordingTest.TestMidiManager::class, NoteCastInstrumentLockTest.TestMidiInputPort::class])
class NoteCastInstrumentLockTest {
    @Implements(MidiInputPort::class)
    class TestMidiInputPort {
        val sent = mutableListOf<ByteArray>()
        @Implementation fun onSend(data: ByteArray, offset: Int, count: Int, timestamp: Long) {
            sent += data.copyOfRange(offset, offset + count)
        }
        @Implementation fun close() = Unit
    }

    private lateinit var controller: ServiceController<NoteCastService>
    private lateinit var service: NoteCastService
    private lateinit var output: TestMidiInputPort
    private val settings = AppSettings(
        lockedInstrumentProgram = 40,
        volumeControlMode = VolumeControlMode.StandardMidiVolume,
        foldChannel2IntoPianoChannel = false,
        velocityScalingEnabled = false
    )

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
        val port = Shadow.newInstanceOf(MidiInputPort::class.java)
        ReflectionHelpers.setField(port, "mMaxMessageSize", 1024)
        output = Shadow.extract(port)
        field("midiInputPort").set(service, port)
        field("appSettings").set(service, settings)
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
    }

    @Test
    fun songStartAndAdvanceUseLockedVoiceDespiteDifferentEmbeddedAndSavedPrograms() {
        field("appSettings").set(service, settings
            .withSongInstrumentOverride("song-a", 4, 8)
            .withSongInstrumentOverride("song-b", 4, 56))
        for ((song, program) in listOf("song-a" to 24, "song-b" to 73)) {
            loadSong(song, midi(0xB3, 0, 5), midi(0xB3, 32, 3), midi(0xC3, program), midi(0x93, 60, 100))
            method("resetSourceChannelState").invoke(service, song)
            output.sent.clear()
            method("sendCurrentProgramSetupForSong").invoke(service, song)
            assertMessages(output.sent, midi(0xB3, 0, 0), midi(0xB3, 32, 0), midi(0xC3, 40))
            assertTrue(event(midi(0xB3, 0, 5)).isEmpty())
            assertTrue(event(midi(0xB3, 32, 3)).isEmpty())
            assertTrue(event(midi(0xC3, program)).isEmpty())
            assertMessages(event(midi(0x93, 60, 100)), midi(0x93, 60, 100))
        }
    }

    @Test
    fun notesOnlySongsReceiveLockedProgramOnEveryMelodicChannel() {
        loadSong("notes-only", *(1..16).map { channel -> midi(0x90 or (channel - 1), 60, 100) }.toTypedArray())
        method("resetSourceChannelState").invoke(service, "notes-only")
        output.sent.clear()
        method("sendCurrentProgramSetupForSong").invoke(service, "notes-only")
        for (channel in 1..16) {
            val program = if (channel == 10) 0 else 40
            assertTrue("Missing program setup on channel $channel", output.sent.any {
                it.contentEquals(midi(0xC0 or (channel - 1), program))
            })
        }
    }

    @Test
    fun seekAndSystemResetRestoreLockedVoiceWhileUnlockRestoresOriginalBankAndProgram() {
        val sequence = loadSong("song", midi(0xB3, 0, 5), midi(0xB3, 32, 3), midi(0xC3, 24), midi(0x93, 60, 100))
        val seekState = MidiSeekIndex(sequence.events).positionAt(sequence.durationUs + 1).state
        method("primeSourceChannelState").invoke(service, "song", seekState)
        output.sent.clear()
        method("sendCurrentProgramSetupForSong").invoke(service, "song")
        assertMessages(output.sent, midi(0xB3, 0, 0), midi(0xB3, 32, 0), midi(0xC3, 40))

        method("applySettingsOnPlaybackThread").invoke(service, settings.copy(lockedInstrumentProgram = null))
        val restoredProgramIndex = output.sent.indexOfLast { it.contentEquals(midi(0xC3, 24)) }
        assertTrue("Original instrument was not restored", restoredProgramIndex >= 2)
        assertMessages(output.sent.subList(restoredProgramIndex - 2, restoredProgramIndex + 1),
            midi(0xB3, 0, 5), midi(0xB3, 32, 3), midi(0xC3, 24))

        method("applySettingsOnPlaybackThread").invoke(service, settings)
        method("trackSourceChannelState").invoke(service, "song", midi(0xF0, 0x7E, 0x7F, 0x09, 0x01, 0xF7))
        output.sent.clear()
        method("sendCurrentProgramSetupForSong").invoke(service, "song")
        assertMessages(output.sent, midi(0xB3, 0, 0), midi(0xB3, 32, 0), midi(0xC3, 40))
    }

    @Test
    fun drumsRetainTheirBankAndKitWhileMelodicChannelsAreLocked() {
        val sequence = loadSong("drums", midi(0xB9, 0, 120), midi(0xC9, 16), midi(0x99, 36, 100))
        method("primeSourceChannelState").invoke(service, "drums", MidiSeekIndex(sequence.events).positionAt(sequence.durationUs + 1).state)
        output.sent.clear()
        method("sendCurrentProgramSetupForSong").invoke(service, "drums")
        assertMessages(output.sent, midi(0xB9, 0, 120), midi(0xB9, 32, 0), midi(0xC9, 16))
        assertMessages(event(midi(0xC9, 24)), midi(0xC9, 24))
        assertMessages(event(midi(0xB9, 0, 120)), midi(0xB9, 0, 120))
        assertMessages(event(midi(0x99, 36, 100)), midi(0x99, 36, 100))
    }

    @Test
    fun liveLockChangeReleasesOldNotesAndUpdatesInstrumentWithoutChangingSavedSongChoice() {
        loadSong("live", midi(0xC3, 0), midi(0x93, 60, 100))
        @Suppress("UNCHECKED_CAST")
        val state = field("_state").get(service) as MutableStateFlow<AppUiState>
        state.value = state.value.copy(connection = state.value.connection.copy(connected = true, address = "midi:1"))
        val unlocked = settings.copy(lockedInstrumentProgram = null).withSongInstrumentOverride("live", 4, 0)
        field("appSettings").set(service, unlocked)
        method("trackPlaybackNoteState").invoke(service, midi(0x90, 60, 100))
        output.sent.clear()
        method("applySettingsOnPlaybackThread").invoke(service, unlocked.copy(lockedInstrumentProgram = 40))
        assertTrue(output.sent.any { it.contentEquals(midi(0x80, 60, 0)) })
        assertTrue(output.sent.any { it.contentEquals(midi(0xC3, 40)) })
        assertMessages(event(midi(0x93, 67, 100)), midi(0x93, 67, 100))
        assertEquals(unlocked.songInstrumentOverrides, (field("appSettings").get(service) as AppSettings).songInstrumentOverrides)
    }

    @Test
    fun mergeAllStillForcesPianoIfBothSettingsArePresent() {
        loadSong("merge", midi(0xC3, 24), midi(0x93, 60, 100))
        field("appSettings").set(service, settings.copy(mergeAllInstrumentsToPianoChannel = true))
        output.sent.clear()
        method("sendCurrentProgramSetupForSong").invoke(service, "merge")
        assertMessages(output.sent, midi(0xB0, 0, 0), midi(0xB0, 32, 0), midi(0xC0, 0))
        assertTrue(event(midi(0xC3, 40)).isEmpty())
        assertMessages(event(midi(0x93, 60, 100)), midi(0x90, 60, 100))
    }

    private fun loadSong(song: String, vararg data: ByteArray): MidiFileParser.MidiSequence {
        val sequence = MidiFileParser.parse(MidiFileWriter.write(
            song, data.mapIndexed { index, message -> MidiFileWriter.RecordedEvent(index * 100_000L, message) }
        ), song)
        @Suppress("UNCHECKED_CAST")
        val channels = method("playbackChannelInfos").invoke(service, sequence) as List<PlaybackChannelInfo>
        @Suppress("UNCHECKED_CAST")
        val state = field("_state").get(service) as MutableStateFlow<AppUiState>
        state.value = state.value.copy(playback = state.value.playback.copy(currentItemId = song), playbackChannels = channels)
        return sequence
    }

    private fun event(data: ByteArray): List<ByteArray> {
        val roll = NoteCastService::class.java.declaredClasses.single { it.simpleName == "RollSustainNoteState" }
            .getDeclaredConstructor(NoteCastService::class.java).apply { isAccessible = true }.newInstance(service)
        val messages = method("playbackMessagesForEvent").invoke(service, data, roll, MidiPedalFanInState()) as List<*>
        return messages.mapNotNull { method("applyLiveVolume").invoke(service, it) as ByteArray? }
    }

    private fun method(name: String) = NoteCastService::class.java.declaredMethods
        .single { it.name == name }.apply { isAccessible = true }
    private fun field(name: String) = NoteCastService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun assertMessages(actual: List<ByteArray>, vararg expected: ByteArray) =
        assertEquals(expected.map { it.toList() }, actual.map { it.toList() })
    private fun midi(vararg values: Int): ByteArray = values.map(Int::toByte).toByteArray()
}
