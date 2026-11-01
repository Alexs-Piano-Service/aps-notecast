package com.alexanderpeppe.pianobeam.service

import android.content.Context
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.os.Looper
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppUiState
import com.alexanderpeppe.pianobeam.data.MidiChannelControl
import com.alexanderpeppe.pianobeam.data.PlaybackChannelInfo
import com.alexanderpeppe.pianobeam.data.VolumeControlMode
import com.alexanderpeppe.pianobeam.data.channelControlsForSong
import com.alexanderpeppe.pianobeam.data.withClearedSongChannelControls
import com.alexanderpeppe.pianobeam.data.withSongChannelAssignment
import com.alexanderpeppe.pianobeam.data.withSongChannelControl
import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import com.alexanderpeppe.pianobeam.midi.MidiPedalFanInState
import com.alexanderpeppe.pianobeam.settings.AppSettingsStore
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NoteCastRecordingTest.TestMidiManager::class, NoteCastSongChannelControlsTest.TestMidiInputPort::class])
class NoteCastSongChannelControlsTest {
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
    private lateinit var pedals: MidiPedalFanInState
    private lateinit var roll: Any
    private val defaultSettings = AppSettings(
        volumeControlMode = VolumeControlMode.LegacyVolumeScaling,
        velocityScalingEnabled = false,
        foldChannel2IntoPianoChannel = false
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
        field("appSettings").set(service, defaultSettings)
        state().value = state().value.copy(
            volumePercent = 100,
            connection = state().value.connection.copy(connected = true, address = "midi:1")
        )
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
    }

    @Test
    fun switchingSongsRestoresTheirOwnVelocitiesAndMutesAfterSettingsReload() {
        val context = RuntimeEnvironment.getApplication()
        AppSettingsStore(context).updateSettings(defaultSettings
            .withSongChannelControl("song-a", MidiChannelControl(3, volumePercent = 25))
            .withSongChannelControl("song-a", MidiChannelControl(4, muted = true))
            .withSongChannelControl("song-b", MidiChannelControl(3, volumePercent = 80)))
        field("appSettings").set(service, AppSettingsStore(context).settings.value)

        for (song in listOf("song-a", "song-b", "song-a", "unsaved")) {
            loadSong(song, midi(0x92, 60, 100), midi(0x93, 67, 100))
            val expectedVelocity = when (song) {
                "song-a" -> 25
                "song-b" -> 80
                else -> 100
            }
            assertMessages(event(midi(0x92, 60, 100)), midi(0x92, 60, expectedVelocity))
            if (song == "song-a") {
                assertTrue(event(midi(0x93, 67, 100)).isEmpty())
                // A saved mute must never suppress a safety note-off.
                assertMessages(event(midi(0x83, 67, 0)), midi(0x83, 67, 0))
            } else {
                assertMessages(event(midi(0x93, 67, 100)), midi(0x93, 67, 100))
            }
        }
    }

    @Test
    fun soloSelectionsRemainWithTheirSong() {
        field("appSettings").set(service, defaultSettings
            .withSongChannelControl("song-a", MidiChannelControl(3, solo = true))
            .withSongChannelControl("song-b", MidiChannelControl(4, solo = true)))

        for (song in listOf("song-a", "song-b", "song-a")) {
            loadSong(song, midi(0x92, 60, 100), midi(0x93, 67, 100))
            val soloMessage = if (song == "song-a") midi(0x92, 60, 100) else midi(0x93, 67, 100)
            val silentMessage = if (song == "song-a") midi(0x93, 67, 100) else midi(0x92, 60, 100)
            assertMessages(event(soloMessage), soloMessage)
            assertTrue(event(silentMessage).isEmpty())
        }
    }

