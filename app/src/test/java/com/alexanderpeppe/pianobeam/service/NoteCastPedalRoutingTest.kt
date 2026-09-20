package com.alexanderpeppe.pianobeam.service

import android.content.Context
import android.media.midi.MidiManager
import android.os.Looper
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppUiState
import com.alexanderpeppe.pianobeam.data.MidiChannelControl
import com.alexanderpeppe.pianobeam.data.PedalOutputMode
import com.alexanderpeppe.pianobeam.data.PlaybackChannelInfo
import com.alexanderpeppe.pianobeam.data.SongChannelAssignments
import com.alexanderpeppe.pianobeam.data.VolumeControlMode
import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import com.alexanderpeppe.pianobeam.midi.MidiPedalFanInState
import com.alexanderpeppe.pianobeam.midi.MidiPlaybackState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
class NoteCastPedalRoutingTest {
    private lateinit var controller: ServiceController<NoteCastService>
    private lateinit var service: NoteCastService
    private lateinit var pedals: MidiPedalFanInState
    private lateinit var roll: Any
    private val defaultSettings = AppSettings(
        volumeControlMode = VolumeControlMode.StandardMidiVolume,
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
        setSettings(defaultSettings)
        pedals = MidiPedalFanInState()
        roll = NoteCastService::class.java.declaredClasses
            .single { it.simpleName == "RollSustainNoteState" }
            .getDeclaredConstructor(NoteCastService::class.java)
            .apply { isAccessible = true }
            .newInstance(service)
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
    }

    @Test
    fun soloedPianoSourceRetainsNotesAndSustainWhenDestinationIsNotSoloedOrIsMuted() {
        loadSequence(midi(0x91, 60, 100), midi(0xB1, 64, 127))
        for (destinationMuted in listOf(false, true)) {
            setSettings(defaultSettings.copy(channelControls = listOf(
                MidiChannelControl(channel = 1, muted = destinationMuted),
                MidiChannelControl(channel = 2, solo = true)
            )))

            assertMessages(event(midi(0x91, 60, 100)), midi(0x90, 60, 100))
            assertMessages(event(midi(0xB1, 64, 127)), midi(0xB0, 64, 127))
            assertMessages(event(midi(0xB1, 64, 0)), midi(0xB0, 64, 0))
        }
    }

