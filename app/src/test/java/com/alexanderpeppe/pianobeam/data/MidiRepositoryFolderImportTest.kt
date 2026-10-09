package com.alexanderpeppe.pianobeam.data

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MidiRepositoryFolderImportTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val context by lazy {
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir(): File = temporaryFolder.root
        }
    }
    private val midiBytes = MidiFileWriter.write("Embedded title", listOf(
        MidiFileWriter.RecordedEvent(0, byteArrayOf(0x90.toByte(), 60, 100)),
        MidiFileWriter.RecordedEvent(500_000, byteArrayOf(0x80.toByte(), 60, 0))
    ))
    private val artworkDirectory get() = File(context.filesDir, "artwork")
    private val midiDirectory get() = File(context.filesDir, "midi")

    @Test
    fun eachFolderGetsOnlyItsOwnMidiFilesInDeterministicOrder() {
        val documents = FakeDocuments().apply {
            folder("Jazz")
            file("Jazz/z.MIDI", midiBytes)
            folder("Classical")
            folder("Classical/Empty")
            file("Classical/b.mid", midiBytes)
            file("Classical/A.MID", midiBytes)
            file("root.mid", midiBytes)
            file("Classical/readme.txt", midiBytes)
            file("Classical/archive.zip", midiBytes)
            folder("Classical/More")
            file("Classical/More/c.mid", midiBytes)
        }
        val progress = mutableListOf<MidiRepository.BatchImportProgress>()
        val result = MidiRepository(context).importFolder(documents, progress::add)

        assertEquals(listOf("Collection", "Classical", "Jazz", "Classical / More"),
            result.createdPlaylists.map { it.name })
        val byId = result.importedItems.associateBy { it.id }
        assertEquals(listOf(listOf("root.mid"), listOf("A.MID", "b.mid"), listOf("z.MIDI"), listOf("c.mid")),
            result.createdPlaylists.map { playlist -> playlist.itemIds.map { byId.getValue(it).originalName } })
        assertEquals(listOf("root", "A", "b", "z", "c"), result.importedItems.map { it.title })
        assertEquals("Folder: Collection", result.importedItems.first().notes)
        assertEquals("Folder: Collection / Classical / More", result.importedItems.last().notes)
        assertEquals(5, progress.last().processedItems)
        assertEquals(5, progress.last().totalItems)
        assertEquals(5, progress.last().importedFiles)
        assertEquals(result.snapshot, MidiRepository(context).load())
    }

    @Test
    fun preferredCoverIsCopiedOncePerFolderAndDoesNotLeakIntoOtherFolders() {
        val cover = imageBytes(0x00ff00)
        val other = imageBytes(0x0000ff)
        val documents = FakeDocuments().apply {
            file("a.mid", midiBytes)
            file("b.mid", midiBytes)
            file("aaa.png", other)
            file("folder.png", other)
            file("CoVeR.PNG", cover)
            folder("Child")
            file("Child/c.mid", midiBytes)
            file("Child/FRONT.png", other)
            folder("Without cover")
            file("Without cover/d.mid", midiBytes)
        }
        val repository = MidiRepository(context)
        val result = repository.importFolder(documents)
        val tracks = result.importedItems.associateBy { it.originalName }
        val artwork = repository.artworkFileFor(tracks.getValue("a.mid"))!!
        assertArrayEquals(cover, artwork.readBytes())
        assertEquals(artwork, repository.artworkFileFor(tracks.getValue("b.mid")))
        assertArrayEquals(other, repository.artworkFileFor(tracks.getValue("c.mid"))!!.readBytes())
        assertNull(repository.artworkFileFor(tracks.getValue("d.mid")))
        assertEquals(2, artworkDirectory.listFiles()!!.size)
        assertEquals(result.snapshot, MidiRepository(context).load())

        repository.deleteFile(tracks.getValue("a.mid").id)
        assertTrue(artwork.exists())
        repository.deleteFile(tracks.getValue("b.mid").id)
        assertFalse(artwork.exists())
        repository.purgeLibrary()
        assertTrue(artworkDirectory.listFiles()!!.isEmpty())
    }

    @Test
    fun unreadableOrCorruptCoverFallsBackToNextCandidate() {
        val valid = imageBytes(0xabcdef)
        val documents = FakeDocuments().apply {
            file("song.mid", midiBytes)
            file("cover.png", "invalid image".toByteArray())
            file("folder.png", valid)
            unreadable += "folder.png"
            file("album.PNG", valid)
        }
        val repository = MidiRepository(context)
        val result = repository.importFolder(documents)
        assertEquals(0, result.failedArtwork)
        assertEquals(1, artworkDirectory.listFiles()!!.size)
        assertArrayEquals(valid, repository.artworkFileFor(result.importedItems.single())!!.readBytes())
    }

    @Test
    fun failedFilesAndFoldersAreReportedWithoutDiscardingSuccessfulImports() {
        val documents = FakeDocuments().apply {
            file("good.mid", midiBytes)
            file("bad.mid", byteArrayOf(1, 2, 3))
            file("unreadable.mid", midiBytes)
            unreadable += "unreadable.mid"
            file("cover.png", byteArrayOf(1, 2, 3))
            folder("Unavailable")
            unreadable += "Unavailable"
            folder("Only bad MIDI")
            file("Only bad MIDI/invalid.mid", byteArrayOf())
            file("Only bad MIDI/cover.png", imageBytes(0x123456))
        }
        val result = MidiRepository(context).importFolder(documents)
        assertEquals(listOf("good.mid"), result.importedItems.map { it.originalName })
        assertEquals(1, result.createdPlaylists.size)
        assertEquals(3, result.failedItems)
        assertEquals(1, result.failedFolders)
        assertEquals(1, result.failedArtwork)
        assertTrue(artworkDirectory.listFiles()!!.isEmpty())
    }

    @Test
    fun repeatedDirectoryReferenceDoesNotRecurseForeverOrDuplicateSongs() {
        val documents = FakeDocuments().apply {
            folder("Child")
            file("song.mid", midiBytes)
            references["Child"] = listOf(root())
        }
        val result = MidiRepository(context).importFolder(documents)
        assertEquals(1, result.importedItems.size)
        assertEquals(1, result.createdPlaylists.size)
    }

    @Test
    fun failedMetadataCommitRollsBackImportedFilesAndArtwork() {
        val repository = MidiRepository(context)
        val existing = repository.importMidiBytes(midiBytes, "existing.mid")
        val metadata = File(context.filesDir, "library.json").readBytes()
        val documents = oneAlbum()
        assertThrows(IOException::class.java) {
            repository.importFolder(documents) { progress ->
                if (progress.processedItems == progress.totalItems) {
                    File(context.filesDir, "library.json.new").apply { mkdirs() }
                        .resolve("blocker").writeText("prevent metadata write")
                }
            }
        }
        assertEquals(existing.snapshot, repository.load())
        assertArrayEquals(metadata, File(context.filesDir, "library.json").readBytes())
        assertEquals(listOf(existing.value.storedFileName), midiDirectory.listFiles()!!.map { it.name })
        assertTrue(artworkDirectory.listFiles()!!.isEmpty())
    }

    @Test
    fun backupRestoresSharedArtworkAndPlaylistsAlongsideMidi() {
        val repository = MidiRepository(context)
        val initial = repository.importFolder(oneAlbum())
        val backup = repository.exportBackupJson()
        assertEquals(1, JSONObject(backup).getJSONArray("artwork").length())
        val oldArtwork = repository.artworkFileFor(initial.importedItems.first())!!
        val artBytes = oldArtwork.readBytes()
        val restored = repository.restoreBackupJson(backup)
        assertEquals(initial.snapshot.playlists, restored.playlists)
        assertEquals(initial.importedItems.map { it.id }, restored.files.map { it.id })
        restored.files.forEach { item ->
            assertArrayEquals(midiBytes, repository.fileFor(item).readBytes())
            assertArrayEquals(artBytes, repository.artworkFileFor(item)!!.readBytes())
        }
        assertEquals(1, restored.files.map { it.artworkFileName }.distinct().size)
        assertEquals(1, artworkDirectory.listFiles()!!.size)
        assertEquals(2, midiDirectory.listFiles()!!.size)
        assertFalse(oldArtwork.exists())
        assertEquals(restored, MidiRepository(context).load())
    }

    @Test
    fun legacyBackupWithoutArtworkStillRestores() {
        val repository = MidiRepository(context)
        val imported = repository.importMidiBytes(midiBytes, "legacy.mid")
        val backup = JSONObject(repository.exportBackupJson()).apply {
            put("version", 1)
            remove("artwork")
        }
        val restored = repository.restoreBackupJson(backup.toString())
        assertEquals(imported.value.id, restored.files.single().id)
        assertNull(restored.files.single().artworkFileName)
        assertArrayEquals(midiBytes, repository.fileFor(restored.files.single()).readBytes())
    }

    @Test
    fun failedRestorePreservesExistingMidiArtworkAndMetadata() {
        val repository = MidiRepository(context)
        val original = repository.importFolder(oneAlbum())
        val originalMetadata = File(context.filesDir, "library.json").readBytes()
        val originalArt = repository.artworkFileFor(original.importedItems.first())!!
        val backup = JSONObject(repository.exportBackupJson()).apply {
            getJSONArray("files").getJSONObject(1).put("contentBase64", "A")
        }
        assertThrows(IllegalArgumentException::class.java) { repository.restoreBackupJson(backup.toString()) }
        assertEquals(original.snapshot, repository.load())
        assertArrayEquals(originalMetadata, File(context.filesDir, "library.json").readBytes())
        original.importedItems.forEach { assertArrayEquals(midiBytes, repository.fileFor(it).readBytes()) }
        assertTrue(originalArt.exists())
        assertEquals(1, artworkDirectory.listFiles()!!.size)
        assertEquals(2, midiDirectory.listFiles()!!.size)
    }

    @Test
    fun backupFilenamesCannotReadOrOverwritePathsOutsideAssetDirectories() {
        val repository = MidiRepository(context)
        repository.importMidiBytes(midiBytes, "safe.mid")
        val sentinel = File(context.filesDir, "sentinel.png").apply { writeText("keep me") }
        val backup = JSONObject(repository.exportBackupJson())
        val item = backup.getJSONArray("files").getJSONObject(0)
        item.put("storedFileName", "../sentinel.png")
        item.put("artworkFileName", "../sentinel.png")
        backup.put("artwork", JSONArray().put(JSONObject().apply {
            put("storedFileName", "../sentinel.png")
            put("contentBase64", Base64.encodeToString(imageBytes(0xffffff), Base64.NO_WRAP))
        }))
        val restored = repository.restoreBackupJson(backup.toString())
        assertEquals("keep me", sentinel.readText())
        assertNull(restored.files.single().artworkFileName)
        assertEquals(midiDirectory.canonicalFile, repository.fileFor(restored.files.single()).canonicalFile.parentFile)
        assertNull(repository.artworkFileFor(restored.files.single().copy(artworkFileName = "../sentinel.png")))

        artworkDirectory.mkdirs()
        Files.createSymbolicLink(File(artworkDirectory, "link.png").toPath(), sentinel.toPath())
        assertNull(repository.artworkFileFor(restored.files.single().copy(artworkFileName = "link.png")))
    }

    private fun oneAlbum() = FakeDocuments().apply {
        file("first.mid", midiBytes)
        file("second.mid", midiBytes)
        file("cover.png", imageBytes(0x123456))
    }

    private fun imageBytes(color: Int): ByteArray = ByteArrayOutputStream().use { output ->
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(0xff000000.toInt() or color)
            check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
        } finally {
            image.recycle()
        }
        output.toByteArray()
    }

    private class FakeDocuments : FolderDocuments {
        private val entries = linkedMapOf<String, FolderDocument>()
        private val contents = mutableMapOf<Uri, ByteArray>()
        val unreadable = mutableSetOf<String>()
        val references = mutableMapOf<String, List<FolderDocument>>()

        init { folder("") }

        fun folder(path: String) {
            entries[path] = FolderDocument(Uri.parse("content://test/tree/${Uri.encode(path)}"),
                path.substringAfterLast('/').ifBlank { "Collection" }, true)
        }

        fun file(path: String, bytes: ByteArray) {
            val document = FolderDocument(Uri.parse("content://test/tree/${Uri.encode(path)}"), path.substringAfterLast('/'), false)
            entries[path] = document
            contents[document.uri] = bytes
        }

        override fun root(): FolderDocument = entries.getValue("")

        override fun children(directory: FolderDocument): List<FolderDocument> {
            val path = entries.entries.single { it.value.uri == directory.uri }.key
            if (path in unreadable) throw IOException("Folder is unavailable")
            return entries.filter { (candidate, _) -> candidate.isNotBlank() && candidate.substringBeforeLast('/', "") == path }
                .values.toList() + references[path].orEmpty()
        }

        override fun open(document: FolderDocument): InputStream {
            if (entries.entries.single { it.value.uri == document.uri }.key in unreadable) throw IOException("File is unavailable")
            return contents.getValue(document.uri).inputStream()
        }
    }
}