    @Test
    fun songMixControlsInitialAndEmbeddedCc7OnTheAssignedOutput() {
        field("appSettings").set(service, defaultSettings.copy(volumeControlMode = VolumeControlMode.StandardMidiVolume)
            .withSongChannelControl("song-a", MidiChannelControl(3, volumePercent = 25))
            .withSongChannelControl("song-a", MidiChannelControl(4, muted = true))
            .withSongChannelControl("song-b", MidiChannelControl(3, volumePercent = 80))
            .withSongChannelAssignment("song-a", 3, 8)
            .withSongChannelAssignment("song-b", 3, 8))

        for (song in listOf("song-a", "song-b", "song-a")) {
            loadSong(song, midi(0x92, 60, 100), midi(0x93, 67, 100))
            val expectedVolume = if (song == "song-a") 31 else 101
            output.sent.clear()
            method("sendVolumeMessages").invoke(service, 100)
            assertMessages(output.sent,
                midi(0xB7, 7, expectedVolume), midi(0xB3, 7, if (song == "song-a") 0 else 127))
            assertMessages(event(midi(0xB2, 7, 90)), midi(0xB7, 7, expectedVolume))
            assertMessages(event(midi(0x92, 60, 100)), midi(0x97, 60, 100))
        }
    }

    @Test
    fun editingAnotherSongDoesNotInterruptActiveNotesOrSendVolume() {
        val settings = defaultSettings.copy(volumeControlMode = VolumeControlMode.StandardMidiVolume)
            .withSongChannelControl("song-a", MidiChannelControl(3, volumePercent = 50))
        field("appSettings").set(service, settings)
        loadSong("song-a", midi(0x92, 60, 100))
        method("trackPlaybackNoteState").invoke(service, midi(0x92, 60, 100))
        output.sent.clear()

        method("applySettingsOnPlaybackThread").invoke(service,
            settings.withSongChannelControl("song-b", MidiChannelControl(3, muted = true, volumePercent = 10)))

        assertTrue("An inactive song edit sent MIDI to the current song", output.sent.isEmpty())
        assertEquals(1, (method("activePlaybackNotesSnapshot").invoke(service) as List<*>).size)
        assertMessages(event(midi(0xB2, 7, 90)), midi(0xB2, 7, 63))
    }

    @Test
    fun liveSongVolumeUpdatesImmediatelyAndMuteReleasesNotesAndPedals() {
        val settings = defaultSettings.copy(volumeControlMode = VolumeControlMode.StandardMidiVolume)
        field("appSettings").set(service, settings)
        loadSong("song-a", midi(0x92, 60, 100))
        method("trackPlaybackNoteState").invoke(service, midi(0x92, 60, 100))
        method("trackPlaybackNoteState").invoke(service, midi(0xB2, 64, 127))
        output.sent.clear()

        val quieter = settings.withSongChannelControl("song-a", MidiChannelControl(3, volumePercent = 40))
        method("applySettingsOnPlaybackThread").invoke(service, quieter)
        assertMessages(output.sent, midi(0xB2, 7, 50))
        assertEquals(1, (method("activePlaybackNotesSnapshot").invoke(service) as List<*>).size)

        output.sent.clear()
        method("applySettingsOnPlaybackThread").invoke(service,
            quieter.withSongChannelControl("song-a", MidiChannelControl(3, muted = true, volumePercent = 40)))

        assertTrue("Active note was not released", output.sent.any { it.contentEquals(midi(0x82, 60, 0)) })
        assertTrue("Sustain was not released", output.sent.any { it.contentEquals(midi(0xB2, 64, 0)) })
        assertTrue("Muted channel volume was not sent", output.sent.any { it.contentEquals(midi(0xB2, 7, 0)) })
        assertTrue(event(midi(0x92, 67, 100)).isEmpty())
        assertTrue((method("activePlaybackNotesSnapshot").invoke(service) as List<*>).isEmpty())
    }