    @Test
    fun soloedPianoKeepsSeparatePedalOnlyChannelWithBinaryPedalValues() {
        loadSequence(midi(0x90, 60, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(channelControls = listOf(MidiChannelControl(channel = 1, solo = true))))

        assertMessages(event(midi(0x90, 60, 100)), midi(0x90, 60, 100))
        assertTrue(event(midi(0xB2, 64, 63)).isEmpty())
        assertMessages(event(midi(0xB2, 64, 64)), midi(0xB0, 64, 127))
        assertTrue(event(midi(0xB2, 64, 100)).isEmpty())
        assertMessages(event(midi(0xB2, 64, 63)), midi(0xB0, 64, 0))
    }

    @Test
    fun separatePedalOnlyChannelAlsoKeepsRollSustainNoteOutput() {
        loadSequence(midi(0x91, 60, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(
            pedalOutputMode = PedalOutputMode.StandardControllersAndRollNote18,
            channelControls = listOf(MidiChannelControl(channel = 2, solo = true))
        ))

        assertMessages(event(midi(0xB2, 64, 127)), midi(0xB0, 64, 127), midi(0x90, 18, 127))
        assertMessages(event(midi(0xB2, 64, 0)), midi(0xB0, 64, 0), midi(0x80, 18, 0))
    }

    @Test
    fun explicitlyMutedPedalOnlyChannelDoesNotBypassMute() {
        loadSequence(midi(0x90, 60, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(channelControls = listOf(
            MidiChannelControl(channel = 1, solo = true),
            MidiChannelControl(channel = 3, muted = true)
        )))

        assertMessages(event(midi(0x90, 60, 100)), midi(0x90, 60, 100))
        assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
    }

    @Test
    fun excludedNoteBearingSourceDoesNotAcquirePedalOnlyException() {
        loadSequence(midi(0x90, 60, 100), midi(0x92, 67, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(channelControls = listOf(MidiChannelControl(channel = 1, solo = true))))

        assertTrue(event(midi(0x92, 67, 100)).isEmpty())
        assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
    }

    @Test
    fun unknownSourceDoesNotAcquirePedalOnlyException() {
        loadSequence(midi(0x90, 60, 100))
        setSettings(defaultSettings.copy(channelControls = listOf(MidiChannelControl(channel = 1, solo = true))))

        assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
    }

    @Test
    fun disabledPedalFoldingHonorsSoloEvenWhenNotesAreMerged() {
        loadSequence(midi(0x90, 60, 100), midi(0xB2, 64, 127))
        for (mergeAll in listOf(false, true)) {
            setSettings(defaultSettings.copy(
                foldPedalsIntoPianoChannel = false,
                mergeAllInstrumentsToPianoChannel = mergeAll,
                channelControls = listOf(MidiChannelControl(channel = 1, solo = true))
            ))

            assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
        }
    }

    @Test
    fun pedalOnlyChannelDoesNotFollowSoloedNonPianoOnAnotherOutput() {
        loadSequence(midi(0x90, 60, 100), midi(0xC3, 48), midi(0x93, 67, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(channelControls = listOf(MidiChannelControl(channel = 4, solo = true))))

        assertMessages(event(midi(0x93, 67, 100)), midi(0x93, 67, 100))
        assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
    }

    @Test
    fun mutedPianoCannotKeepExcludedPedalOnlySourceActive() {
        loadSequence(midi(0x90, 60, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(channelControls = listOf(
            MidiChannelControl(channel = 1, solo = true, muted = true)
        )))

        assertTrue(event(midi(0x90, 60, 100)).isEmpty())
        assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
    }

    @Test
    fun pedalOnlyFileCannotUseASoloedProgramOnlyChannelAsAudiblePiano() {
        loadSequence(midi(0xC0, 0), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(channelControls = listOf(MidiChannelControl(channel = 1, solo = true))))

        assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
    }

    @Test
    fun excludedPedalOnlySourceReachesOnlyTheAudibleFoldedPianoOutput() {
        loadSequence(midi(0x90, 60, 100), midi(0x91, 67, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(
            foldChannel2IntoPianoChannel = false,
            channelControls = listOf(MidiChannelControl(channel = 2, solo = true))
        ))

        assertMessages(event(midi(0x91, 67, 100)), midi(0x91, 67, 100))
        assertMessages(event(midi(0xB2, 64, 127)), midi(0xB1, 64, 127))
        assertMessages(event(midi(0xB2, 64, 0)), midi(0xB1, 64, 0))
    }

    @Test
    fun pedalOnlySourceFollowsAnAudibleExplicitlyAssignedPianoDestination() {
        loadSequence(midi(0x90, 60, 100), midi(0xC3, 48), midi(0x93, 67, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(
            songChannelAssignments = listOf(SongChannelAssignments("pedal-routing", mapOf(4 to 1))),
            channelControls = listOf(MidiChannelControl(channel = 4, solo = true))
        ))

        assertMessages(event(midi(0x93, 67, 100)), midi(0x90, 67, 100))
        assertMessages(event(midi(0xB2, 64, 127)), midi(0xB0, 64, 127))
    }

    @Test
    fun soloedPianoAndSeparatePedalsFollowAnExplicitNonDefaultOutput() {
        loadSequence(midi(0x91, 60, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(
            songChannelAssignments = listOf(SongChannelAssignments("pedal-routing", mapOf(2 to 5))),
            channelControls = listOf(MidiChannelControl(channel = 2, solo = true))
        ))

        assertMessages(event(midi(0x91, 60, 100)), midi(0x94, 60, 100))
        assertMessages(event(midi(0xB2, 64, 127)), midi(0xB4, 64, 127))
        assertMessages(event(midi(0xB2, 64, 0)), midi(0xB4, 64, 0))
    }

    @Test
    fun nonPianoSoloDoesNotAcquireSeparatePedalsBySharingAnExcludedPianoOutput() {
        loadSequence(midi(0x90, 60, 100), midi(0xC3, 48), midi(0x93, 67, 100), midi(0xB2, 64, 127))
        setSettings(defaultSettings.copy(
            songChannelAssignments = listOf(SongChannelAssignments("pedal-routing", mapOf(1 to 5, 4 to 5))),
            channelControls = listOf(MidiChannelControl(channel = 4, solo = true))
        ))

        assertMessages(event(midi(0x93, 67, 100)), midi(0x94, 67, 100))
        assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
    }

    @Test
    fun heldPedalMovesBetweenPianoOutputsWhenSoloSelectionChanges() {
        loadSequence(midi(0x90, 60, 100), midi(0x91, 67, 100), midi(0xB2, 64, 127))
        val separatePianos = defaultSettings.copy(foldChannel2IntoPianoChannel = false)
        setSettings(separatePianos.copy(channelControls = listOf(MidiChannelControl(channel = 1, solo = true))))
        assertMessages(event(midi(0xB2, 64, 127)), midi(0xB0, 64, 127))

        setSettings(separatePianos.copy(channelControls = listOf(MidiChannelControl(channel = 2, solo = true))))

        assertMessages(restoredSustain(), midi(0xB0, 64, 0), midi(0xB1, 64, 127))
        assertMessages(event(midi(0xB2, 64, 0)), midi(0xB1, 64, 0))
    }

    @Test
    fun restoringHeldPedalAfterSeekAndMixerChangesUsesCurrentAudibleRoutes() {
        loadSequence(midi(0x90, 60, 100), midi(0xB2, 64, 127))
        val soloPiano = defaultSettings.copy(channelControls = listOf(MidiChannelControl(channel = 1, solo = true)))
        setSettings(soloPiano)
        val sourceState = MidiPlaybackState().apply { accept(midi(0xB2, 64, 100)) }
        method("primePedalFanInState").invoke(service, sourceState, pedals)

        assertMessages(restoredSustain(), midi(0xB0, 64, 127))

        setSettings(soloPiano.copy(channelControls = soloPiano.channelControls + MidiChannelControl(channel = 3, muted = true)))
        assertMessages(restoredSustain(), midi(0xB0, 64, 0))

        setSettings(soloPiano)
        assertMessages(restoredSustain(), midi(0xB0, 64, 127))

        setSettings(defaultSettings)
        assertMessages(restoredSustain(), midi(0xB0, 64, 127))
        assertMessages(event(midi(0xB2, 64, 0)), midi(0xB0, 64, 0))
    }

    private fun loadSequence(vararg data: ByteArray) {
        val sequence = MidiFileParser.parse(MidiFileWriter.write(
            "Pedal routing",
            data.mapIndexed { index, message -> MidiFileWriter.RecordedEvent(index * 100_000L, message) }
        ), "Pedal routing")
        @Suppress("UNCHECKED_CAST")
        val channels = method("playbackChannelInfos").invoke(service, sequence) as List<PlaybackChannelInfo>
        @Suppress("UNCHECKED_CAST")
        val state = field("_state").get(service) as MutableStateFlow<AppUiState>
        state.value = state.value.copy(
            playback = state.value.playback.copy(currentItemId = "pedal-routing"),
            playbackChannels = channels
        )
        field("currentPlaybackPedalOnlyChannels").set(service, sequence.pedalAnalysis.pedalOnlyChannels)
        field("currentPlaybackNoteChannels").set(service, sequence.pedalAnalysis.noteEventCountsByChannel.keys)
    }

    private fun setSettings(settings: AppSettings) {
        field("appSettings").set(service, settings)
    }

    private fun event(data: ByteArray): List<ByteArray> = applyVolume(
        method("playbackMessagesForEvent").invoke(service, data, roll, pedals) as List<*>
    )

    private fun restoredSustain(): List<ByteArray> = applyVolume(
        method("currentPedalStateMessages").invoke(service, roll, pedals) as List<*>
    ).filter { it.size >= 3 && (it[0].toInt() and 0xF0) == 0xB0 && it[1].toInt() == 64 }

    private fun applyVolume(messages: List<*>): List<ByteArray> = messages.mapNotNull { message ->
        method("applyLiveVolume").invoke(service, message) as ByteArray?
    }

    private fun method(name: String) = NoteCastService::class.java.declaredMethods
        .single { it.name == name }.apply { isAccessible = true }

    private fun field(name: String) = NoteCastService::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun assertMessages(actual: List<ByteArray>, vararg expected: ByteArray) {
        assertEquals(expected.map { it.toList() }, actual.map { it.toList() })
    }

    private fun midi(vararg values: Int): ByteArray = values.map(Int::toByte).toByteArray()
}
