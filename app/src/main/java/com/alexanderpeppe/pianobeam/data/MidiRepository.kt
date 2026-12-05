package com.alexanderpeppe.pianobeam.data

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import android.util.Base64
import com.alexanderpeppe.pianobeam.R
import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.Locale
import java.util.zip.ZipInputStream

class MidiRepository(private val context: Context) {
    companion object {
        private const val IMPORTED_NAME_NORMALIZATION_VERSION = 1
        private const val MAX_ARTWORK_BYTES = 20 * 1024 * 1024
        private val ARTWORK_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
        private val ARTWORK_NAMES = listOf("cover", "folder", "album", "front")
        private const val DEMO_BEETHOVEN_FUR_ELISE_ID = "demo-mutopia-beethoven-fur-elise"
        private const val DEMO_BEETHOVEN_FUR_ELISE_FILE = "demo_beethoven_fur_elise.mid"
        private const val DEMO_BEETHOVEN_FUR_ELISE_TITLE = "Beethoven - Für Elise, WoO 59"
        private const val DEMO_BEETHOVEN_FUR_ELISE_ORIGINAL_NAME =
            "Mutopia - Beethoven - Fur Elise, WoO 59.mid"
        private const val DEMO_BACH_WTC1_PRELUDE1_ID = "demo-mutopia-bach-wtc1-prelude1"
        private const val DEMO_BACH_WTC1_PRELUDE1_FILE = "demo_bach_wtc1_prelude1.mid"
        private const val DEMO_BACH_WTC1_PRELUDE1_TITLE = "Bach - WTC I Prelude I, BWV 846"
        private const val DEMO_BACH_WTC1_PRELUDE1_ORIGINAL_NAME =
            "Mutopia - Bach - WTC I Prelude I, BWV 846.mid"
        private const val DEMO_PLAYLIST_ID = "demo-playlist-mutopia-public-domain"
        private val LEGACY_DEMO_IDS = setOf(
            "demo-chopin-andante-polonaise",
            "demo-chopin-etude-op10-no5"
        )
        private val LEGACY_DEMO_FILES = listOf(
            "demo_chopin_andante_polonaise.mid",
            "demo_chopin_etude_op10_no5.mid"
        )
    }

    class ZipWithoutMidiException(displayName: String) : IllegalArgumentException(
        "$displayName does not contain MIDI files."
    )

    class LibraryRecoveryException(cause: Exception) : IOException(
        "Could not read library.json. Library changes are blocked until the metadata is repaired. " +
            "The existing library data has been preserved.",
        cause
    )

    // Source access errors must not be interpreted as a lost MIDI instrument connection.
    class LinkedMidiUnavailableException(val itemId: String, cause: Throwable) : Exception(
        "The device file is unavailable. Locate the file to play it again.", cause
    )

    data class ImportResult(
        val importedItems: List<MidiLibraryItem>,
        val createdPlaylist: MidiPlaylist? = null
    )

    data class LibraryMutation<out T>(
        val value: T,
        val snapshot: LibrarySnapshot
    )

    data class MidiBytesImportRequest(
        val key: String,
        val bytes: ByteArray,
        val displayName: String,
        val notePrefix: String = "",
        val preferredTitle: String? = null
    )

    data class StagedMidiBytesImport(
        val key: String,
        val item: MidiLibraryItem
    )

    data class MidiBytesBatchImportResult(
        val importedItemsByKey: Map<String, MidiLibraryItem>,
        val snapshot: LibrarySnapshot
    )

    data class BatchImportProgress(
        val processedItems: Int,
        val totalItems: Int,
        val importedFiles: Int,
        val failedItems: Int,
        val currentName: String
    )

    data class BatchImportResult(
        val importedItems: List<MidiLibraryItem>,
        val createdPlaylists: List<MidiPlaylist>,
        val failedItems: Int,
        val zipWithoutMidiItems: Int,
        val snapshot: LibrarySnapshot
    )

    data class FolderImportResult(
        val importedItems: List<MidiLibraryItem>,
        val createdPlaylists: List<MidiPlaylist>,
        val failedItems: Int,
        val failedFolders: Int,
        val failedArtwork: Int,
        val snapshot: LibrarySnapshot
    )

    private data class ZipMidiEntry(
        val displayName: String,
        val bytes: ByteArray
    )

    private enum class MidiFileExtension(
        val defaultSuffix: String,
        val fallbackBase: String,
        val regex: Regex
    ) {
        Midi(
            defaultSuffix = ".mid",
            fallbackBase = "Imported MIDI",
            regex = Regex("\\.(mid|midi)$", RegexOption.IGNORE_CASE)
        ),
        Zip(
            defaultSuffix = ".zip",
            fallbackBase = "Imported ZIP",
            regex = Regex("\\.zip$", RegexOption.IGNORE_CASE)
        )
    }

    private val midiDir: File = File(context.filesDir, "midi").apply { mkdirs() }
    private val artworkDir: File = File(context.filesDir, "artwork")
    private val midiStagingDir: File = File(context.filesDir, "midi-import-staging")
    private val metadataFile: File = File(context.filesDir, "library.json")
    private val atomicMetadataFile = AtomicFile(metadataFile)
    private var cachedSnapshot: LibrarySnapshot? = null
    private var indexedFilesSource: List<MidiLibraryItem>? = null
    private var indexedLinkedFilesSource: List<MidiLibraryItem>? = null
    private var indexedFilesById: Map<String, MidiLibraryItem> = emptyMap()
    private var indexedPlaylistsSource: List<MidiPlaylist>? = null
    private var indexedPlaylistsById: Map<String, MidiPlaylist> = emptyMap()
    // Track only read grants obtained by this repository, so unrelated grants are never released.
    // Ownership is local installation metadata and is deliberately excluded from backups.
    private var ownedSourceReadPermissions: Set<String> = emptySet()

    @Synchronized
    fun cleanupStagedMidiImports() {
        midiStagingDir.mkdirs()
        midiStagingDir.listFiles()?.forEach { staleFile ->
            runCatching { staleFile.deleteRecursively() }
        }
    }

    @Synchronized
    fun load(): LibrarySnapshot {
        cachedSnapshot?.let { return it }
        val backupFile = File("${metadataFile.path}.bak")
        // notExists is false when existence cannot be determined (for example, permission errors).
        if (Files.notExists(metadataFile.toPath()) && Files.notExists(backupFile.toPath())) {
            return LibrarySnapshot().also { cachedSnapshot = it }
        }
        val snapshot = try {
            // Validate before AtomicFile.openRead() can rename a backup or delete a pending write.
            val source = if (!Files.notExists(backupFile.toPath())) backupFile else metadataFile
            val root = JSONObject(
                source.readText(Charsets.UTF_8)
            )
            val files = root.getJSONArray("files").toMidiFiles()
            val linkedFiles = if (root.has("linkedFiles")) root.getJSONArray("linkedFiles").toMidiFiles(linked = true)
                else emptyList()
            require((files + linkedFiles).map { it.id }.distinct().size == files.size + linkedFiles.size) {
                "Duplicate MIDI library entry IDs"
            }
            val playlists = root.getJSONArray("playlists").toPlaylists(strict = true)
            val parsed = LibrarySnapshot(
                files = files,
                playlists = playlists,
                bundledDemosEnabled = root.optBoolean("bundledDemosEnabled", true),
                linkedFiles = linkedFiles
            )
            val ownedPermissions = root.optJSONArray("ownedSourceReadPermissions") ?: JSONArray()
            val linkedUris = linkedFiles.mapNotNull { it.sourceUri }.toSet()
            ownedSourceReadPermissions = buildSet {
                for (index in 0 until ownedPermissions.length()) {
                    val source = ownedPermissions.getString(index)
                    if (source in linkedUris) add(source)
                }
            }
            atomicMetadataFile.openRead().close()
            if (root.optInt("nameNormalizationVersion", 0) < IMPORTED_NAME_NORMALIZATION_VERSION) {
                parsed.normalizeImportedNames().also { migrated ->
                    // A migration marker makes the O(n) name cleanup a one-time operation.
                    // Keep the successfully parsed snapshot in memory even if the best-effort
                    // marker write fails; the next durable mutation will write the marker.
                    runCatching { writeMetadata(migrated) }
                }
            } else {
                parsed
            }
        } catch (error: Exception) {
            // Never cache an empty fallback: every mutation must successfully load the catalog.
            throw LibraryRecoveryException(error)
        }
        cachedSnapshot = snapshot
        return snapshot
    }

