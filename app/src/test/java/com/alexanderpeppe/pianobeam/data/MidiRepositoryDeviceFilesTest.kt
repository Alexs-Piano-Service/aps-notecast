package com.alexanderpeppe.pianobeam.data

import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [MidiRepositoryDeviceFilesTest.PermissionResolverShadow::class])
class MidiRepositoryDeviceFilesTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context by lazy {
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = temporaryFolder.root
        }
    }
    private val resolver get() = context.contentResolver
    private val metadata get() = File(context.filesDir, "library.json")
    private val midiDirectory get() = File(context.filesDir, "midi")
    private val midiBytes = MidiFileWriter.write("Embedded title", listOf(
        MidiFileWriter.RecordedEvent(0, byteArrayOf(0x90.toByte(), 60, 100)),
        MidiFileWriter.RecordedEvent(500_000, byteArrayOf(0x80.toByte(), 60, 0))
    ))

    @Implements(ContentResolver::class)
    class PermissionResolverShadow : ShadowContentResolver() {
        @Implementation
        public override fun takePersistableUriPermission(uri: Uri, modeFlags: Int) {
            if (uri.authority == "no-permission") throw SecurityException("No persistable grant")
            if (uri.authority == "transient-only") return
            super.takePersistableUriPermission(uri, modeFlags)
        }
    }

    @Test
    fun demoInitializationRetainsDeviceSongsAddedToTheSamplePlaylist() {
        val repository = MidiRepository(context)
        val initial = repository.ensureDemoMidi()
        val playlist = initial.playlists.single()
        val uri = document("Sample addition.mid")
        val item = repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri)).value.single()
        repository.movePlaylistItem(playlist.id, 2, -1)
        repository.movePlaylistItem(playlist.id, 1, -1)
        repository.renamePlaylist(playlist.id, "My starting playlist")
        val beforeRestart = repository.load()

        val reloaded = MidiRepository(context).ensureDemoMidi()
        assertEquals(listOf(item.id) + playlist.itemIds, reloaded.playlists.single().itemIds)
        assertEquals(beforeRestart.playlists, reloaded.playlists)
        assertEquals(listOf(item), reloaded.linkedFiles)
        assertTrue(hasReadPermission(uri))
        assertEquals(initial.files, reloaded.files)
    }

    @Test
    fun selectionPersistsReferencesWithoutCopyingBytesOrGrowingImportedLibrary() {
        val repository = MidiRepository(context)
        val imported = repository.importMidiBytes(midiBytes, "Library song.mid").value
        val playlist = repository.createPlaylist("Device songs").value
        val uri = document("Converted_Disklavier.mid")
        val result = repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri))
        val item = result.value.single()

        assertEquals(listOf(imported), result.snapshot.files)
        assertEquals(listOf(item), result.snapshot.linkedFiles)
        assertEquals(listOf(item.id), result.snapshot.playlists.single().itemIds)
        assertEquals("Embedded title", item.title)
        assertEquals("Converted_Disklavier.mid", item.originalName)
        assertEquals(uri.toString(), item.sourceUri)
        assertEquals("", item.storedFileName)
        assertTrue(item.durationUs > 0L)
        assertEquals(listOf(imported.storedFileName), midiDirectory.listFiles()!!.map { it.name })
        assertArrayEquals(midiBytes, repository.readMidiBytes(item))
        assertTrue(hasReadPermission(uri))
        assertFalse(JSONObject(metadata.readText()).getJSONArray("linkedFiles").getJSONObject(0).has("contentBase64"))

        val reloaded = MidiRepository(context)
        assertEquals(result.snapshot, reloaded.load())
        assertArrayEquals(midiBytes, reloaded.readMidiBytes(reloaded.load().linkedFiles.single()))
    }

    @Test
    fun repeatedSelectionsShareOneLinkAndCleanupWaitsUntilLastPlaylistReference() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("First").value
        val uri = document("Song.mid")
        val item = repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri, uri)).value.single()
        assertTrue(repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri)).value.isEmpty())
        val second = repository.createPlaylist("Second").value
        assertEquals(item.id, repository.addDeviceFilesToPlaylist(second.id, listOf(uri)).value.single().id)
        val clone = repository.duplicatePlaylist(playlist.id).value!!
        assertEquals(listOf(item.id), clone.itemIds)
        assertEquals(1, repository.load().linkedFiles.size)

        repository.deletePlaylist(playlist.id)
        repository.removeFromPlaylist(second.id, 0)
        assertTrue(hasReadPermission(uri))
        assertEquals(listOf(item.id), repository.load().linkedFiles.map { it.id })
        val final = MidiRepository(context).deletePlaylist(clone.id)
        assertTrue(final.linkedFiles.isEmpty())
        assertFalse(hasReadPermission(uri))
        assertTrue(shadowOf(resolver).deletedUris.isEmpty())
        assertEquals(0, midiDirectory.listFiles()!!.size)
    }

    @Test
    fun removingLinksPreservesReadPermissionsThatAlreadyExisted() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val uri = document("Song.mid")
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri))

        MidiRepository(context).purgeLibrary()
        assertTrue(hasReadPermission(uri))
        assertTrue(shadowOf(resolver).deletedUris.isEmpty())
    }

    @Test
    fun relinkingPreservesEditedTitleIdentityAndEveryPlaylistPosition() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val oldUri = document("Original.mid")
        val otherUri = document("Other.mid")
        val selected = repository.addDeviceFilesToPlaylist(playlist.id, listOf(oldUri, otherUri)).value
        val item = selected.first()
        repository.renameFile(item.id, "My title")
        repository.addToPlaylist(playlist.id, item.id)
        repository.duplicatePlaylist(playlist.id)
        val before = repository.load()
        val replacementUri = document("Moved song.mid")
        val after = repository.relinkPlaylistFile(item.id, replacementUri)
        val replacement = after.linkedFiles.single { it.id == item.id }

        assertEquals(before.playlists, after.playlists)
        assertEquals("My title", replacement.title)
        assertEquals("Moved song.mid", replacement.originalName)
        assertEquals(replacementUri.toString(), replacement.sourceUri)
        assertFalse(hasReadPermission(oldUri))
        assertTrue(hasReadPermission(replacementUri))
        assertArrayEquals(midiBytes, repository.readMidiBytes(replacement))
        assertEquals(after, MidiRepository(context).load())
        assertEquals(0, midiDirectory.listFiles()!!.size)
    }

    @Test
    fun failedRelinkLeavesOriginalMetadataPositionsAndAccessIntact() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val originalUri = document("Original.mid")
        val added = repository.addDeviceFilesToPlaylist(playlist.id, listOf(originalUri))
        val before = metadata.readBytes()
        val invalidUri = document("Invalid.mid", byteArrayOf(1, 2, 3))

        assertThrows(IllegalArgumentException::class.java) {
            repository.relinkPlaylistFile(added.value.single().id, invalidUri)
        }
        assertEquals(added.snapshot, repository.load())
        assertArrayEquals(before, metadata.readBytes())
        assertTrue(hasReadPermission(originalUri))
        assertFalse(hasReadPermission(invalidUri))
        assertArrayEquals(midiBytes, repository.readMidiBytes(added.value.single()))
    }

    @Test
    fun invalidBatchRollsBackEveryLinkAndOnlyNewPermissions() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val existingUri = document("Existing.mid")
        resolver.takePersistableUriPermission(existingUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val newUri = document("New.mid")
        val corruptUri = document("Not MIDI.mid", byteArrayOf(0x50, 0x4b, 3, 4))
        val before = metadata.readBytes()

        assertThrows(IllegalArgumentException::class.java) {
            repository.addDeviceFilesToPlaylist(playlist.id, listOf(existingUri, newUri, corruptUri))
        }
        assertArrayEquals(before, metadata.readBytes())
        assertTrue(repository.load().linkedFiles.isEmpty())
        assertTrue(repository.load().playlists.single().itemIds.isEmpty())
        assertTrue(hasReadPermission(existingUri))
        assertFalse(hasReadPermission(newUri))
        assertFalse(hasReadPermission(corruptUri))
        assertEquals(0, midiDirectory.listFiles()!!.size)
    }

    @Test
    fun missingPersistentGrantAndNonContentUrisCannotCreateLinks() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val uris = listOf(
            document("Song.mid", authority = "no-permission"),
            document("Song.mid", authority = "transient-only"),
            Uri.fromFile(File(context.filesDir, "song.mid")),
            Uri.EMPTY
        )
        uris.forEach { uri ->
            assertThrows(IllegalArgumentException::class.java) {
                repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri))
            }
            assertTrue(repository.load().linkedFiles.isEmpty())
        }
    }

    @Test
    fun failedMetadataCommitRollsBackNewLinksAndGrants() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val before = metadata.readBytes()
        val uri = document("Song.mid")
        File(context.filesDir, "library.json.new").apply { mkdirs() }.resolve("blocker").writeText("block write")

        assertThrows(IOException::class.java) { repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri)) }
        assertArrayEquals(before, metadata.readBytes())
        assertTrue(repository.load().linkedFiles.isEmpty())
        assertFalse(hasReadPermission(uri))
        assertEquals(0, midiDirectory.listFiles()!!.size)
    }

    @Test
    fun missingSourceHasDistinctFailureAndKeepsPlaylistEntryForRepair() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val uri = document("Song.mid")
        val item = repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri)).value.single()
        shadowOf(resolver).registerInputStreamSupplier(uri) { throw FileNotFoundException("Moved") }

        val error = assertThrows(MidiRepository.LinkedMidiUnavailableException::class.java) { repository.readMidiBytes(item) }
        assertEquals(item.id, error.itemId)
        assertTrue(error.cause is FileNotFoundException)
        assertEquals(listOf(item.id), MidiRepository(context).load().playlists.single().itemIds)
        resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertThrows(MidiRepository.LinkedMidiUnavailableException::class.java) { repository.readMidiBytes(item) }
    }

    @Test
    fun backupKeepsReferencesAndMissingSourcePositionsWithoutCopyingBytesOrGrants() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val uri = document("Song.mid")
        val item = repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri)).value.single()
        val backup = repository.exportBackupJson()
        val root = JSONObject(backup)
        assertEquals(0, root.getJSONArray("files").length())
        assertFalse(root.getJSONArray("linkedFiles").getJSONObject(0).has("contentBase64"))
        assertFalse(root.has("ownedSourceReadPermissions"))
        repository.purgeLibrary()
        assertFalse(hasReadPermission(uri))

        val restored = repository.restoreBackupJson(backup)
        assertEquals(listOf(item), restored.linkedFiles)
        assertEquals(listOf(item.id), restored.playlists.single().itemIds)
        assertEquals(0, midiDirectory.listFiles()!!.size)
        assertFalse(hasReadPermission(uri))
        assertThrows(MidiRepository.LinkedMidiUnavailableException::class.java) { repository.readMidiBytes(item) }
        assertEquals(restored, MidiRepository(context).load())
    }

    @Test
    fun backupCannotTurnDeviceReferencesIntoArbitraryLocalFileReads() {
        val repository = MidiRepository(context)
        val playlist = repository.createPlaylist("Files").value
        val uri = document("Song.mid")
        val item = repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri)).value.single()
        val before = metadata.readBytes()
        val backup = JSONObject(repository.exportBackupJson())
        backup.getJSONArray("linkedFiles").getJSONObject(0).put("sourceUri", "file:///private/secrets.mid")

        assertThrows(IllegalArgumentException::class.java) { repository.restoreBackupJson(backup.toString()) }
        assertArrayEquals(before, metadata.readBytes())
        assertArrayEquals(midiBytes, repository.readMidiBytes(item))
        assertTrue(hasReadPermission(uri))
    }

    @Test
    fun deviceLinksParticipateInPlaylistMovesAndFileDeletionWithoutDeletingSources() {
        val repository = MidiRepository(context)
        val imported = repository.importMidiBytes(midiBytes, "Imported.mid").value
        val playlist = repository.createPlaylist("Mixed", listOf(imported.id)).value
        val uri = document("Linked.mid")
        val linked = repository.addDeviceFilesToPlaylist(playlist.id, listOf(uri)).value.single()
        val moved = repository.movePlaylistItem(playlist.id, 1, -1)
        assertEquals(listOf(linked.id, imported.id), moved.playlists.single().itemIds)

        val deleted = repository.deleteFile(linked.id)
        assertEquals(listOf(imported), deleted.files)
        assertTrue(deleted.linkedFiles.isEmpty())
        assertEquals(listOf(imported.id), deleted.playlists.single().itemIds)
        assertArrayEquals(midiBytes, repository.readMidiBytes(imported))
        assertTrue(shadowOf(resolver).deletedUris.isEmpty())
        assertFalse(hasReadPermission(uri))
    }

    private fun document(name: String, bytes: ByteArray = midiBytes, authority: String = "documents"): Uri {
        val uri = Uri.Builder().scheme("content").authority(authority).appendPath(name).build()
        shadowOf(resolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
        return uri
    }

    private fun hasReadPermission(uri: Uri): Boolean = resolver.persistedUriPermissions.any {
        it.uri == uri && it.isReadPermission
    }
}
