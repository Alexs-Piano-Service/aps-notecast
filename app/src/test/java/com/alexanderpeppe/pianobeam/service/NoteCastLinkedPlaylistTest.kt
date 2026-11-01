package com.alexanderpeppe.pianobeam.service

import android.content.Context
import android.content.ContentResolver
import android.content.Intent
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.net.Uri
import android.os.Looper
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppUiState
import com.alexanderpeppe.pianobeam.data.LibrarySnapshot
import com.alexanderpeppe.pianobeam.data.MidiLibraryItem
import com.alexanderpeppe.pianobeam.data.MidiPlaylist
import com.alexanderpeppe.pianobeam.data.PlaybackMode
import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import kotlinx.coroutines.Job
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
import org.robolectric.shadows.ShadowContentResolver
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.coroutines.startCoroutine

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [
    NoteCastRecordingTest.TestMidiManager::class,
    NoteCastLinkedPlaylistTest.ReleaseObserverResolver::class
])
class NoteCastLinkedPlaylistTest {
    @Implements(ContentResolver::class)
    class ReleaseObserverResolver : ShadowContentResolver() {
        var onReleaseReadPermission: ((Uri) -> Unit)? = null

        @Implementation
        public override fun releasePersistableUriPermission(uri: Uri, modeFlags: Int) {
            if (modeFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) onReleaseReadPermission?.invoke(uri)
            super.releasePersistableUriPermission(uri, modeFlags)
        }
    }

    private lateinit var controller: ServiceController<NoteCastService>
    private lateinit var service: NoteCastService
    private val sourceUri = Uri.parse("content://playlist-test/documents/original.mid")
    private val linkedItem = MidiLibraryItem(
        id = "linked-song",
        title = "Embedded title",
        originalName = "original.mid",
        storedFileName = "",
        durationUs = 500_000,
        importedAtMs = 2,
        sourceUri = sourceUri.toString()
    )
    private val importedItem = MidiLibraryItem(
        id = "imported-song",
        title = "Library song",
        originalName = "library.mid",
        storedFileName = "library.mid",
        durationUs = 500_000,
        importedAtMs = 1
    )
    private val playlist = MidiPlaylist(
        id = "mixed-playlist",
        name = "Mixed playlist",
        itemIds = listOf(importedItem.id, linkedItem.id),
        createdAtMs = 1
    )