    @Synchronized
    fun ensureDemoMidi(): LibrarySnapshot {
        val snapshot = load()
        val demoIds = listOf(DEMO_BEETHOVEN_FUR_ELISE_ID, DEMO_BACH_WTC1_PRELUDE1_ID)
        val replacedDemoIds = demoIds + LEGACY_DEMO_IDS
        if (!snapshot.bundledDemosEnabled) {
            (LEGACY_DEMO_FILES + DEMO_BEETHOVEN_FUR_ELISE_FILE + DEMO_BACH_WTC1_PRELUDE1_FILE)
                .forEach { fileName -> runCatching { File(midiDir, fileName).delete() } }
            val files = snapshot.files.filterNot { it.id in replacedDemoIds }
            val linkedIds = snapshot.linkedFiles.map { it.id }.toSet()
            val playlists = snapshot.playlists
                .mapNotNull { playlist ->
                    if (playlist.id != DEMO_PLAYLIST_ID && playlist.itemIds.none { it in replacedDemoIds }) playlist
                    else if (playlist.itemIds.any { it in linkedIds }) {
                        playlist.copy(itemIds = playlist.itemIds.filterNot { it in replacedDemoIds })
                    } else null
                }
            if (files != snapshot.files || playlists != snapshot.playlists) {
                return save(snapshot.copy(files = files, playlists = playlists))
            }
            return snapshot
        }
        LEGACY_DEMO_FILES.forEach { fileName ->
            runCatching { File(midiDir, fileName).delete() }
        }
        val furElise = ensureDemoItem(
            existingFiles = snapshot.files,
            id = DEMO_BEETHOVEN_FUR_ELISE_ID,
            title = DEMO_BEETHOVEN_FUR_ELISE_TITLE,
            storedFileName = DEMO_BEETHOVEN_FUR_ELISE_FILE,
            originalName = DEMO_BEETHOVEN_FUR_ELISE_ORIGINAL_NAME,
            rawResourceId = R.raw.demo_beethoven_fur_elise,
            importedAtMs = 0L
        )
        val bachPrelude = ensureDemoItem(
            existingFiles = snapshot.files,
            id = DEMO_BACH_WTC1_PRELUDE1_ID,
            title = DEMO_BACH_WTC1_PRELUDE1_TITLE,
            storedFileName = DEMO_BACH_WTC1_PRELUDE1_FILE,
            originalName = DEMO_BACH_WTC1_PRELUDE1_ORIGINAL_NAME,
            rawResourceId = R.raw.demo_bach_wtc1_prelude1,
            importedAtMs = 1L
        )
        val files = snapshot.files.filterNot { it.id in replacedDemoIds } + listOf(furElise, bachPrelude)
        val existingSample = snapshot.playlists.firstOrNull { it.id == DEMO_PLAYLIST_ID }
        val sampleItemIds = existingSample?.itemIds?.filterNot { it in LEGACY_DEMO_IDS }.orEmpty()
        val samplePlaylist = MidiPlaylist(
            id = DEMO_PLAYLIST_ID,
            name = existingSample?.name ?: "Sample Playlist: Mutopia Public Domain Demos",
            itemIds = sampleItemIds + demoIds.filterNot { it in sampleItemIds },
            createdAtMs = existingSample?.createdAtMs ?: 0L,
            colorHex = existingSample?.colorHex
        )
        val linkedIds = snapshot.linkedFiles.map { it.id }.toSet()
        val playlists = snapshot.playlists
            .mapNotNull { playlist ->
                when {
                    playlist.id == DEMO_PLAYLIST_ID -> null
                    playlist.itemIds.none { it in LEGACY_DEMO_IDS } -> playlist
                    playlist.itemIds.any { it in linkedIds } ->
                        playlist.copy(itemIds = playlist.itemIds.filterNot { it in LEGACY_DEMO_IDS })
                    else -> null
                }
            }
            .plus(samplePlaylist)
        val updated = snapshot.copy(files = files, playlists = playlists)
        return if (updated == snapshot) snapshot else save(updated)
    }

