package com.alexanderpeppe.pianobeam.testing

import android.content.Context
import android.content.pm.ProviderInfo
import android.media.midi.MidiManager
import android.os.Looper
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppThemeMode
import com.alexanderpeppe.pianobeam.data.AppUiState
import com.alexanderpeppe.pianobeam.data.LastPlaybackSnapshot
import com.alexanderpeppe.pianobeam.data.PedalValueMode
import com.alexanderpeppe.pianobeam.data.PlaybackMode
import com.alexanderpeppe.pianobeam.data.RecordingUiState
import com.alexanderpeppe.pianobeam.data.SongChannelAssignments
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import com.alexanderpeppe.pianobeam.service.NoteCastRecordingTest
import com.alexanderpeppe.pianobeam.service.NoteCastService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Exercises real service cleanup and settings application; only MIDI device discovery is stubbed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NoteCastRecordingTest.TestMidiManager::class])
class HardwareTestSessionTest {
    private lateinit var controller: ServiceController<NoteCastService>
    private lateinit var service: NoteCastService
    private lateinit var provider: HardwareTestProvider
    private val executor = Executors.newSingleThreadExecutor()
    private var token: String? = null
    private val originalSettings = AppSettings(
        themeMode = AppThemeMode.Dark, tempoPercent = 92, transposeSemitones = 3,
        pedalValueMode = PedalValueMode.Continuous,
        songChannelAssignments = listOf(SongChannelAssignments("real-library-song", mapOf(2 to 7)))
    )
    private val originalLastPlayback = LastPlaybackSnapshot(
        mode = PlaybackMode.Paused, title = "My existing song", itemId = "real-library-song",
        progressUs = 123_000, durationUs = 1_000_000
    )

