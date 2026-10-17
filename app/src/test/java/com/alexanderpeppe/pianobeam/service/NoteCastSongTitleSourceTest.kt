package com.alexanderpeppe.pianobeam.service

import android.content.Context
import android.media.MediaMetadata
import android.media.midi.MidiManager
import android.media.session.MediaSession
import android.os.Looper
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppUiState
import com.alexanderpeppe.pianobeam.data.LastPlaybackSnapshot
import com.alexanderpeppe.pianobeam.data.MidiLibraryItem
import com.alexanderpeppe.pianobeam.data.PlaybackChannelInfo
import com.alexanderpeppe.pianobeam.data.PlaybackMode
import com.alexanderpeppe.pianobeam.data.PlaybackUiState
import com.alexanderpeppe.pianobeam.data.SongTitleSource
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowMediaSession

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [
    NoteCastRecordingTest.TestMidiManager::class,
    NoteCastSongTitleSourceTest.TestMediaSession::class
])
class NoteCastSongTitleSourceTest {
    // Robolectric's MediaController stores its own metadata instead of observing the session.
    // Capture the real service's setMetadata calls at the session boundary.
    @Implements(MediaSession::class)
    class TestMediaSession : ShadowMediaSession() {
        var latestMetadata: MediaMetadata? = null
            private set

        @Implementation
        fun setMetadata(value: MediaMetadata?) {
            latestMetadata = value
        }
    }

    private lateinit var controller: ServiceController<NoteCastService>
    private lateinit var service: NoteCastService
    private val settings = AppSettings()
    private val item = MidiLibraryItem(
        id = "song-1",
        title = "Untitled",
        originalName = "Étude No. 3.MID",
        storedFileName = "song-1.mid",
        durationUs = 120_000_000,
        importedAtMs = 1
    )

    @Before
    fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).setSystemService(
            Context.MIDI_SERVICE, Shadow.newInstanceOf(MidiManager::class.java)
        )
        controller = Robolectric.buildService(NoteCastService::class.java).create()
        service = controller.get()
        await("Timed out loading service") {
            !service.state.value.recording.isRecovering && service.state.value.files.isNotEmpty()
        }
        field("appSettings").set(service, settings)
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
    }

    @Test
    fun changingSourceWhileDisconnectedUpdatesPausedPlaybackAndMediaTitle() {
        val initial = loadPlayback(PlaybackMode.Paused, connected = false)

        service.applySettings(settings.copy(songTitleSource = SongTitleSource.FileName))
        awaitTitle("Étude No. 3")

        assertOnlyTitlesChanged(initial, "Étude No. 3")
    }

    @Test
    fun changingSourceDuringPlaybackPreservesProgressAndCanRestoreTheSavedTitle() {
        val initial = loadPlayback(PlaybackMode.Playing, connected = true)

        service.applySettings(settings.copy(songTitleSource = SongTitleSource.FileName))
        awaitTitle("Étude No. 3")
        assertOnlyTitlesChanged(initial, "Étude No. 3")

        service.applySettings(settings)
        awaitTitle("Untitled")
        assertOnlyTitlesChanged(initial, "Untitled")
    }

    @Test
    fun titleSourceChangePreservesPlaybackWithoutAKnownLibraryItem() {
        val initial = loadPlayback(PlaybackMode.Paused, connected = false, inLibrary = false)

        service.applySettings(settings.copy(songTitleSource = SongTitleSource.FileName))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(initial.playback, service.state.value.playback)
        assertEquals(initial.lastPlayback, service.state.value.lastPlayback)
        assertEquals("Untitled", mediaTitle())
    }

    private fun loadPlayback(mode: PlaybackMode, connected: Boolean, inLibrary: Boolean = true): AppUiState {
        val channels = listOf(PlaybackChannelInfo(channel = 1, instrumentName = "Acoustic Grand Piano"))
        val playback = PlaybackUiState(
            mode = mode,
            currentTitle = item.title,
            currentItemId = item.id,
            playlistName = "Disklavier collection",
            playlistId = "collection-1",
            currentTrackNumber = 3,
            totalTracks = 10,
            progressUs = 17_000_000,
            durationUs = item.durationUs,
            sustainPedalPressed = true
        )
        val lastPlayback = LastPlaybackSnapshot(
            mode = mode,
            title = item.title,
            itemId = item.id,
            playlistName = playback.playlistName,
            playlistId = playback.playlistId,
            currentTrackNumber = playback.currentTrackNumber,
            totalTracks = playback.totalTracks,
            progressUs = playback.progressUs,
            durationUs = playback.durationUs,
            sustainPedalPressed = playback.sustainPedalPressed,
            channels = channels
        )
        val files = if (inLibrary) listOf(item) else emptyList()
        field("libraryFilesById").set(service, files.associateBy { it.id })
        @Suppress("UNCHECKED_CAST")
        val state = field("_state").get(service) as MutableStateFlow<AppUiState>
        state.value = state.value.copy(
            files = files,
            connection = state.value.connection.copy(connected = connected),
            playback = playback,
            playbackChannels = channels,
            lastPlayback = lastPlayback
        )
        NoteCastService::class.java.getDeclaredMethod("updatePlaybackSurfaces", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(service, true)
        return state.value
    }

    private fun assertOnlyTitlesChanged(initial: AppUiState, title: String) {
        val updated = service.state.value
        assertEquals(initial.playback.copy(currentTitle = title), updated.playback)
        assertEquals(initial.lastPlayback.copy(title = title), updated.lastPlayback)
        assertEquals(initial.playbackChannels, updated.playbackChannels)
        assertEquals(initial.files, updated.files)
        assertEquals(title, mediaTitle())
    }

    private fun awaitTitle(title: String) {
        await("Timed out updating playback title") {
            service.state.value.playback.currentTitle == title
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Media session metadata title", title, mediaTitle())
    }

    private fun mediaTitle(): String? {
        val session = field("mediaSession").get(service) as MediaSession
        val shadow = Shadow.extract<TestMediaSession>(session)
        return shadow.latestMetadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
    }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(message, condition())
    }

    private fun field(name: String) = NoteCastService::class.java.getDeclaredField(name).apply { isAccessible = true }
}
