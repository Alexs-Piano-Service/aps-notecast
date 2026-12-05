package com.alexanderpeppe.pianobeam.data

import android.content.ContextWrapper
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MidiRepositoryBackupValidationTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val context by lazy {
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = temporaryFolder.root
        }
    }
    private val midiBytes = MidiFileWriter.write("Keep this song", listOf(
        MidiFileWriter.RecordedEvent(0, byteArrayOf(0x90.toByte(), 60, 100)),
        MidiFileWriter.RecordedEvent(500_000, byteArrayOf(0x80.toByte(), 60, 0))
    ))

    @Test
    fun unrelatedJsonAndInvalidCollectionTypesCannotReplaceLibrary() {
        assertRejectedWithoutMutation { listOf(
            "{}", "{\"files\":null}", "{\"files\":{}}", "{\"files\":\"invalid\"}",
            "{\"files\":[],\"playlists\":{}}", "{\"files\":[],\"artwork\":{}}",
            "{\"files\":[],\"linkedFiles\":{}}"
        ) }
    }

    @Test
    fun incompleteFileEntriesCannotSilentlyDropSongs() {
        assertRejectedWithoutMutation { backup ->
            listOf(JSONObject.NULL, JSONObject(), JSONObject().put("contentBase64", ""),
                JSONObject().put("contentBase64", "   "),
                JSONObject().put("contentBase64", "bm90IGEgbWlkaSBmaWxl")).map { invalid ->
                JSONObject(backup).apply {
                    // A valid entry first also exercises rollback of newly written files.
                    getJSONArray("files").put(invalid)
                }.toString()
            }
        }
    }

    @Test
    fun invalidPlaylistEntriesCannotSilentlyDropPlaylists() {
        assertRejectedWithoutMutation { backup ->
            listOf(JSONObject.NULL, JSONObject().put("id", "p").put("itemIds", JSONObject()),
                JSONObject().put("id", "").put("itemIds", JSONArray())).map { invalid ->
                JSONObject(backup).put("playlists", JSONArray().put(invalid)).toString()
            }
        }
    }

    @Test
    fun blankFileIdCannotCreateAnUnreadableLibrary() {
        assertRejectedWithoutMutation { backup -> listOf(JSONObject(backup).apply {
            getJSONArray("files").getJSONObject(0).put("id", "")
        }.toString()) }
    }

    @Test
    fun legacyBackupWithoutOptionalCollectionsRestores() {
        val repository = seedLibrary()
        val backup = JSONObject(repository.exportBackupJson()).apply {
            put("version", 1)
            remove("artwork")
            remove("linkedFiles")
            remove("bundledDemosEnabled")
        }
        val previous = repository.load()
        val restored = repository.restoreBackupJson(backup.toString())
        assertEquals(previous.playlists, restored.playlists)
        assertEquals(previous.files.single().id, restored.files.single().id)
        assertArrayEquals(midiBytes, repository.fileFor(restored.files.single()).readBytes())
        assertEquals(restored, MidiRepository(context).load())
    }

    @Test
    fun explicitlyEmptyBackupStillRestores() {
        val repository = seedLibrary()
        val restored = repository.restoreBackupJson(
            "{\"version\":3,\"files\":[],\"playlists\":[],\"bundledDemosEnabled\":false}"
        )
        assertEquals(LibrarySnapshot(bundledDemosEnabled = false), restored)
        assertTrue(File(context.filesDir, "midi").listFiles()!!.isEmpty())
        assertEquals(restored, MidiRepository(context).load())
    }

    @Test
    fun missingLibraryFileCannotProduceAnIncompleteBackup() {
        val repository = seedLibrary()
        val snapshot = repository.load()
        val metadata = File(context.filesDir, "library.json").readBytes()
        assertTrue(repository.fileFor(snapshot.files.single()).delete())

        assertThrows(IOException::class.java) { repository.exportBackupJson() }
        assertEquals(snapshot, repository.load())
        assertArrayEquals(metadata, File(context.filesDir, "library.json").readBytes())
    }

    private fun seedLibrary(): MidiRepository = MidiRepository(context).also { repository ->
        val song = repository.importMidiBytes(midiBytes, "Keep this song.mid").value
        repository.createPlaylist("Keep this playlist", listOf(song.id))
    }

    private fun assertRejectedWithoutMutation(invalidBackups: (String) -> List<String>) {
        val repository = seedLibrary()
        val snapshot = repository.load()
        val metadata = File(context.filesDir, "library.json")
        val originalMetadata = metadata.readBytes()
        val midiDirectory = File(context.filesDir, "midi")
        val originalNames = midiDirectory.list()!!.toSet()
        for (json in invalidBackups(repository.exportBackupJson())) {
            assertThrows("Invalid backup must be rejected: $json", Exception::class.java) {
                repository.restoreBackupJson(json)
            }
            assertEquals(snapshot, repository.load())
            assertEquals(snapshot, MidiRepository(context).load())
            assertArrayEquals(originalMetadata, metadata.readBytes())
            assertArrayEquals(midiBytes, repository.fileFor(snapshot.files.single()).readBytes())
            assertEquals(originalNames, midiDirectory.list()!!.toSet())
        }
    }
}