    @Before
    fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).setSystemService(
            Context.MIDI_SERVICE, Shadow.newInstanceOf(MidiManager::class.java)
        )
        controller = Robolectric.buildService(NoteCastService::class.java).create()
        service = controller.get()
        await("Service library and recording recovery must finish") {
            !service.state.value.recording.isRecovering && service.state.value.files.isNotEmpty()
        }
        service.contentResolver.takePersistableUriPermission(sourceUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @After
    fun tearDown() {
        if (::controller.isInitialized) controller.destroy()
    }

    @Test
    fun mixedPlaylistResolvesBothSourcesWithoutAddingLinkedSongsToLibrary() {
        shadowOf(service.contentResolver).registerInputStreamSupplier(sourceUri) {
            midiBytes(note = 60).inputStream()
        }
        publish(LibrarySnapshot(
            files = listOf(importedItem),
            playlists = listOf(playlist),
            linkedFiles = listOf(linkedItem)
        ))
        connectPiano()

        service.playPlaylistFromIndex(playlist.id, 1)

        assertEquals(listOf(importedItem), service.state.value.files)
        assertEquals(listOf(linkedItem), service.state.value.linkedFiles)
        assertEquals(playlist, service.state.value.playlists.single())
        assertEquals(linkedItem.id, service.state.value.playback.currentItemId)
        assertEquals(2, service.state.value.playback.currentTrackNumber)
        assertEquals(2, service.state.value.playback.totalTracks)
    }

    @Test
    fun linkedPlaybackReadsCurrentBytesEveryTimeWithoutProviderModificationMetadata() {
        var bytes = midiBytes(note = 60)
        val readThreads = CopyOnWriteArrayList<Thread>()
        shadowOf(service.contentResolver).registerInputStreamSupplier(sourceUri) {
            readThreads += Thread.currentThread()
            bytes.inputStream()
        }

        val original = preparedSequence(linkedItem)
        bytes = midiBytes(note = 67)
        val changed = preparedSequence(linkedItem)

        assertEquals(listOf(60), noteOns(original))
        assertEquals(listOf(67), noteOns(changed))
        assertEquals("Every playback must reopen a linked source", 2, readThreads.size)
        assertTrue("Provider reads must stay off the main thread",
            readThreads.all { it !== Looper.getMainLooper().thread })
    }

    @Test
    fun missingLinkedFileKeepsPianoConnectedAndRetainsPlaylistTrackForRelinking() {
        val sourceReads = AtomicInteger()
        shadowOf(service.contentResolver).registerInputStreamSupplier(sourceUri) {
            sourceReads.incrementAndGet()
            throw FileNotFoundException("The source was moved")
        }
        publish(LibrarySnapshot(
            files = listOf(importedItem),
            playlists = listOf(playlist),
            linkedFiles = listOf(linkedItem)
        ))
        connectPiano()
        val connection = service.state.value.connection

        service.playPlaylistFromIndex(playlist.id, 1)
        await("Missing source should report a playback error") {
            service.state.value.playback.mode == PlaybackMode.Error
        }

        assertEquals(connection, service.state.value.connection)
        assertEquals(listOf(linkedItem), service.state.value.linkedFiles)
        assertEquals(playlist.itemIds, service.state.value.playlists.single().itemIds)
        assertTrue(linkedItem.id in service.state.value.unavailableLinkedFileIds)
        assertFalse(service.state.value.playback.error.isNullOrBlank())
        assertEquals("Playback should attempt to read the missing source", 1, sourceReads.get())
    }

    @Test
    fun addingAndLocatingDeviceFileKeepsPlaylistIdentityAndRefreshesPlayback() {
        shadowOf(service.contentResolver).registerInputStreamSupplier(sourceUri) {
            midiBytes(note = 60).inputStream()
        }
        service.createPlaylist("Device selection")
        await("Playlist should be created") {
            service.state.value.playlists.any { it.name == "Device selection" }
        }
        val selectedPlaylist = service.state.value.playlists.single { it.name == "Device selection" }
        val importedFiles = service.state.value.files

        service.addDeviceFilesToPlaylist(selectedPlaylist.id, listOf(sourceUri))
        await("Device file should be linked to the playlist") {
            service.state.value.playlists.single { it.id == selectedPlaylist.id }.itemIds.isNotEmpty()
        }
        val original = service.state.value.linkedFiles.single()
        assertEquals(importedFiles, service.state.value.files)
        assertEquals(listOf(60), noteOns(preparedSequence(original)))

        setState(service.state.value.copy(unavailableLinkedFileIds = setOf(original.id)))
        val replacementUri = Uri.parse("content://playlist-test/documents/relocated.mid")
        shadowOf(service.contentResolver).registerInputStreamSupplier(replacementUri) {
            midiBytes(note = 72).inputStream()
        }
        service.locatePlaylistFile(original.id, replacementUri)
        await("Locate file should replace the source and clear its missing status") {
            service.state.value.linkedFiles.single().sourceUri == replacementUri.toString() &&
                original.id !in service.state.value.unavailableLinkedFileIds
        }

        val relocated = service.state.value.linkedFiles.single()
        assertEquals(original.id, relocated.id)
        assertEquals(listOf(original.id),
            service.state.value.playlists.single { it.id == selectedPlaylist.id }.itemIds)
        assertEquals(importedFiles, service.state.value.files)
        assertEquals(listOf(72), noteOns(preparedSequence(relocated)))
    }

    @Test
    fun reselectingExistingDeviceFileClearsMissingStatusWithoutDuplicatingTrack() {
        val sourceReads = AtomicInteger()
        shadowOf(service.contentResolver).registerInputStreamSupplier(sourceUri) {
            sourceReads.incrementAndGet()
            midiBytes(note = 60).inputStream()
        }
        service.createPlaylist("Recovered selection")
        await("Playlist should be created") {
            service.state.value.playlists.any { it.name == "Recovered selection" }
        }
        val selectedPlaylist = service.state.value.playlists.single { it.name == "Recovered selection" }
        service.addDeviceFilesToPlaylist(selectedPlaylist.id, listOf(sourceUri))
        await("Initial source should be linked") { service.state.value.linkedFiles.isNotEmpty() }
        val original = service.state.value.linkedFiles.single()
        val importedFiles = service.state.value.files
        setState(service.state.value.copy(unavailableLinkedFileIds = setOf(original.id)))
        sourceReads.set(0)

        service.addDeviceFilesToPlaylist(selectedPlaylist.id, listOf(sourceUri))
        await("Successful re-selection should clear the missing marker") {
            original.id !in service.state.value.unavailableLinkedFileIds
        }

        assertEquals(1, sourceReads.get())
        assertEquals(listOf(original.id), service.state.value.linkedFiles.map { it.id })
        assertEquals(listOf(original.id),
            service.state.value.playlists.single { it.id == selectedPlaylist.id }.itemIds)
        assertEquals(importedFiles, service.state.value.files)
    }

    @Test
    fun removingQueuedDeviceTrackCancelsPlaybackBeforeReleasingItsLastSourceGrant() {
        // Use a fresh URI so the repository owns its grant and releases it with the last link.
        val queuedUri = Uri.parse("content://playlist-test/documents/queued.mid")
        val sourceReads = AtomicInteger()
        shadowOf(service.contentResolver).registerInputStreamSupplier(queuedUri) {
            sourceReads.incrementAndGet()
            midiBytes(note = 60).inputStream()
        }
        val firstTrack = service.state.value.files.first()
        service.createPlaylist("Active mixed queue", listOf(firstTrack.id))
        await("Playlist should be created") {
            service.state.value.playlists.any { it.name == "Active mixed queue" }
        }
        val selectedPlaylist = service.state.value.playlists.single { it.name == "Active mixed queue" }
        service.addDeviceFilesToPlaylist(selectedPlaylist.id, listOf(queuedUri))
        await("Device track should be queued after the imported track") {
            service.state.value.playlists.single { it.id == selectedPlaylist.id }.itemIds.size == 2
        }
        assertTrue(hasSourceReadGrant(queuedUri))
        sourceReads.set(0)
        connectPiano()
        val connection = service.state.value.connection

        service.playPlaylist(selectedPlaylist.id, shuffled = false)
        assertEquals(firstTrack.id, service.state.value.playback.currentItemId)
        assertEquals(2, service.state.value.playback.totalTracks)
        val queue = field("playbackJob").get(service) as Job
        val queueCancelledAtRelease = AtomicReference<Boolean?>(null)
        Shadow.extract<ReleaseObserverResolver>(service.contentResolver).onReleaseReadPermission = { uri ->
            if (uri == queuedUri) queueCancelledAtRelease.set(queue.isCancelled)
        }

        service.removeFromPlaylist(selectedPlaylist.id, 1)
        assertTrue("Removing a queued device track must cancel the captured queue", queue.isCancelled)
        await("Track removal should stop playback and release the unreferenced source") {
            service.state.value.linkedFiles.isEmpty() && !service.state.value.playback.isActive &&
                !hasSourceReadGrant(queuedUri)
        }

        assertEquals(true, queueCancelledAtRelease.get())
        assertEquals(connection, service.state.value.connection)
        assertEquals(listOf(firstTrack.id),
            service.state.value.playlists.single { it.id == selectedPlaylist.id }.itemIds)
        assertFalse(service.state.value.playback.mode == PlaybackMode.Error)
        assertTrue(service.state.value.unavailableLinkedFileIds.isEmpty())
        assertEquals("The cancelled queue must not open its removed source", 0, sourceReads.get())
    }

    private fun hasSourceReadGrant(uri: Uri): Boolean = service.contentResolver.persistedUriPermissions
        .any { it.uri == uri && it.isReadPermission }

    private fun connectPiano() {
        field("midiInputPort").set(service, Shadow.newInstanceOf(MidiInputPort::class.java))
        setState(service.state.value.copy(connection = service.state.value.connection.copy(
            connected = true,
            connecting = false,
            deviceName = "Test piano",
            address = "midi:42",
            message = "Connected"
        )))
    }

    private fun publish(snapshot: LibrarySnapshot) {
        val prepared = NoteCastService::class.java.getDeclaredMethod(
            "prepareLibrarySnapshot", LibrarySnapshot::class.java
        ).apply { isAccessible = true }.invoke(service, snapshot)
        NoteCastService::class.java.declaredMethods.single { it.name == "publishLibrary" }
            .apply { isAccessible = true }.invoke(service, prepared, "Test playlist ready")
    }

    private fun preparedSequence(item: MidiLibraryItem): MidiFileParser.MidiSequence {
        val completion = AtomicReference<Result<Any>?>(null)
        val load: suspend () -> Any = { loadPreparedSequence(item) }
        load.startCoroutine(object : Continuation<Any> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Any>) { completion.set(result) }
        })
        await("Sequence preparation should finish") { completion.get() != null }
        val prepared = completion.get()!!.getOrThrow()
        return prepared.javaClass.getDeclaredField("sequence").apply { isAccessible = true }
            .get(prepared) as MidiFileParser.MidiSequence
    }

    // Invoke the private suspend boundary without adding a kotlin-reflect dependency.
    private suspend fun loadPreparedSequence(item: MidiLibraryItem): Any =
        suspendCoroutineUninterceptedOrReturn { continuation ->
            try {
                NoteCastService::class.java.getDeclaredMethod(
                    "loadPreparedSequence", MidiLibraryItem::class.java, AppSettings::class.java,
                    Continuation::class.java
                ).apply { isAccessible = true }.invoke(service, item, AppSettings(), continuation)
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        }

    private fun midiBytes(note: Int): ByteArray = MidiFileWriter.write("Embedded title", listOf(
        MidiFileWriter.RecordedEvent(0, byteArrayOf(0x90.toByte(), note.toByte(), 100)),
        MidiFileWriter.RecordedEvent(500_000, byteArrayOf(0x80.toByte(), note.toByte(), 0))
    ))

    private fun noteOns(sequence: MidiFileParser.MidiSequence): List<Int> = sequence.events
        .map { it.data }
        .filter { it.size >= 3 && (it[0].toInt() and 0xf0) == 0x90 && it[2] != 0.toByte() }
        .map { it[1].toInt() and 0xff }

    private fun setState(state: AppUiState) {
        @Suppress("UNCHECKED_CAST")
        val flow = field("_state").get(service) as MutableStateFlow<AppUiState>
        flow.value = state
    }

    private fun field(name: String) = NoteCastService::class.java.getDeclaredField(name)
        .apply { isAccessible = true }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(message, condition())
    }
}