    private fun ensureDemoItem(
        existingFiles: List<MidiLibraryItem>,
        id: String,
        title: String,
        storedFileName: String,
        originalName: String,
        rawResourceId: Int,
        importedAtMs: Long
    ): MidiLibraryItem {
        val outFile = File(midiDir, storedFileName)
        val existing = existingFiles.firstOrNull { it.id == id }
        val existingTitle = existing?.title?.trim().orEmpty()
        val expectedTitle = existingTitle.takeUnless { it.isBlank() || it.isPlaceholderMidiTitle() } ?: title
        val expectedNotes = "Bundled Mutopia Project demo - Public Domain / no rights reserved"
        if (
            outFile.exists() &&
            existing != null &&
            existing.title == expectedTitle &&
            existing.originalName == originalName &&
            existing.storedFileName == storedFileName &&
            existing.durationUs > 0L &&
            existing.importedAtMs == importedAtMs &&
            existing.notes == expectedNotes
        ) {
            return existing
        }
        if (!outFile.exists()) {
            context.resources.openRawResource(rawResourceId).use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val bytes = outFile.readBytes()
        val parseResult = runCatching { MidiFileParser.parse(bytes, originalName) }
        return MidiLibraryItem(
            id = id,
            title = expectedTitle,
            originalName = originalName,
            storedFileName = storedFileName,
            durationUs = parseResult.getOrNull()?.durationUs ?: existing?.durationUs ?: 0L,
            importedAtMs = importedAtMs,
            notes = expectedNotes
        )
    }

    @Synchronized
    fun addDeviceFilesToPlaylist(playlistId: String, uris: List<Uri>): LibraryMutation<List<MidiLibraryItem>> {
        val snapshot = load()
        val playlist = playlistsById(snapshot)[playlistId]
            ?: throw IllegalArgumentException(context.getString(R.string.service_could_not_find_playlist))
        val selectedUris = uris.distinct()
        if (selectedUris.isEmpty()) return LibraryMutation(emptyList(), snapshot)
        val acquired = mutableSetOf<Uri>()
        val previousOwnedPermissions = ownedSourceReadPermissions
        return try {
            val existingByUri = snapshot.linkedFiles.associateBy { it.sourceUri }
            val selected = selectedUris.map { uri ->
                requirePersistentReadPermission(uri, acquired)
                val parsed = readDeviceMidiItem(uri)
                existingByUri[uri.toString()]?.let { existing ->
                    // Re-selection retains edited titles and all existing playlist positions.
                    existing.copy(originalName = parsed.originalName, durationUs = parsed.durationUs)
                } ?: parsed
            }
            val selectedById = selected.associateBy { it.id }
            val linkedFiles = snapshot.linkedFiles.map { selectedById[it.id] ?: it } +
                selected.filterNot { it.id in filesById(snapshot) }
            val idsToAdd = selected.map { it.id }.filterNot { it in playlist.itemIds }
            val updated = save(snapshot.copy(
                linkedFiles = linkedFiles,
                playlists = snapshot.playlists.map {
                    if (it.id == playlistId) it.copy(itemIds = it.itemIds + idsToAdd) else it
                }
            ))
            LibraryMutation(selected.filter { it.id in idsToAdd }, updated)
        } catch (error: Throwable) {
            ownedSourceReadPermissions = previousOwnedPermissions
            acquired.forEach { releaseReadPermission(it) }
            throw error
        }
    }

    @Synchronized
    fun relinkPlaylistFile(itemId: String, uri: Uri): LibrarySnapshot {
        val snapshot = load()
        val existing = snapshot.linkedFiles.firstOrNull { it.id == itemId }
            ?: throw IllegalArgumentException(context.getString(R.string.service_could_not_find_midi_file))
        val acquired = mutableSetOf<Uri>()
        val previousOwnedPermissions = ownedSourceReadPermissions
        return try {
            requirePersistentReadPermission(uri, acquired)
            val replacement = readDeviceMidiItem(uri)
            save(snapshot.copy(linkedFiles = snapshot.linkedFiles.map { item ->
                if (item.id != itemId) item else existing.copy(
                    originalName = replacement.originalName,
                    durationUs = replacement.durationUs,
                    sourceUri = replacement.sourceUri
                )
            }))
        } catch (error: Throwable) {
            ownedSourceReadPermissions = previousOwnedPermissions
            acquired.forEach { releaseReadPermission(it) }
            throw error
        }
    }

    private fun requirePersistentReadPermission(uri: Uri, acquired: MutableSet<Uri>) {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank()) {
            context.getString(R.string.linked_file_choose_document)
        }
        val resolver = context.contentResolver
        if (resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) return
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            acquired += uri
            check(resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission })
            ownedSourceReadPermissions = ownedSourceReadPermissions + uri.toString()
        } catch (error: Exception) {
            throw IllegalArgumentException(
                context.getString(R.string.linked_file_access_failed), error
            )
        }
    }

    private fun readDeviceMidiItem(uri: Uri): MidiLibraryItem {
        val name = queryDisplayName(uri)?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "Device MIDI.mid"
        val bytes = context.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { context.getString(R.string.linked_file_open_failed) }
            input.readBytes()
        }
        val sequence = MidiFileParser.parse(bytes, name.removeMidiExtension())
        return MidiLibraryItem(
            id = UUID.randomUUID().toString(),
            title = sequence.title.ifBlank { name.removeMidiExtension() },
            originalName = name,
            storedFileName = "",
            durationUs = sequence.durationUs,
            importedAtMs = System.currentTimeMillis(),
            sourceUri = uri.toString()
        )
    }

    private fun releaseReadPermission(uri: Uri) {
        runCatching { context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    @Synchronized
    fun importMidi(uri: Uri): LibraryMutation<MidiLibraryItem> {
        val displayName = queryDisplayName(uri) ?: "Imported MIDI ${System.currentTimeMillis()}.mid"
        context.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Could not open $displayName" }
            return importMidiBytes(input.readBytes(), displayName)
        }
    }

    @Synchronized
    fun importMidiOrZip(uri: Uri): LibraryMutation<ImportResult> {
        val displayName = queryDisplayName(uri) ?: "Imported MIDI ${System.currentTimeMillis()}.mid"
        val mimeType = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val bytes = context.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Could not open $displayName" }
            input.readBytes()
        }
        return if (displayName.isZipFileName() || mimeType.isZipMimeType() || bytes.hasZipHeader()) {
            importZipBytes(bytes, displayName)
        } else {
            val imported = importMidiBytes(bytes, displayName)
            LibraryMutation(
                value = ImportResult(importedItems = listOf(imported.value)),
                snapshot = imported.snapshot
            )
        }
    }

    @Synchronized
    fun importMidiOrZipBatch(
        uris: List<Uri>,
        onProgress: (BatchImportProgress) -> Unit = {}
    ): BatchImportResult {
        val cleanUris = uris.filterNot { it == Uri.EMPTY }
        if (cleanUris.isEmpty()) {
            val snapshot = load()
            return BatchImportResult(
                importedItems = emptyList(),
                createdPlaylists = emptyList(),
                failedItems = 0,
                zipWithoutMidiItems = 0,
                snapshot = snapshot
            )
        }
        val snapshot = load()
        val importedItems = mutableListOf<MidiLibraryItem>()
        val createdPlaylists = mutableListOf<MidiPlaylist>()
        var failedItems = 0
        var zipWithoutMidiItems = 0
        var nextImportedAtMs = System.currentTimeMillis()

        cleanUris.forEachIndexed { index, uri ->
            val displayName = queryDisplayName(uri) ?: "Imported MIDI ${System.currentTimeMillis()}.mid"
            runCatching {
                importMidiOrZipWithoutSaving(uri, displayName, nextImportedAtMs)
            }.onSuccess { result ->
                importedItems += result.importedItems
                result.createdPlaylist?.let { createdPlaylists += it }
                nextImportedAtMs += result.importedItems.size.coerceAtLeast(1)
            }.onFailure { t ->
                failedItems++
                if (t is ZipWithoutMidiException) zipWithoutMidiItems++
            }
            onProgress(
                BatchImportProgress(
                    processedItems = index + 1,
                    totalItems = cleanUris.size,
                    importedFiles = importedItems.size,
                    failedItems = failedItems,
                    currentName = displayName
                )
            )
        }

        val updatedSnapshot = if (importedItems.isNotEmpty() || createdPlaylists.isNotEmpty()) {
            val updated = snapshot.copy(
                files = if (importedItems.isEmpty()) snapshot.files else snapshot.files + importedItems,
                playlists = if (createdPlaylists.isEmpty()) snapshot.playlists else snapshot.playlists + createdPlaylists
            )
            try {
                save(updated)
            } catch (t: Throwable) {
                importedItems.forEach { item -> runCatching { fileFor(item).delete() } }
                throw t
            }
        } else snapshot

        return BatchImportResult(
            importedItems = importedItems,
            createdPlaylists = createdPlaylists,
            failedItems = failedItems,
            zipWithoutMidiItems = zipWithoutMidiItems,
            snapshot = updatedSnapshot
        )
    }

    /** Copies each folder's direct MIDI files and cover into a separate, durable playlist. */
    @Synchronized
    fun importFolder(
        treeUri: Uri,
        onProgress: (BatchImportProgress) -> Unit = {}
    ): FolderImportResult = importFolder(DocumentTree(context.contentResolver, treeUri), onProgress)

    @Synchronized
    internal fun importFolder(
        documents: FolderDocuments,
        onProgress: (BatchImportProgress) -> Unit = {}
    ): FolderImportResult {
        val snapshot = load()
        val root = documents.root()
        require(root.isDirectory) { "Select a folder containing MIDI files." }
        val order = compareBy<FolderDocument>({ it.name.lowercase(Locale.ROOT) }, { it.name }, { it.uri.toString() })
        val folders = mutableListOf<Pair<String, List<FolderDocument>>>()
        val pending = java.util.ArrayDeque<Pair<FolderDocument, String>>()
        val visited = mutableSetOf<Uri>()
        var failedFolders = 0
        pending.add(root to "")
        while (pending.isNotEmpty()) {
            val (folder, path) = pending.removeFirst()
            if (!visited.add(folder.uri)) continue
            val children = try {
                documents.children(folder).sortedWith(order)
            } catch (_: Exception) {
                failedFolders++
                continue
            }
            folders += path to children.filterNot { it.isDirectory }
            children.filter { it.isDirectory }.forEach { child ->
                pending.add(child to if (path.isEmpty()) child.name else "$path / ${child.name}")
            }
        }

        val totalItems = folders.sumOf { (_, entries) -> entries.count { it.name.isMidiFileName() } }
        val importedItems = mutableListOf<MidiLibraryItem>()
        val createdPlaylists = mutableListOf<MidiPlaylist>()
        val copiedArtwork = mutableListOf<File>()
        val importedAtMs = System.currentTimeMillis()
        var processedItems = 0
        var failedItems = 0
        var failedArtwork = 0
        try {
            onProgress(BatchImportProgress(0, totalItems, 0, 0, root.name))
            folders.forEach { (path, entries) ->
                val midiFiles = entries.filter { it.name.isMidiFileName() }
                if (midiFiles.isEmpty()) return@forEach
                val artworkCandidates = entries.filter { it.name.artworkExtension() in ARTWORK_EXTENSIONS }
                    .sortedWith(compareBy<FolderDocument> {
                        ARTWORK_NAMES.indexOf(it.name.substringBeforeLast('.').lowercase(Locale.ROOT))
                            .takeIf { rank -> rank >= 0 } ?: ARTWORK_NAMES.size
                    }.then(order))
                val artwork = artworkCandidates.firstNotNullOfOrNull { document ->
                    runCatching { copyFolderArtwork(documents, document) }.getOrNull()
                }
                if (artworkCandidates.isNotEmpty() && artwork == null) failedArtwork++
                artwork?.let { copiedArtwork += it }
                val folderItems = mutableListOf<MidiLibraryItem>()
                midiFiles.forEach { document ->
                    try {
                        val bytes = documents.open(document).use { it.readBytes() }
                        val item = createMidiItem(
                            bytes = bytes,
                            displayName = document.name,
                            notePrefix = "Folder: ${if (path.isEmpty()) root.name else "${root.name} / $path"}",
                            preferredTitle = null,
                            importedAtMs = importedAtMs + processedItems,
                            preferDisplayNameTitle = true,
                            replaceTitleSeparators = false,
                            failOnParseError = true
                        ).copy(artworkFileName = artwork?.name)
                        importedItems += item
                        folderItems += item
                    } catch (_: Exception) {
                        failedItems++
                    }
                    processedItems++
                    onProgress(BatchImportProgress(processedItems, totalItems, importedItems.size, failedItems, document.name))
                }
                if (folderItems.isNotEmpty()) {
                    createdPlaylists += MidiPlaylist(
                        id = UUID.randomUUID().toString(),
                        name = path.ifEmpty { root.name },
                        itemIds = folderItems.map { it.id },
                        createdAtMs = importedAtMs + createdPlaylists.size
                    )
                } else {
                    artwork?.delete()
                }
            }
            val updated = if (importedItems.isEmpty()) snapshot else save(snapshot.copy(
                files = snapshot.files + importedItems,
                playlists = snapshot.playlists + createdPlaylists
            ))
            return FolderImportResult(importedItems, createdPlaylists, failedItems, failedFolders, failedArtwork, updated)
        } catch (t: Throwable) {
            importedItems.forEach { item -> runCatching { fileFor(item).delete() } }
            copiedArtwork.forEach { file -> runCatching { file.delete() } }
            throw t
        }
    }

    private fun copyFolderArtwork(documents: FolderDocuments, document: FolderDocument): File {
        check(artworkDir.isDirectory || artworkDir.mkdirs()) { "Could not create the artwork directory." }
        val outFile = File(artworkDir, "${UUID.randomUUID()}.${document.name.artworkExtension()}")
        try {
            documents.open(document).use { input ->
                outFile.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count == -1) break
                        total += count
                        require(total <= MAX_ARTWORK_BYTES) { "Album artwork exceeds 20 MB." }
                        output.write(buffer, 0, count)
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(outFile.absolutePath, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Could not decode album artwork." }
            return outFile
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            throw t
        }
    }

    @Synchronized
    fun importZipBytes(bytes: ByteArray, displayName: String): LibraryMutation<ImportResult> {
        val snapshot = load()
        val result = importZipBytesWithoutSaving(bytes, displayName, System.currentTimeMillis())
        val updated = try {
            save(snapshot.copy(files = snapshot.files + result.importedItems, playlists = snapshot.playlists + listOfNotNull(result.createdPlaylist)))
        } catch (t: Throwable) {
            result.importedItems.forEach { item -> runCatching { fileFor(item).delete() } }
            throw t
        }
        return LibraryMutation(result, updated)
    }

    @Synchronized
    fun importMidiBytes(
        bytes: ByteArray,
        displayName: String,
        notePrefix: String = "",
        preferredTitle: String? = null
    ): LibraryMutation<MidiLibraryItem> {
        val snapshot = load()
        val item = createMidiItem(
            bytes = bytes,
            displayName = displayName,
            notePrefix = notePrefix,
            preferredTitle = preferredTitle,
            importedAtMs = System.currentTimeMillis(),
            preferDisplayNameTitle = false,
            replaceTitleSeparators = false
        )
        val updated = try {
            save(snapshot.copy(files = snapshot.files + item))
        } catch (t: Throwable) {
            runCatching { fileFor(item).delete() }
            throw t
        }
        return LibraryMutation(item, updated)
    }

    /** Stages one downloaded MIDI without rewriting catalog metadata. */
    @Synchronized
    fun stageMidiBytesImport(request: MidiBytesImportRequest): StagedMidiBytesImport {
        load()
        check(midiStagingDir.isDirectory || midiStagingDir.mkdirs()) {
            "Could not create the MIDI import staging directory."
        }
        val item = createMidiItem(
            bytes = request.bytes,
            displayName = request.displayName,
            notePrefix = request.notePrefix,
            preferredTitle = request.preferredTitle,
            importedAtMs = System.currentTimeMillis(),
            preferDisplayNameTitle = false,
            replaceTitleSeparators = false,
            outputDirectory = midiStagingDir
        )
        return StagedMidiBytesImport(request.key, item)
    }

    /** Commits staged downloads with one metadata serialization, regardless of batch size. */
    @Synchronized
    fun commitStagedMidiImports(stagedImports: List<StagedMidiBytesImport>): MidiBytesBatchImportResult {
        val snapshot = load()
        if (stagedImports.isEmpty()) {
            return MidiBytesBatchImportResult(emptyMap(), snapshot)
        }
        val firstImportedAtMs = stagedImports.minOf { staged -> staged.item.importedAtMs }
        val importedItemsByKey = linkedMapOf<String, MidiLibraryItem>().apply {
            stagedImports.forEachIndexed { index, staged ->
                put(staged.key, staged.item.copy(importedAtMs = firstImportedAtMs + index))
            }
        }
        val importedItems = importedItemsByKey.values.toList()
        val movedFiles = mutableListOf<File>()
        val updated = try {
            stagedImports.forEach { staged ->
                val stagedFile = File(midiStagingDir, staged.item.storedFileName)
                require(stagedFile.isFile) { "Staged MIDI file is missing." }
                val finalFile = fileFor(staged.item)
                if (!stagedFile.renameTo(finalFile)) {
                    stagedFile.inputStream().use { input ->
                        finalFile.outputStream().use { output -> input.copyTo(output) }
                    }
                    check(stagedFile.delete()) { "Could not finalize staged MIDI file." }
                }
                movedFiles += finalFile
            }
            save(snapshot.copy(files = snapshot.files + importedItems))
        } catch (t: Throwable) {
            movedFiles.forEach { file -> runCatching { file.delete() } }
            discardStagedMidiImports(stagedImports)
            throw t
        }
        return MidiBytesBatchImportResult(importedItemsByKey, updated)
    }

    @Synchronized
    fun discardStagedMidiImports(stagedImports: List<StagedMidiBytesImport>) {
        val committedIds = load().files.asSequence().map { it.id }.toSet()
        stagedImports.asSequence()
            .map { it.item }
            .filterNot { it.id in committedIds }
            .forEach { item ->
                runCatching { File(midiStagingDir, item.storedFileName).delete() }
                runCatching { fileFor(item).delete() }
            }
    }

    private fun importMidiOrZipWithoutSaving(uri: Uri, displayName: String, importedAtMs: Long): ImportResult {
        val mimeType = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val bytes = context.contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "Could not open $displayName" }
            input.readBytes()
        }
        return if (displayName.isZipFileName() || mimeType.isZipMimeType() || bytes.hasZipHeader()) {
            importZipBytesWithoutSaving(bytes, displayName, importedAtMs)
        } else {
            ImportResult(
                importedItems = listOf(
                    createMidiItem(
                        bytes = bytes,
                        displayName = displayName,
                        notePrefix = "",
                        preferredTitle = null,
                        importedAtMs = importedAtMs,
                        preferDisplayNameTitle = false,
                        replaceTitleSeparators = false
                    )
                )
            )
        }
    }

    private fun importZipBytesWithoutSaving(
        bytes: ByteArray,
        displayName: String,
        importedAtMs: Long
    ): ImportResult {
        val cleanDisplayName = displayName
            .ifBlank { "Imported ZIP ${System.currentTimeMillis()}.zip" }
            .normalizeImportedFileName(
                extension = MidiFileExtension.Zip,
                replaceHyphenSymbols = true
            )
        val entries = readMidiEntriesFromZip(bytes)
        if (entries.isEmpty()) throw ZipWithoutMidiException(cleanDisplayName)

        val importedItems = entries.mapIndexed { index, entry ->
            createMidiItem(
                bytes = entry.bytes,
                displayName = entry.displayName,
                notePrefix = "Imported from $cleanDisplayName",
                preferredTitle = null,
                importedAtMs = importedAtMs + index,
                preferDisplayNameTitle = true,
                replaceTitleSeparators = true
            )
        }
        val playlist = MidiPlaylist(
            id = UUID.randomUUID().toString(),
            name = cleanDisplayName.toZipPlaylistTitle(),
            itemIds = importedItems.map { it.id },
            createdAtMs = System.currentTimeMillis()
        )
        return ImportResult(importedItems = importedItems, createdPlaylist = playlist)
    }

    private fun createMidiItem(
        bytes: ByteArray,
        displayName: String,
        notePrefix: String,
        preferredTitle: String?,
        importedAtMs: Long,
        preferDisplayNameTitle: Boolean,
        replaceTitleSeparators: Boolean,
        outputDirectory: File = midiDir,
        failOnParseError: Boolean = false
    ): MidiLibraryItem {
        val cleanDisplayName = displayName
            .ifBlank { "Imported MIDI ${System.currentTimeMillis()}.mid" }
            .normalizeImportedFileName(
                extension = MidiFileExtension.Midi,
                replaceHyphenSymbols = replaceTitleSeparators
            )
        val id = UUID.randomUUID().toString()
        val storedName = "$id.mid"
        val outFile = File(outputDirectory, storedName)
        return try {
            outFile.writeBytes(bytes)
            val parseResult = runCatching { MidiFileParser.parse(bytes, cleanDisplayName) }
            if (failOnParseError) parseResult.getOrThrow()
            val displayNameTitle = cleanDisplayName
                .removeMidiExtension()
                .normalizeImportedTitleText(replaceHyphenSymbols = replaceTitleSeparators)
            val parsedTitle = parseResult.getOrNull()
                ?.title
                ?.normalizeImportedTitleText(replaceHyphenSymbols = false)
                ?.takeIf { it.isNotBlank() }
            val title = preferredTitle
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.removeMidiExtension()
                ?.normalizeImportedTitleText(replaceHyphenSymbols = replaceTitleSeparators)
                ?: if (preferDisplayNameTitle) displayNameTitle else parsedTitle ?: displayNameTitle
            val durationUs = parseResult.getOrNull()?.durationUs ?: 0L
            val parseNote = parseResult.exceptionOrNull()?.message?.let { "Imported, but parse check reported: $it" }
            val notes = listOf(notePrefix.trim(), parseNote)
                .filterNot { it.isNullOrBlank() }
                .joinToString("; ")

            MidiLibraryItem(
                id = id,
                title = title,
                originalName = cleanDisplayName,
                storedFileName = storedName,
                durationUs = durationUs,
                importedAtMs = importedAtMs,
                notes = notes
            )
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            throw t
        }
    }

    @Synchronized
    fun saveRecordedMidi(
        title: String,
        bytes: ByteArray,
        targetPlaylistId: String? = null,
        recordingId: String? = null
    ): LibraryMutation<MidiLibraryItem> {
        val snapshot = load()
        val cleanTitle = title.trim().ifBlank { "APS NoteCast Recording" }
        val id = recordingId?.let { UUID.fromString(it).toString() } ?: UUID.randomUUID().toString()
        // A crash after library commit but before recovery cleanup must not create a second song.
        snapshot.files.firstOrNull { it.id == id }?.let { return LibraryMutation(it, snapshot) }
        val storedName = "$id.mid"
        val displayName = "${cleanTitle.ensureMidiExtension()}"
        val outFile = File(midiDir, storedName)
        outFile.writeBytes(bytes)

        val parseResult = runCatching { MidiFileParser.parse(bytes, displayName) }
        val item = MidiLibraryItem(
            id = id,
            title = cleanTitle,
            originalName = displayName,
            storedFileName = storedName,
            durationUs = parseResult.getOrNull()?.durationUs ?: 0L,
            importedAtMs = System.currentTimeMillis(),
            notes = parseResult.exceptionOrNull()?.message?.let { "Recorded, but parse check reported: $it" } ?: ""
        )
        val playlists = targetPlaylistId
            ?.takeIf { playlistId -> snapshot.playlists.any { it.id == playlistId } }
            ?.let { playlistId ->
            snapshot.playlists.map { playlist ->
                if (playlist.id == playlistId) playlist.copy(itemIds = playlist.itemIds + item.id) else playlist
            }
        } ?: snapshot.playlists
        val updated = try {
            save(snapshot.copy(files = snapshot.files + item, playlists = playlists))
        } catch (t: Throwable) {
            runCatching { outFile.delete() }
            throw t
        }
        return LibraryMutation(item, updated)
    }

    @Synchronized
    fun deleteFile(itemId: String): LibrarySnapshot {
        val snapshot = load()
        val item = filesById(snapshot)[itemId]
        val playlistContainsItem = snapshot.playlists.any { itemId in it.itemIds }
        if (item == null && !playlistContainsItem) return snapshot
        val playlists = if (playlistContainsItem) {
            snapshot.playlists.map { playlist ->
                if (itemId !in playlist.itemIds) playlist
                else playlist.copy(itemIds = playlist.itemIds.filterNot { it == itemId })
            }
        } else snapshot.playlists
        val files = if (item == null) snapshot.files else snapshot.files.filterNot { it.id == itemId }
        val updated = save(snapshot.copy(
            files = files,
            playlists = playlists,
            linkedFiles = snapshot.linkedFiles.filterNot { it.id == itemId }
        ))
        if (item != null && item.sourceUri == null) runCatching { fileFor(item).delete() }
        cleanupUnusedArtwork(updated)
        return updated
    }

    @Synchronized
    fun deleteFiles(itemIds: List<String>): LibrarySnapshot {
        val idsToDelete = itemIds.filter { it.isNotBlank() }.toSet()
        if (idsToDelete.isEmpty()) return load()
        val snapshot = load()
        val filesToDelete = snapshot.files.filter { it.id in idsToDelete }
        val playlistContainsItems = snapshot.playlists.any { playlist -> playlist.itemIds.any { it in idsToDelete } }
        if (filesToDelete.isEmpty() && !playlistContainsItems && snapshot.linkedFiles.none { it.id in idsToDelete }) return snapshot
        val playlists = if (playlistContainsItems) {
            snapshot.playlists.map { playlist ->
                if (playlist.itemIds.none { it in idsToDelete }) playlist
                else playlist.copy(itemIds = playlist.itemIds.filterNot { it in idsToDelete })
            }
        } else snapshot.playlists
        val files = if (filesToDelete.isEmpty()) snapshot.files else snapshot.files.filterNot { it.id in idsToDelete }
        val updated = save(snapshot.copy(
            files = files,
            playlists = playlists,
            linkedFiles = snapshot.linkedFiles.filterNot { it.id in idsToDelete }
        ))
        filesToDelete.forEach { item -> runCatching { File(midiDir, item.storedFileName).delete() } }
        cleanupUnusedArtwork(updated)
        return updated
    }

    @Synchronized
    fun purgeLibrary(): LibrarySnapshot {
        val updated = save(LibrarySnapshot(bundledDemosEnabled = false))
        midiDir.listFiles()?.forEach { file -> runCatching { file.deleteRecursively() } }
        artworkDir.listFiles()?.forEach { file -> runCatching { file.deleteRecursively() } }
        return updated
    }

    @Synchronized
    fun renameFile(itemId: String, title: String): LibrarySnapshot {
        val cleanTitle = title.trim().ifBlank { "Untitled MIDI" }
        val snapshot = load()
        val existing = filesById(snapshot)[itemId] ?: return snapshot
        if (existing.title == cleanTitle) return snapshot
        return save(snapshot.copy(
            files = snapshot.files.map { if (it.id == itemId) it.copy(title = cleanTitle) else it },
            linkedFiles = snapshot.linkedFiles.map { if (it.id == itemId) it.copy(title = cleanTitle) else it }
        ))
    }

    @Synchronized
    fun createPlaylist(name: String): LibraryMutation<MidiPlaylist> {
        val cleanName = name.trim().ifBlank { "Untitled Playlist" }
        val playlist = MidiPlaylist(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            itemIds = emptyList(),
            createdAtMs = System.currentTimeMillis()
        )
        val snapshot = load()
        val updated = save(snapshot.copy(playlists = snapshot.playlists + playlist))
        return LibraryMutation(playlist, updated)
    }

    @Synchronized
    fun createPlaylist(name: String, itemIds: List<String>): LibraryMutation<MidiPlaylist> {
        val cleanName = name.trim().ifBlank { "Untitled Playlist" }
        val snapshot = load()
        val validIds = filesById(snapshot).keys
        val playlist = MidiPlaylist(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            itemIds = itemIds.filter { it in validIds },
            createdAtMs = System.currentTimeMillis()
        )
        val updated = save(snapshot.copy(playlists = snapshot.playlists + playlist))
        return LibraryMutation(playlist, updated)
    }

    @Synchronized
    fun deletePlaylist(playlistId: String): LibrarySnapshot {
        val snapshot = load()
        if (playlistId !in playlistsById(snapshot)) return snapshot
        return save(snapshot.copy(playlists = snapshot.playlists.filterNot { it.id == playlistId }))
    }

    @Synchronized
    fun renamePlaylist(playlistId: String, name: String): LibrarySnapshot {
        val cleanName = name.trim().ifBlank { "Untitled Playlist" }
        val snapshot = load()
        val existing = playlistsById(snapshot)[playlistId] ?: return snapshot
        if (existing.name == cleanName) return snapshot
        return save(snapshot.copy(playlists = snapshot.playlists.map { playlist ->
            if (playlist.id == playlistId) playlist.copy(name = cleanName) else playlist
        }))
    }

    @Synchronized
    fun setPlaylistColor(playlistId: String, colorHex: String?): LibrarySnapshot {
        val cleanColor = colorHex?.trim()?.takeIf { it.matches(Regex("^#[0-9A-Fa-f]{6}$")) }
        val snapshot = load()
        val existing = playlistsById(snapshot)[playlistId] ?: return snapshot
        if (existing.colorHex == cleanColor) return snapshot
        return save(snapshot.copy(playlists = snapshot.playlists.map { playlist ->
            if (playlist.id == playlistId) playlist.copy(colorHex = cleanColor) else playlist
        }))
    }

    @Synchronized
    fun duplicatePlaylist(playlistId: String): LibraryMutation<MidiPlaylist?> {
        val snapshot = load()
        val source = playlistsById(snapshot)[playlistId]
            ?: return LibraryMutation(null, snapshot)
        val clone = source.copy(
            id = UUID.randomUUID().toString(),
            name = "${source.name} copy",
            createdAtMs = System.currentTimeMillis()
        )
        val updated = save(snapshot.copy(playlists = snapshot.playlists + clone))
        return LibraryMutation(clone, updated)
    }

    @Synchronized
    fun addToPlaylist(playlistId: String, itemId: String): LibrarySnapshot {
        val snapshot = load()
        if (playlistId !in playlistsById(snapshot)) return snapshot
        val playlists = snapshot.playlists.map { playlist ->
            if (playlist.id != playlistId) playlist else playlist.copy(itemIds = playlist.itemIds + itemId)
        }
        return save(snapshot.copy(playlists = playlists))
    }

    @Synchronized
    fun addToPlaylist(playlistId: String, itemIds: List<String>): LibrarySnapshot {
        val cleanIds = itemIds.filter { id -> id.isNotBlank() }
        if (cleanIds.isEmpty()) return load()
        val snapshot = load()
        val validIds = filesById(snapshot).keys
        val idsToAdd = cleanIds.filter { it in validIds }
        if (idsToAdd.isEmpty() || playlistId !in playlistsById(snapshot)) return snapshot
        val playlists = snapshot.playlists.map { playlist ->
            if (playlist.id != playlistId) playlist else playlist.copy(itemIds = playlist.itemIds + idsToAdd)
        }
        return save(snapshot.copy(playlists = playlists))
    }

    @Synchronized
    fun removeFromPlaylist(playlistId: String, index: Int): LibrarySnapshot {
        val snapshot = load()
        val target = playlistsById(snapshot)[playlistId] ?: return snapshot
        if (index !in target.itemIds.indices) return snapshot
        val playlists = snapshot.playlists.map { playlist ->
            if (playlist.id != playlistId || index !in playlist.itemIds.indices) playlist
            else playlist.copy(itemIds = playlist.itemIds.toMutableList().also { it.removeAt(index) })
        }
        return save(snapshot.copy(playlists = playlists))
    }

    @Synchronized
    fun movePlaylistItem(playlistId: String, fromIndex: Int, direction: Int): LibrarySnapshot {
        val snapshot = load()
        val target = playlistsById(snapshot)[playlistId] ?: return snapshot
        val targetIndex = fromIndex + direction
        if (fromIndex !in target.itemIds.indices || targetIndex !in target.itemIds.indices) return snapshot
        val playlists = snapshot.playlists.map { playlist ->
            val toIndex = fromIndex + direction
            if (playlist.id != playlistId || fromIndex !in playlist.itemIds.indices || toIndex !in playlist.itemIds.indices) {
                playlist
            } else {
                val updated = playlist.itemIds.toMutableList()
                val item = updated.removeAt(fromIndex)
                updated.add(toIndex, item)
                playlist.copy(itemIds = updated)
            }
        }
        return save(snapshot.copy(playlists = playlists))
    }

    fun fileFor(item: MidiLibraryItem): File {
        require(item.sourceUri == null) { "Device files do not have an imported MIDI copy." }
        return File(midiDir, item.storedFileName)
    }

    fun readMidiBytes(item: MidiLibraryItem): ByteArray {
        val source = item.sourceUri ?: return fileFor(item).readBytes()
        return try {
            val uri = Uri.parse(source)
            require(uri.scheme == "content" && !uri.authority.isNullOrBlank())
            check(context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) {
                context.getString(R.string.linked_file_access_failed)
            }
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { context.getString(R.string.linked_file_open_failed) }
                input.readBytes()
            }
        } catch (error: Exception) {
            throw LinkedMidiUnavailableException(item.id, error)
        }
    }

    fun artworkFileFor(item: MidiLibraryItem): File? = item.artworkFileName
        ?.safeArtworkFileName()
        ?.let { name -> File(artworkDir, name) }
        ?.takeIf { file ->
            runCatching { file.isFile && file.canonicalFile.parentFile == artworkDir.canonicalFile }.getOrDefault(false)
        }

    private fun cleanupUnusedArtwork(snapshot: LibrarySnapshot) {
        val referenced = (snapshot.files + snapshot.linkedFiles).mapNotNull { it.artworkFileName }.toSet()
        artworkDir.listFiles()?.filterNot { it.name in referenced }?.forEach { file -> runCatching { file.delete() } }
    }

    @Synchronized
    fun exportBackupJson(): String {
        val snapshot = load()
        val root = JSONObject()
        root.put("version", 3)
        root.put("bundledDemosEnabled", snapshot.bundledDemosEnabled)
        root.put("files", JSONArray().also { array ->
            snapshot.files.forEach { item ->
                val file = fileFor(item)
                array.put(JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("originalName", item.originalName)
                    put("storedFileName", item.storedFileName)
                    put("durationUs", item.durationUs)
                    put("importedAtMs", item.importedAtMs)
                    put("notes", item.notes)
                    item.artworkFileName?.safeArtworkFileName()?.let { put("artworkFileName", it) }
                    // A backup with a missing payload cannot be safely restored.
                    // Let the caller report export failure instead of claiming success.
                    put("contentBase64", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
                })
            }
        })
        root.put("artwork", JSONArray().also { array ->
            snapshot.files.mapNotNull { artworkFileFor(it) }.distinctBy { it.name }.forEach { file ->
                array.put(JSONObject().apply {
                    put("storedFileName", file.name)
                    put("contentBase64", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
                })
            }
        })
        root.put("linkedFiles", linkedFilesJson(snapshot.linkedFiles))
        root.put("playlists", JSONArray().also { array ->
            snapshot.playlists.forEach { playlist ->
                array.put(JSONObject().apply {
                    put("id", playlist.id)
                    put("name", playlist.name)
                    put("createdAtMs", playlist.createdAtMs)
                    playlist.colorHex?.takeIf { it.isNotBlank() }?.let { put("colorHex", it) }
                    put("itemIds", JSONArray().also { ids ->
                        playlist.itemIds.forEach { ids.put(it) }
                    })
                })
            }
        })
        return root.toString(2)
    }

    @Synchronized
    fun restoreBackupJson(json: String): LibrarySnapshot {
        val previous = load()
        val root = JSONObject(json)
        // Restore replaces the current catalog. Never treat unrelated or incomplete JSON
        // as an empty backup, or silently skip entries before deleting the old files.
        val fileArray = root.getJSONArray("files")
        val artworkArray = if (root.has("artwork")) root.getJSONArray("artwork") else JSONArray()
        val backupPlaylists = if (root.has("playlists")) root.getJSONArray("playlists").toPlaylists(strict = true)
            else emptyList()
        require(backupPlaylists.map { it.id }.distinct().size == backupPlaylists.size) {
            "Duplicate playlist IDs in backup"
        }
        val restoredFiles = mutableListOf<MidiLibraryItem>()
        val newArtifacts = mutableListOf<File>()
        val updated = try {
            val restoredArtwork = mutableMapOf<String, String>()
            for (index in 0 until artworkArray.length()) {
                val obj = artworkArray.optJSONObject(index) ?: continue
                val sourceName = obj.optString("storedFileName").safeArtworkFileName() ?: continue
                val encoded = obj.optString("contentBase64", "")
                if (encoded.isBlank()) continue
                require(encoded.length <= ((MAX_ARTWORK_BYTES + 2) / 3) * 4 + 1024) { "Album artwork exceeds 20 MB." }
                val bytes = Base64.decode(encoded, Base64.DEFAULT)
                require(bytes.size <= MAX_ARTWORK_BYTES) { "Album artwork exceeds 20 MB." }
                check(artworkDir.isDirectory || artworkDir.mkdirs()) { "Could not create the artwork directory." }
                val file = File(artworkDir, "${UUID.randomUUID()}.${sourceName.artworkExtension()}")
                newArtifacts += file
                file.writeBytes(bytes)
                restoredArtwork[sourceName] = file.name
            }
            for (index in 0 until fileArray.length()) {
                val obj = fileArray.getJSONObject(index)
                val encoded = obj.getString("contentBase64")
                require(encoded.isNotBlank()) { "Missing MIDI content at index $index" }
                val id = obj.optString("id", UUID.randomUUID().toString())
                require(id.isNotBlank()) { "Invalid MIDI library entry at index $index" }
                val bytes = Base64.decode(encoded, Base64.DEFAULT)
                // Valid base64 can still contain a truncated or unrelated file.
                MidiFileParser.parse(bytes, obj.optString("originalName", "Restored MIDI"))
                // New local names keep both path traversal and an interrupted restore from damaging existing files.
                val storedName = "${UUID.randomUUID()}.mid"
                val file = File(midiDir, storedName)
                newArtifacts += file
                file.writeBytes(bytes)
                restoredFiles += MidiLibraryItem(
                    id = id,
                    title = obj.optString("title", obj.optString("originalName", "Restored MIDI").removeMidiExtension()),
                    originalName = obj.optString("originalName", File(obj.optString("storedFileName", storedName)).name),
                    storedFileName = storedName,
                    durationUs = obj.optLong("durationUs", 0L),
                    importedAtMs = obj.optLong("importedAtMs", System.currentTimeMillis()),
                    notes = obj.optString("notes", ""),
                    artworkFileName = restoredArtwork[obj.optString("artworkFileName")]
                )
            }
            // Device links retain metadata and positions even when permissions or sources are missing.
            // A backup cannot transfer Android's URI permissions to another installation.
            val linkedFiles = if (root.has("linkedFiles")) root.getJSONArray("linkedFiles").toMidiFiles(linked = true)
                else emptyList()
            val restoredIds = (restoredFiles + linkedFiles).map { it.id }.toSet()
            require(restoredIds.size == restoredFiles.size + linkedFiles.size) { "Duplicate MIDI library entry IDs" }
            val playlists = backupPlaylists.map { playlist ->
                playlist.copy(itemIds = playlist.itemIds.filter { it in restoredIds })
            }
            save(
                LibrarySnapshot(
                    files = restoredFiles,
                    playlists = playlists,
                    bundledDemosEnabled = root.optBoolean("bundledDemosEnabled", true),
                    linkedFiles = linkedFiles
                ).normalizeImportedNames()
            )
        } catch (t: Throwable) {
            newArtifacts.forEach { file -> runCatching { file.delete() } }
            throw t
        }
        previous.files.forEach { item -> runCatching { fileFor(item).delete() } }
        cleanupUnusedArtwork(updated)
        return updated
    }

    @Synchronized
    private fun save(snapshot: LibrarySnapshot): LibrarySnapshot {
        // Also protects replacement operations, such as purge, that do not derive a snapshot.
        load()
        val retainedLinks = if (snapshot.linkedFiles.isEmpty()) snapshot.linkedFiles else {
            val referencedIds = snapshot.playlists.flatMap { it.itemIds }.toSet()
            snapshot.linkedFiles.filter { it.id in referencedIds }
        }
        val updated = if (retainedLinks.size == snapshot.linkedFiles.size) snapshot
            else snapshot.copy(linkedFiles = retainedLinks)
        cachedSnapshot?.takeIf {
            it.files === updated.files &&
                it.linkedFiles === updated.linkedFiles &&
                it.playlists === updated.playlists &&
                it.bundledDemosEnabled == updated.bundledDemosEnabled
        }?.let { return it }
        val referencedUris = updated.linkedFiles.mapNotNull { it.sourceUri }.toSet()
        val releasedPermissions = ownedSourceReadPermissions - referencedUris
        val previousOwnedPermissions = ownedSourceReadPermissions
        ownedSourceReadPermissions = ownedSourceReadPermissions.intersect(referencedUris)
        try {
            writeMetadata(updated)
        } catch (error: Throwable) {
            ownedSourceReadPermissions = previousOwnedPermissions
            throw error
        }
        val previousFiles = cachedSnapshot?.files
        val previousLinkedFiles = cachedSnapshot?.linkedFiles
        val previousPlaylists = cachedSnapshot?.playlists
        cachedSnapshot = updated
        if (updated.files !== previousFiles || updated.linkedFiles !== previousLinkedFiles) {
            indexedFilesSource = null
            indexedLinkedFilesSource = null
            indexedFilesById = emptyMap()
        }
        if (updated.playlists !== previousPlaylists) {
            indexedPlaylistsSource = null
            indexedPlaylistsById = emptyMap()
        }
        releasedPermissions.forEach { releaseReadPermission(Uri.parse(it)) }
        return updated
    }

    private fun writeMetadata(snapshot: LibrarySnapshot) {
        val root = JSONObject()
        root.put("nameNormalizationVersion", IMPORTED_NAME_NORMALIZATION_VERSION)
        root.put("bundledDemosEnabled", snapshot.bundledDemosEnabled)
        root.put("linkedFiles", linkedFilesJson(snapshot.linkedFiles))
        root.put("ownedSourceReadPermissions", JSONArray(ownedSourceReadPermissions.toList()))
        root.put("files", JSONArray().also { array ->
            snapshot.files.forEach { item ->
                array.put(JSONObject().apply {
                    put("id", item.id)
                    put("title", item.title)
                    put("originalName", item.originalName)
                    put("storedFileName", item.storedFileName)
                    put("durationUs", item.durationUs)
                    put("importedAtMs", item.importedAtMs)
                    put("notes", item.notes)
                    item.artworkFileName?.safeArtworkFileName()?.let { put("artworkFileName", it) }
                })
            }
        })
        root.put("playlists", JSONArray().also { array ->
            snapshot.playlists.forEach { playlist ->
                array.put(JSONObject().apply {
                    put("id", playlist.id)
                    put("name", playlist.name)
                    put("createdAtMs", playlist.createdAtMs)
                    playlist.colorHex?.takeIf { it.isNotBlank() }?.let { put("colorHex", it) }
                    put("itemIds", JSONArray().also { ids -> playlist.itemIds.forEach { ids.put(it) } })
                })
            }
        })
        val output = atomicMetadataFile.startWrite()
        try {
            output.write(root.toString().toByteArray(Charsets.UTF_8))
            output.flush()
            atomicMetadataFile.finishWrite(output)
        } catch (t: Throwable) {
            atomicMetadataFile.failWrite(output)
            throw t
        }
    }

    private fun filesById(snapshot: LibrarySnapshot): Map<String, MidiLibraryItem> {
        if (indexedFilesSource !== snapshot.files || indexedLinkedFilesSource !== snapshot.linkedFiles) {
            indexedFilesSource = snapshot.files
            indexedLinkedFilesSource = snapshot.linkedFiles
            indexedFilesById = (snapshot.files + snapshot.linkedFiles).associateBy { it.id }
        }
        return indexedFilesById
    }

    private fun playlistsById(snapshot: LibrarySnapshot): Map<String, MidiPlaylist> {
        if (indexedPlaylistsSource !== snapshot.playlists) {
            indexedPlaylistsSource = snapshot.playlists
            indexedPlaylistsById = snapshot.playlists.associateBy { it.id }
        }
        return indexedPlaylistsById
    }

    private fun linkedFilesJson(items: List<MidiLibraryItem>): JSONArray = JSONArray().also { array ->
        items.forEach { item ->
            array.put(JSONObject().apply {
                put("id", item.id)
                put("title", item.title)
                put("originalName", item.originalName)
                put("durationUs", item.durationUs)
                put("importedAtMs", item.importedAtMs)
                put("notes", item.notes)
                put("sourceUri", item.sourceUri)
            })
        }
    }

    private fun JSONArray.toMidiFiles(linked: Boolean = false): List<MidiLibraryItem> = buildList {
        for (i in 0 until length()) {
            val obj = getJSONObject(i)
            val sourceUri = if (linked) obj.getString("sourceUri") else null
            require(obj.getString("id").isNotBlank() && if (linked) {
                Uri.parse(requireNotNull(sourceUri)).let { it.scheme == "content" && !it.authority.isNullOrBlank() }
            } else obj.getString("storedFileName").isNotBlank()) {
                "Invalid MIDI library entry at index $i"
            }
            add(
                MidiLibraryItem(
                    id = obj.optString("id"),
                    title = obj.optString("title"),
                    originalName = obj.optString("originalName"),
                    storedFileName = if (linked) "" else obj.optString("storedFileName"),
                    durationUs = obj.optLong("durationUs", 0L),
                    importedAtMs = obj.optLong("importedAtMs", 0L),
                    notes = obj.optString("notes", ""),
                    artworkFileName = if (linked) null else obj.optString("artworkFileName").safeArtworkFileName(),
                    sourceUri = sourceUri
                )
            )
        }
    }

    private fun JSONArray.toPlaylists(strict: Boolean = false): List<MidiPlaylist> = buildList {
        for (i in 0 until length()) {
            val obj = if (strict) getJSONObject(i) else optJSONObject(i) ?: continue
            if (strict) require(obj.getString("id").isNotBlank()) { "Invalid playlist at index $i" }
            val idsArray = if (strict) obj.getJSONArray("itemIds") else obj.optJSONArray("itemIds") ?: JSONArray()
            val ids = buildList {
                for (j in 0 until idsArray.length()) {
                    val id = if (strict) idsArray.getString(j) else idsArray.optString(j)
                    if (strict) require(id.isNotBlank()) { "Invalid playlist item at index $j" }
                    add(id)
                }
            }.filter { it.isNotBlank() }
            add(
                MidiPlaylist(
                    id = obj.optString("id"),
                    name = obj.optString("name", "Playlist"),
                    itemIds = ids,
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    colorHex = obj.optString("colorHex").takeIf { it.matches(Regex("^#[0-9A-Fa-f]{6}$")) }
                )
            )
        }
    }.filter { it.id.isNotBlank() }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
            }
        }.getOrNull()
    }

    private fun readMidiEntriesFromZip(bytes: ByteArray): List<ZipMidiEntry> = buildList {
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                try {
                    if (!entry.isDirectory && entry.name.isMidiFileName()) {
                        val displayName = entry.name.zipEntryDisplayName()
                        add(ZipMidiEntry(displayName, zip.readBytes()))
                    }
                } finally {
                    zip.closeEntry()
                }
            }
        }
    }

    private fun String.zipEntryDisplayName(): String {
        val name = substringAfterLast('/').substringAfterLast('\\').trim()
        return name
            .ifBlank { "Imported MIDI ${System.currentTimeMillis()}.mid" }
            .normalizeImportedFileName(
                extension = MidiFileExtension.Midi,
                replaceHyphenSymbols = true
            )
    }

    private fun String.removeMidiExtension(): String =
        replace(Regex("\\.(mid|midi)$", RegexOption.IGNORE_CASE), "")

    private fun String.isPlaceholderMidiTitle(): Boolean =
        trim().equals("control track", ignoreCase = true)

    private fun String.removeZipExtension(): String =
        replace(Regex("\\.zip$", RegexOption.IGNORE_CASE), "")

    private fun String.ensureMidiExtension(): String =
        if (endsWith(".mid", ignoreCase = true) || endsWith(".midi", ignoreCase = true)) this else "$this.mid"

    private fun String.isMidiFileName(): Boolean =
        endsWith(".mid", ignoreCase = true) || endsWith(".midi", ignoreCase = true)

    private fun String.artworkExtension(): String = substringAfterLast('.', "").lowercase(Locale.ROOT)

    private fun String.safeArtworkFileName(): String? = takeIf {
        it.isNotBlank() && it.length <= 255 && it.artworkExtension() in ARTWORK_EXTENSIONS &&
            it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*")) && ".." !in it
    }

    private fun String.isZipFileName(): Boolean =
        endsWith(".zip", ignoreCase = true)

    private fun String.isZipMimeType(): Boolean =
        equals("application/zip", ignoreCase = true) ||
            equals("application/x-zip", ignoreCase = true) ||
            equals("application/x-zip-compressed", ignoreCase = true)

    private fun ByteArray.hasZipHeader(): Boolean =
        size >= 4 &&
            this[0] == 0x50.toByte() &&
            this[1] == 0x4B.toByte() &&
            (
                (this[2] == 0x03.toByte() && this[3] == 0x04.toByte()) ||
                    (this[2] == 0x05.toByte() && this[3] == 0x06.toByte()) ||
                    (this[2] == 0x07.toByte() && this[3] == 0x08.toByte())
            )

    private fun String.toZipPlaylistTitle(): String {
        val name = normalizeImportedFileName(
            extension = MidiFileExtension.Zip,
            replaceHyphenSymbols = true
        )
            .removeZipExtension()
            .normalizeImportedTitleText(replaceHyphenSymbols = true)
        return name.ifBlank { "Imported Playlist" }
    }

    private fun LibrarySnapshot.normalizeImportedNames(): LibrarySnapshot {
        val zipImportedIds = files
            .filter { it.isZipImported() }
            .map { it.id }
            .toSet()
        if (zipImportedIds.isEmpty()) {
            val normalizedFiles = files.map { item ->
                item.copy(
                    title = item.title.normalizeImportedTitleText(replaceHyphenSymbols = false),
                    originalName = item.originalName.repairImportedText(),
                    notes = item.notes.repairImportedText()
                )
            }
            val normalizedPlaylists = playlists.map { playlist ->
                playlist.copy(name = playlist.name.normalizeImportedTitleText(replaceHyphenSymbols = false))
            }
            return copy(files = normalizedFiles, playlists = normalizedPlaylists)
        }

        val normalizedFiles = files.map { item ->
            val isZipImported = item.id in zipImportedIds
            val originalName = if (isZipImported) {
                item.originalName.normalizeImportedFileName(
                    extension = MidiFileExtension.Midi,
                    replaceHyphenSymbols = true
                )
            } else {
                item.originalName.repairImportedText()
            }
            val title = if (isZipImported) {
                originalName
                    .removeMidiExtension()
                    .normalizeImportedTitleText(replaceHyphenSymbols = true)
            } else {
                item.title
                    .normalizeImportedTitleText(replaceHyphenSymbols = false)
                    .ifBlank {
                        originalName
                            .removeMidiExtension()
                            .normalizeImportedTitleText(replaceHyphenSymbols = false)
                    }
            }
            item.copy(
                title = title,
                originalName = originalName,
                notes = if (isZipImported) item.notes.normalizeImportedNotes() else item.notes.repairImportedText()
            )
        }
        val normalizedPlaylists = playlists.map { playlist ->
            val isZipPlaylist = playlist.itemIds.any { it in zipImportedIds }
            playlist.copy(name = playlist.name.normalizeImportedTitleText(replaceHyphenSymbols = isZipPlaylist))
        }
        return copy(files = normalizedFiles, playlists = normalizedPlaylists)
    }

    private fun MidiLibraryItem.isZipImported(): Boolean =
        notes.trimStart().startsWith("Imported from ")

    private fun String.normalizeImportedNotes(): String {
        val repaired = repairImportedText()
        val prefix = "Imported from "
        if (!repaired.trimStart().startsWith(prefix)) return repaired
        val leadingWhitespace = repaired.takeWhile { it.isWhitespace() }
        val withoutLeading = repaired.trimStart()
        val parts = withoutLeading.split(";", limit = 2)
        val archiveName = parts[0]
            .removePrefix(prefix)
            .normalizeImportedFileName(
                extension = MidiFileExtension.Zip,
                replaceHyphenSymbols = true
            )
        val firstPart = "$prefix$archiveName"
        return leadingWhitespace + if (parts.size == 1) firstPart else "$firstPart;${parts[1]}"
    }

    private fun String.normalizeImportedFileName(
        extension: MidiFileExtension,
        replaceHyphenSymbols: Boolean
    ): String {
        val repaired = substringAfterLast('/')
            .substringAfterLast('\\')
            .repairImportedText()
            .trim()
        val suffix = extension.regex.find(repaired)?.value ?: extension.defaultSuffix
        val base = extension.regex
            .replace(repaired, "")
            .normalizeImportedTitleText(replaceHyphenSymbols = replaceHyphenSymbols)
            .ifBlank { "${extension.fallbackBase} ${System.currentTimeMillis()}" }
        return "$base$suffix"
    }

    private fun String.normalizeImportedTitleText(replaceHyphenSymbols: Boolean): String {
        var text = repairImportedText()
            .replace('_', ' ')
        if (replaceHyphenSymbols) {
            text = text.replace(Regex("\\s*[-\\u2010\\u2011\\u2012\\u2013\\u2014\\u2015]+\\s*"), " ")
        }
        return text
            .trim()
            .replace(Regex("\\s+"), " ")
    }

    private fun String.repairImportedText(): String =
        replace("\u0081e", "'")
            .replace("\u0081f", "'")
            .replace("\u0081g", "\"")
            .replace("\u0081h", "\"")
            .replace("\u00E2\u0080\u0098", "'")
            .replace("\u00E2\u0080\u0099", "'")
            .replace("\u00E2\u0080\u009C", "\"")
            .replace("\u00E2\u0080\u009D", "\"")
            .replace("\u00E2\u0080\u0093", "-")
            .replace("\u00E2\u0080\u0094", "-")
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')
            .replace('\u201A', '\'')
            .replace('\u201B', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .replace('\u201E', '"')
            .replace('\u0091', '\'')
            .replace('\u0092', '\'')
            .replace('\u0093', '"')
            .replace('\u0094', '"')
            .replace(Regex("[\\u0000-\\u001F\\u007F-\\u009F]"), " ")
}