    @Test
    fun resettingCurrentSongImmediatelyRestoresDefaultVolumeMuteAndSoloWithoutChangingAnotherSong() {
        val settings = defaultSettings.copy(volumeControlMode = VolumeControlMode.StandardMidiVolume)
            .withSongChannelControl("song-a", MidiChannelControl(3, solo = true, volumePercent = 25))
            .withSongChannelControl("song-a", MidiChannelControl(5, muted = true))
            .withSongChannelControl("song-b", MidiChannelControl(3, volumePercent = 80))
            .withSongChannelControl("song-b", MidiChannelControl(5, muted = true))
        field("appSettings").set(service, settings)
        loadSong("song-a", midi(0x92, 60, 100), midi(0x93, 64, 100), midi(0x94, 67, 100))
        assertMessages(event(midi(0xB2, 7, 90)), midi(0xB2, 7, 31))
        assertTrue("Solo did not silence the other channel", event(midi(0x93, 64, 100)).isEmpty())
        assertTrue("Saved mute was not applied", event(midi(0x94, 67, 100)).isEmpty())
        output.sent.clear()

        method("applySettingsOnPlaybackThread").invoke(service, settings.withClearedSongChannelControls("song-a"))

        val volumeMessages = output.sent.filter { data ->
            data.size == 3 && (data[0].toInt() and 0xF0) == 0xB0 && data[1].toInt() == 7
        }
        assertMessages(volumeMessages, midi(0xB2, 7, 127), midi(0xB3, 7, 127), midi(0xB4, 7, 127))
        assertMessages(event(midi(0xB2, 7, 90)), midi(0xB2, 7, 127))
        assertMessages(event(midi(0x92, 60, 100)), midi(0x92, 60, 100))
        assertMessages(event(midi(0x93, 64, 100)), midi(0x93, 64, 100))
        assertMessages(event(midi(0x94, 67, 100)), midi(0x94, 67, 100))
        val resetSettings = field("appSettings").get(service) as AppSettings
        assertEquals(defaultSettings.channelControls, resetSettings.channelControlsForSong("song-a"))
        assertEquals(settings.channelControlsForSong("song-b"), resetSettings.channelControlsForSong("song-b"))

        loadSong("song-b", midi(0x92, 60, 100), midi(0x94, 67, 100))
        assertMessages(event(midi(0xB2, 7, 90)), midi(0xB2, 7, 101))
        assertTrue("Resetting song-a changed song-b's mute", event(midi(0x94, 67, 100)).isEmpty())
    }

    @Test
    fun separatePedalTrackUsesTheCurrentSongsMute() {
        field("appSettings").set(service, defaultSettings
            .withSongChannelControl("song-a", MidiChannelControl(3, muted = true)))

        for (song in listOf("song-a", "song-b", "song-a")) {
            loadSong(song, midi(0x90, 60, 100), midi(0xB2, 64, 127))
            if (song == "song-a") {
                assertTrue(event(midi(0xB2, 64, 127)).isEmpty())
            } else {
                assertMessages(event(midi(0xB2, 64, 127)), midi(0xB0, 64, 127))
                assertMessages(event(midi(0xB2, 64, 0)), midi(0xB0, 64, 0))
            }
        }
    }

    private fun loadSong(song: String, vararg data: ByteArray) {
        val sequence = MidiFileParser.parse(MidiFileWriter.write(
            song, data.mapIndexed { index, message -> MidiFileWriter.RecordedEvent(index * 100_000L, message) }
        ), song)
        @Suppress("UNCHECKED_CAST")
        val channels = method("playbackChannelInfos").invoke(service, sequence) as List<PlaybackChannelInfo>
        state().value = state().value.copy(
            playback = state().value.playback.copy(currentItemId = song),
            playbackChannels = channels
        )
        field("currentPlaybackPedalOnlyChannels").set(service, sequence.pedalAnalysis.pedalOnlyChannels)
        field("currentPlaybackNoteChannels").set(service, sequence.pedalAnalysis.noteEventCountsByChannel.keys)
        pedals = MidiPedalFanInState()
        roll = NoteCastService::class.java.declaredClasses.single { it.simpleName == "RollSustainNoteState" }
            .getDeclaredConstructor(NoteCastService::class.java).apply { isAccessible = true }.newInstance(service)
    }

    private fun event(data: ByteArray): List<ByteArray> {
        val messages = method("playbackMessagesForEvent").invoke(service, data, roll, pedals) as List<*>
        return messages.mapNotNull { method("applyLiveVolume").invoke(service, it) as ByteArray? }
    }

    @Suppress("UNCHECKED_CAST")
    private fun state() = field("_state").get(service) as MutableStateFlow<AppUiState>
    private fun method(name: String) = NoteCastService::class.java.declaredMethods
        .single { it.name == name }.apply { isAccessible = true }
    private fun field(name: String) = NoteCastService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun assertMessages(actual: List<ByteArray>, vararg expected: ByteArray) =
        assertEquals(expected.map { it.toList() }, actual.map { it.toList() })
    private fun midi(vararg values: Int): ByteArray = values.map(Int::toByte).toByteArray()
}
