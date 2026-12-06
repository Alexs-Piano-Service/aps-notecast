package com.alexanderpeppe.pianobeam.testing

import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import com.alexanderpeppe.pianobeam.BuildConfig
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.LastPlaybackSnapshot
import com.alexanderpeppe.pianobeam.data.MidiLibraryItem
import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import com.alexanderpeppe.pianobeam.service.NoteCastService
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors

/** ADB transport for the explicitly requested hardware suite. Never compiled into release. */
class HardwareTestProvider : ContentProvider() {
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "notecast-hardware-test").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val mutex = Mutex()
    private var service: NoteCastService? = null
    private var binding: CompletableDeferred<NoteCastService>? = null
    private var connection: ServiceConnection? = null
    private var session: Session? = null
    private var lastSessionError: String? = null

    private data class Session(
        val lease: HardwareTestLease,
        val settings: AppSettings,
        val volumePercent: Int,
        val lastPlayback: LastPlaybackSnapshot,
        val directory: File,
        val items: MutableMap<String, MidiLibraryItem> = linkedMapOf(),
        var bytes: Long = 0,
        var ownedRecordingId: String? = null
    )

    override fun onCreate(): Boolean {
        File(requireNotNull(context).cacheDir, "hardware-test").deleteRecursively()
        HardwareTestHooks.serviceDestroyed = {
            scope.launch {
                mutex.withLock {
                    service = null
                    binding = null
                    lastSessionError = if (session != null) "Service destroyed during hardware test" else lastSessionError
                    clearSession()
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(1_000)
                mutex.withLock {
                    val current = session ?: return@withLock
                    if (current.lease.expired()) {
                        lastSessionError = "Hardware test lease expired; playback stopped and session restored"
                        runCatching { finishSession(requireNotNull(service)) }
                            .onFailure { lastSessionError = "Lease cleanup failed: ${it.message}" }
                    }
                }
            }
        }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        // ContentProvider.call does not automatically enforce the manifest read/write permission.
        requireNotNull(context).enforceCallingPermission("android.permission.DUMP", "Hardware tests require ADB shell")
        val identity = Binder.clearCallingIdentity()
        try {
            val response = try {
                require(method == "command") { "Only method=command is supported" }
                require(arg != null && arg.length <= 1_500_000) { "Missing or oversized command" }
                val command = JSONObject(String(Base64.getDecoder().decode(arg), Charsets.UTF_8))
                val result = runBlocking {
                    withTimeout(15_000) {
                        withContext(dispatcher) { mutex.withLock { execute(command, bindService()) } }
                    }
                }
                JSONObject().put("ok", true).put("result", result)
            } catch (error: Exception) {
                JSONObject().put("ok", false).put("error", error.message ?: error.javaClass.simpleName)
            }
            return Bundle().apply {
                putString("result", Base64.getEncoder().encodeToString(response.toString().toByteArray(Charsets.UTF_8)))
            }
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private suspend fun bindService(): NoteCastService {
        service?.let { return it }
        binding?.let { return it.await() }
        val pending = CompletableDeferred<NoteCastService>()
        binding = pending
        withContext(Dispatchers.Main) {
            val callback = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    val connected = (binder as? NoteCastService.LocalBinder)?.service()
                    if (connected == null) pending.completeExceptionally(IllegalStateException("Unexpected service binder"))
                    else pending.complete(connected)
                }
                override fun onServiceDisconnected(name: ComponentName?) {
                    pending.completeExceptionally(IllegalStateException("MIDI service disconnected"))
                    HardwareTestHooks.onServiceDestroyed()
                }
                override fun onNullBinding(name: ComponentName?) {
                    pending.completeExceptionally(IllegalStateException("MIDI service returned no binder"))
                }
            }
            connection = callback
            if (!requireNotNull(context).bindService(
                    Intent(context, NoteCastService::class.java), callback, Context.BIND_AUTO_CREATE)) {
                pending.completeExceptionally(IllegalStateException("Could not bind MIDI service"))
            }
        }
        return try { pending.await().also { service = it } } finally { binding = null }
    }

    internal suspend fun execute(request: JSONObject, service: NoteCastService): JSONObject {
        val command = request.string("command")
        val keys = when (command) {
            "begin", "end", "status", "pause", "resume", "stop", "panic", "devices",
            "record-start", "record-snapshot", "record-cancel", "disconnect" -> emptySet()
            "connect" -> setOf("address")
            "settings" -> setOf("settings", "volumePercent")
            "load" -> setOf("name", "midiBase64")
            "play" -> setOf("itemIds", "playlist")
            "seek" -> setOf("progressUs")
            "trace" -> setOf("since", "limit")
            else -> error("Unknown command: $command")
        }
        request.requireKeys(keys + setOf("command", "token"))
        val current = session
        if (current != null && command != "begin") {
            // A second terminal may inspect a session without extending its owner's lease.
            if (command != "status" || request.has("token")) current.lease.authorize(request.string("token"))
        } else if (command !in setOf("begin", "status", "devices", "connect", "disconnect")) {
            error("No active hardware test session; call begin first")
        }
        return when (command) {
            "begin" -> {
                require(current == null) { "A hardware test session is already active" }
                withContext(Dispatchers.Main) {
                    service.hardwareTestRequireIdle()
                    require(service.state.value.connection.connected) { "Connect a MIDI controller before beginning a hardware test" }
                    val directory = File(requireNotNull(context).cacheDir, "hardware-test/${UUID.randomUUID()}")
                    check(directory.mkdirs()) { "Could not create fixture directory" }
                    session = Session(HardwareTestLease(UUID.randomUUID().toString()), service.hardwareTestSettings(),
                        service.state.value.volumePercent, service.state.value.lastPlayback, directory)
                }
                lastSessionError = null
                HardwareTestHooks.trace.begin()
                JSONObject().put("token", requireNotNull(session).lease.token).put("leaseSeconds", 30)
                    .put("status", status(service))
            }
            "status" -> status(service)
            "devices" -> {
                withContext(Dispatchers.Main) { service.refreshKnownDevices() }
                JSONObject().put("devices", JSONArray(service.state.value.bleDevices.map {
                    JSONObject().put("name", it.name).put("address", it.address)
                        .put("source", it.source).put("connectable", it.connectable)
                })).put("status", status(service))
            }
            "connect" -> {
                require(current == null) { "Connect before beginning a test session" }
                val address = request.string("address")
                require(address.isNotBlank() && address.length <= 200) { "Invalid device address" }
                withContext(Dispatchers.Main) {
                    service.hardwareTestRequireIdle()
                    service.connect(address)
                }
                status(service)
            }
            "disconnect" -> {
                require(current == null) { "End the test session before disconnecting" }
                withContext(Dispatchers.Main) {
                    service.hardwareTestRequireIdle()
                    service.disconnect()
                }
                status(service)
            }
            "settings" -> {
                val patch = if (request.has("settings")) request.get("settings") as? JSONObject
                    ?: error("settings must be an object") else JSONObject()
                val settings = HardwareTestSettings.patch(service.hardwareTestSettings(), patch, requireNotNull(current).items.keys)
                val volume = if (request.has("volumePercent")) request.int("volumePercent", 0..100) else null
                withContext(Dispatchers.Main) {
                    service.hardwareTestApplySettings(settings)
                    volume?.let { service.setVolume(it) }
                    service.hardwareTestBarrier()
                }
                JSONObject().put("settings", HardwareTestSettings.json(service.hardwareTestSettings()))
                    .put("volumePercent", service.state.value.volumePercent)
            }
            "load" -> load(request, requireNotNull(current))
            "play" -> {
                require(service.state.value.connection.connected) { "MIDI controller disconnected" }
                val ids = request.array("itemIds")
                require(ids.length() in 1..32) { "itemIds must contain between 1 and 32 fixture IDs" }
                val items = (0 until ids.length()).map {
                    val id = ids.get(it) as? String ?: error("itemIds must be strings")
                    requireNotNull(current).items[id] ?: error("Unknown fixture ID: $id")
                }
                val playlist = if (request.has("playlist")) request.boolean("playlist") else false
                require(playlist || items.size == 1) { "Multiple items require playlist=true" }
                withContext(Dispatchers.Main) { service.hardwareTestPlay(items, playlist) }
                status(service)
            }
            "pause" -> {
                withContext(Dispatchers.Main) { service.pausePlayback(); service.hardwareTestBarrier() }
                status(service)
            }
            "resume" -> {
                withContext(Dispatchers.Main) { service.resumePlayback(); service.hardwareTestBarrier() }
                status(service)
            }
            "seek" -> {
                val progressUs = request.long("progressUs", 0..Long.MAX_VALUE)
                require(service.state.value.playback.isActive) { "Playback is not active" }
                require(progressUs <= service.state.value.playback.durationUs) { "Seek exceeds song duration" }
                withContext(Dispatchers.Main) { service.seekPlayback(progressUs); service.hardwareTestBarrier() }
                status(service)
            }
            "stop" -> {
                withContext(Dispatchers.Main) { service.hardwareTestStop() }
                status(service)
            }
            "panic" -> {
                withContext(Dispatchers.Main) { service.hardwareTestPanic() }
                status(service)
            }
            "trace" -> HardwareTestHooks.trace.page(
                if (request.has("since")) request.long("since", 0..Long.MAX_VALUE) else 0,
                if (request.has("limit")) request.int("limit", 1..500) else 500)
            "record-start" -> {
                val owner = requireNotNull(current)
                withContext(Dispatchers.Main) {
                    service.hardwareTestRequireIdle()
                    require(service.state.value.connection.connected) { "Connect a MIDI input first" }
                    service.hardwareTestApplySettings(service.hardwareTestSettings().copy(
                        recordingCountdownSeconds = 0, autoTrimRecordingSilence = true,
                        recordingTargetPlaylistId = null
                    ))
                    try {
                        service.startRecording("Hardware test recording")
                    } finally {
                        owner.ownedRecordingId = service.hardwareTestRecordingId()
                    }
                    check(service.state.value.recording.isRecording) { "Recording could not start" }
                }
                status(service)
            }
            "record-snapshot" -> {
                val ownedId = requireNotNull(requireNotNull(current).ownedRecordingId) { "No recording owned by this test session" }
                val recording = requireNotNull(service.hardwareTestRecordingSnapshot(ownedId)) { "No MIDI input captured" }
                require(recording.events.size <= 10_000 && recording.events.sumOf { it.data.size } <= 1_048_576) {
                    "Recording evidence exceeds the test bridge limit"
                }
                JSONObject().put("events", JSONArray(recording.events.map {
                    JSONObject().put("timeUs", it.timeUs).put("data", JSONArray(it.data.map { byte -> byte.toInt() and 255 }))
                })).put("midiBase64", Base64.getEncoder().encodeToString(recording.midiBytes()))
                    .put("durationUs", recording.durationUs)
            }
            "record-cancel" -> {
                val ownedId = requireNotNull(requireNotNull(current).ownedRecordingId) { "No recording owned by this test session" }
                service.hardwareTestCancelRecording(ownedId)
                current.ownedRecordingId = null
                status(service)
            }
            "end" -> {
                finishSession(service)
                status(service)
            }
            else -> error("Unknown command")
        }
    }

    private fun load(request: JSONObject, current: Session): JSONObject {
        val name = request.string("name")
        require(name.length in 1..120 && '/' !in name && '\\' !in name) { "name must be a plain filename of 1 to 120 characters" }
        require(current.items.size < 32) { "At most 32 fixtures may be loaded per session" }
        val encoded = request.string("midiBase64")
        require(encoded.length <= 1_398_104) { "Fixture exceeds 1 MiB" }
        val bytes = Base64.getDecoder().decode(encoded)
        require(bytes.size in 14..1_048_576) { "Fixture must be a MIDI file of at most 1 MiB" }
        require(current.bytes + bytes.size <= 8 * 1024 * 1024) { "Session fixtures exceed 8 MiB" }
        require(bytes.take(4).toByteArray().contentEquals("MThd".toByteArray(Charsets.US_ASCII))) { "Fixture must use Standard MIDI File format" }
        val parsed = MidiFileParser.parse(bytes, name)
        require(parsed.durationUs in 1..600_000_000L) { "Fixture duration must be between 1 microsecond and 10 minutes" }
        val id = "hardware-test-${UUID.randomUUID()}"
        val file = File(current.directory, "$id.mid")
        file.writeBytes(bytes)
        val item = MidiLibraryItem(id, name, name, file.name, parsed.durationUs, System.currentTimeMillis())
        current.items[id] = item
        current.bytes += bytes.size
        HardwareTestHooks.files[id] = file
        return JSONObject().put("itemId", id).put("durationUs", parsed.durationUs)
    }

    private fun status(service: NoteCastService): JSONObject {
        val state = service.state.value
        val (nextSequence, dropped) = HardwareTestHooks.trace.metadata()
        return JSONObject().put("protocolVersion", 1)
            .put("appVersion", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
            .put("debug", BuildConfig.DEBUG).put("connected", state.connection.connected)
            .put("deviceName", state.connection.deviceName ?: JSONObject.NULL)
            .put("address", state.connection.address ?: JSONObject.NULL)
            .put("mode", state.playback.mode.name)
            .put("currentItemId", state.playback.currentItemId ?: JSONObject.NULL)
            .put("progressUs", state.playback.progressUs).put("durationUs", state.playback.durationUs)
            .put("volumePercent", state.volumePercent).put("error", state.playback.error ?: JSONObject.NULL)
            .put("sessionActive", session != null).put("traceNextSequence", nextSequence)
            .put("traceDropped", dropped).put("lastSessionError", lastSessionError ?: JSONObject.NULL)
            .put("recording", JSONObject().put("active", state.recording.isRecording)
                .put("pending", state.recording.hasPendingRecording).put("saving", state.recording.isSaving)
                .put("eventCount", state.recording.eventCount).put("durationUs", state.recording.durationUs))
    }

    private suspend fun finishSession(service: NoteCastService) {
        val current = requireNotNull(session) { "No active session" }
        // Restoration survives an interrupted ADB command; each stage remains bounded.
        withContext(NonCancellable) {
            var failure: Throwable? = null
            current.ownedRecordingId?.let { ownedId ->
                try {
                    withTimeout(5_000) { service.hardwareTestCancelRecording(ownedId) }
                } catch (error: Exception) { failure = error }
            }
            try {
                withTimeout(5_000) { withContext(Dispatchers.Main) { service.hardwareTestStop(); service.hardwareTestPanic() } }
            } catch (error: Exception) { if (failure == null) failure = error }
            try {
                withTimeout(5_000) {
                    withContext(Dispatchers.Main) {
                        service.hardwareTestApplySettings(current.settings)
                        service.setVolume(current.volumePercent)
                        service.hardwareTestBarrier()
                        service.hardwareTestRestoreLastPlayback(current.lastPlayback)
                    }
                }
            } catch (error: Exception) { if (failure == null) failure = error }
            finally { clearSession() }
            failure?.let { throw IllegalStateException("Session cleanup failed: ${it.message}", it) }
        }
    }

    private fun clearSession() {
        HardwareTestHooks.trace.end()
        HardwareTestHooks.files.clear()
        session?.directory?.deleteRecursively()
        session = null
    }

    override fun shutdown() {
        scope.cancel()
        connection?.let { runCatching { requireNotNull(context).unbindService(it) } }
        dispatcher.close()
        super.shutdown()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