    @Before fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context).setSystemService(Context.MIDI_SERVICE, Shadow.newInstanceOf(MidiManager::class.java))
        controller = Robolectric.buildService(NoteCastService::class.java).create()
        service = controller.get()
        pumpUntil { !service.state.value.recording.isRecovering }
        pumpUntil { service.state.value.files.isNotEmpty() || service.state.value.libraryError != null }
        assertNull(service.state.value.libraryError)
        service.applySettings(originalSettings)
        service.setVolume(67)
        state().value = state().value.copy(
            connection = service.state.value.connection.copy(connected = true, address = "midi:123", deviceName = "Test MIDI"),
            lastPlayback = originalLastPlayback
        )
        provider = HardwareTestProvider()
        provider.attachInfo(context, ProviderInfo().apply {
            authority = "com.alexanderpeppe.notecast.hardwaretest"
            exported = true
            readPermission = "android.permission.DUMP"
            writePermission = "android.permission.DUMP"
        })
    }

    @After fun tearDown() {
        if (::provider.isInitialized) {
            if (token != null) runCatching { command("end") }
            provider.shutdown()
        }
        executor.shutdownNow()
        if (::controller.isInitialized) controller.destroy()
    }

    @Test fun endRestoresSettingsVolumeAndLastPlaybackAndDeletesTemporaryFixtures() {
        val originalLibrary = service.state.value.files
        token = command("begin").getString("token")
        val bytes = MidiFileWriter.write("Session fixture", listOf(
            MidiFileWriter.RecordedEvent(0, byteArrayOf(0x90.toByte(), 60, 70)),
            MidiFileWriter.RecordedEvent(250_000, byteArrayOf(0x80.toByte(), 60, 0))
        ), endTimeUs = 500_000)
        val loaded = command("load", JSONObject().put("name", "fixture.mid")
            .put("midiBase64", Base64.getEncoder().encodeToString(bytes)))
        val itemId = loaded.getString("itemId")
        val file = requireNotNull(HardwareTestHooks.playbackFile(itemId))
        assertTrue(file.isFile)
        assertArrayEquals(bytes, file.readBytes())

        command("settings", JSONObject().put("settings", JSONObject()
            .put("tempoPercent", 140).put("transposeSemitones", -5)
            .put("pedalValueMode", "binary")
            .put("songChannelAssignments", JSONArray().put(JSONObject().put("songId", itemId)
                .put("outputChannels", JSONObject().put("2", 6))))).put("volumePercent", 31))
        assertEquals(140, service.hardwareTestSettings().tempoPercent)
        assertEquals(2, service.hardwareTestSettings().songChannelAssignments.size)
        assertEquals(31, service.state.value.volumePercent)
        // Normal playback replaces this panel with a fixture; session cleanup must restore it.
        state().value = state().value.copy(lastPlayback = LastPlaybackSnapshot(title = "fixture", itemId = itemId))
        HardwareTestHooks.recordSend(byteArrayOf(0xB0.toByte(), 64, 0), 0)
        assertEquals(1, HardwareTestHooks.trace.page(0, 10).getJSONArray("records").length())

        val ended = command("end")
        token = null
        assertFalse(ended.getBoolean("sessionActive"))
        assertEquals("Idle", ended.getString("mode"))
        assertEquals(originalSettings, service.hardwareTestSettings())
        assertEquals(67, service.state.value.volumePercent)
        assertEquals(originalLastPlayback, service.state.value.lastPlayback)
        assertEquals(originalLibrary, service.state.value.files)
        assertFalse(file.exists())
        assertFalse(requireNotNull(file.parentFile).exists())
        assertNull(HardwareTestHooks.playbackFile(itemId))
        val traceAfterEnd = HardwareTestHooks.trace.metadata()
        HardwareTestHooks.recordSend(byteArrayOf(0xB0.toByte(), 64, 127), 0)
        assertEquals("Trace must stop when a session ends", traceAfterEnd, HardwareTestHooks.trace.metadata())
    }

    @Test fun invalidSettingsAreAtomicAndSessionStillRestoresAfterFailure() {
        token = command("begin").getString("token")
        command("settings", JSONObject().put("settings", JSONObject().put("tempoPercent", 110)).put("volumePercent", 22))
        val beforeInvalid = service.hardwareTestSettings()
        val failure = executor.submit(Callable {
            runBlocking {
                runCatching {
                    provider.execute(JSONObject().put("command", "settings").put("token", token)
                        .put("settings", JSONObject().put("tempoPercent", 125).put("transposeSemitones", 99)), service)
                }.exceptionOrNull()
            }
        })
        pumpUntil { failure.isDone }
        assertTrue(failure.get(1, TimeUnit.SECONDS) is IllegalArgumentException)
        assertEquals(beforeInvalid, service.hardwareTestSettings())
        assertEquals(22, service.state.value.volumePercent)
        command("end")
        token = null
        assertEquals(originalSettings, service.hardwareTestSettings())
        assertEquals(67, service.state.value.volumePercent)
    }

    @Test fun recordingCommandsCannotReadOrCancelAnUnownedTake() {
        token = command("begin").getString("token")
        val recording = RecordingUiState(isRecording = true, title = "Unowned take", eventCount = 2)
        state().value = state().value.copy(recording = recording)
        for (name in listOf("record-start", "record-snapshot", "record-cancel")) {
            assertThrows(ExecutionException::class.java) { command(name) }
            assertEquals(recording, service.state.value.recording)
        }
        command("end")
        token = null
        assertEquals(recording, service.state.value.recording)
        service.cancelRecording()
        pumpUntil { !service.state.value.recording.isSaving }
    }

    @Test fun beginRejectsExistingActiveAndPendingRecordings() {
        for (recording in listOf(RecordingUiState(isRecording = true), RecordingUiState(hasPendingRecording = true))) {
            state().value = state().value.copy(recording = recording)
            assertThrows(ExecutionException::class.java) { command("begin") }
            assertEquals(recording, service.state.value.recording)
            assertEquals(originalSettings, service.hardwareTestSettings())
        }
        state().value = state().value.copy(recording = RecordingUiState())
    }

    @Test fun failedRecordingStartStillRestoresSettingsAndLeavesNoPendingTake() {
        token = command("begin").getString("token")
        // Connected UI state alone cannot start recording: this stub has no MIDI input port.
        assertThrows(ExecutionException::class.java) { command("record-start") }
        command("end")
        token = null
        assertEquals(originalSettings, service.hardwareTestSettings())
        assertFalse(service.state.value.recording.needsService)
        assertFalse(service.state.value.recording.hasPendingRecording)
        assertFalse(java.io.File(service.noBackupFilesDir, "recording.recovery").exists())
    }

    @Test fun replacingATestTakePreventsStaleCommandsAndSessionCleanupFromCancellingTheNewTake() {
        token = command("begin").getString("token")
        // Simulate the UI ending the fixture take and starting a new recording.
        val session = HardwareTestProvider::class.java.getDeclaredField("session")
            .apply { isAccessible = true }.get(provider)!!
        session.javaClass.getDeclaredField("ownedRecordingId")
            .apply { isAccessible = true }.set(session, "ended-fixture-take")
        NoteCastService::class.java.getDeclaredField("recordingId")
            .apply { isAccessible = true }.set(service, "new-user-take")
        val recording = RecordingUiState(isRecording = true, title = "Keep this take", eventCount = 1)
        state().value = state().value.copy(recording = recording)
        @Suppress("UNCHECKED_CAST")
        val events = NoteCastService::class.java.getDeclaredField("recordingEvents")
            .apply { isAccessible = true }.get(service) as MutableList<MidiFileWriter.RecordedEvent>
        val note = MidiFileWriter.RecordedEvent(0, byteArrayOf(0x90.toByte(), 60, 70))
        events.add(note)

        for (name in listOf("record-snapshot", "record-cancel", "end")) {
            assertThrows(ExecutionException::class.java) { command(name) }
            assertEquals(recording, service.state.value.recording)
            assertEquals(listOf(note), events)
        }
        token = null
        assertFalse(command("status").getBoolean("sessionActive"))
        assertEquals(originalSettings, service.hardwareTestSettings())
        service.cancelRecording()
        pumpUntil { !service.state.value.recording.isSaving }
    }

    private fun command(name: String, fields: JSONObject = JSONObject()): JSONObject {
        fields.put("command", name)
        token?.let { fields.put("token", it) }
        val future: Future<JSONObject> = executor.submit(Callable { runBlocking { provider.execute(fields, service) } })
        pumpUntil { future.isDone }
        return future.get(1, TimeUnit.SECONDS)
    }

    private fun pumpUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for service command", done())
    }

    @Suppress("UNCHECKED_CAST")
    private fun state(): MutableStateFlow<AppUiState> = NoteCastService::class.java.getDeclaredField("_state")
        .apply { isAccessible = true }.get(service) as MutableStateFlow<AppUiState>
}
