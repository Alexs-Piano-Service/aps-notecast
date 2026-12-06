package com.alexanderpeppe.pianobeam.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.alexanderpeppe.pianobeam.BuildConfig
import com.alexanderpeppe.pianobeam.MainActivity
import com.alexanderpeppe.pianobeam.R
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppUiState
import com.alexanderpeppe.pianobeam.data.BleMidiDeviceItem
import com.alexanderpeppe.pianobeam.data.ConnectionUiState
import com.alexanderpeppe.pianobeam.data.ExternalMidiSource
import com.alexanderpeppe.pianobeam.data.ImportUiState
import com.alexanderpeppe.pianobeam.data.KuhmannMidiResult
import com.alexanderpeppe.pianobeam.data.KuhmannSearchUiState
import com.alexanderpeppe.pianobeam.data.LastPlaybackSnapshot
import com.alexanderpeppe.pianobeam.data.LibrarySnapshot
import com.alexanderpeppe.pianobeam.data.MidiChannelControl
import com.alexanderpeppe.pianobeam.data.MidiLibraryItem
import com.alexanderpeppe.pianobeam.data.MidiPlaylist
import com.alexanderpeppe.pianobeam.data.MidiRepository
import com.alexanderpeppe.pianobeam.data.PedalOutputMode
import com.alexanderpeppe.pianobeam.data.PedalValueMode
import com.alexanderpeppe.pianobeam.data.PlaybackAdvanceMode
import com.alexanderpeppe.pianobeam.data.PlaybackChannelInfo
import com.alexanderpeppe.pianobeam.data.PlaybackMode
import com.alexanderpeppe.pianobeam.data.PlaybackUiState
import com.alexanderpeppe.pianobeam.data.PendingRecording
import com.alexanderpeppe.pianobeam.data.RecordingRecoveryStore
import com.alexanderpeppe.pianobeam.data.RecordingUiState
import com.alexanderpeppe.pianobeam.data.RepeatMode
import com.alexanderpeppe.pianobeam.data.VolumeControlMode
import com.alexanderpeppe.pianobeam.data.channelAssignmentSignatureForSong
import com.alexanderpeppe.pianobeam.data.channelAssignmentsForSong
import com.alexanderpeppe.pianobeam.data.channelControlsForSong
import com.alexanderpeppe.pianobeam.data.displayTitle
import com.alexanderpeppe.pianobeam.data.formatClockTime
import com.alexanderpeppe.pianobeam.data.instrumentOverrideSignatureForSong
import com.alexanderpeppe.pianobeam.data.effectiveInstrumentOverrideForSong
import com.alexanderpeppe.pianobeam.data.instrumentOverridesForSong
import com.alexanderpeppe.pianobeam.midi.GeneralMidi
import com.alexanderpeppe.pianobeam.midi.MidiChannelRouter
import com.alexanderpeppe.pianobeam.midi.MidiFileParser
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import com.alexanderpeppe.pianobeam.midi.MidiMergePolicy
import com.alexanderpeppe.pianobeam.midi.MidiPedalFanInState
import com.alexanderpeppe.pianobeam.midi.MidiPlaybackClock
import com.alexanderpeppe.pianobeam.midi.MidiPlaybackState
import com.alexanderpeppe.pianobeam.midi.MidiSeekIndex
import com.alexanderpeppe.pianobeam.midi.MidiSourceNoteLedger
import com.alexanderpeppe.pianobeam.midi.MidiSystemReset
import com.alexanderpeppe.pianobeam.midi.MidiStreamParser
import com.alexanderpeppe.pianobeam.net.ApsNetworkStatus
import com.alexanderpeppe.pianobeam.reporting.AppEventLog
import com.alexanderpeppe.pianobeam.testing.HardwareTestHooks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.coroutines.coroutineContext

class NoteCastService : Service() {
    companion object {
        private const val CHANNEL_ID = "pianobeam_playback"
        private const val NOTIFICATION_ID = 440
        private const val ACTION_PLAY_PAUSE = "com.alexanderpeppe.notecast.PLAY_PAUSE"
        private const val ACTION_PREVIOUS = "com.alexanderpeppe.notecast.PREVIOUS"
        private const val ACTION_NEXT = "com.alexanderpeppe.notecast.NEXT"
        private const val ACTION_STOP = "com.alexanderpeppe.notecast.STOP"
        private const val ACTION_DEBUG_SCAN = "com.alexanderpeppe.notecast.DEBUG_SCAN"
        private const val ACTION_DEBUG_DIAGNOSTICS = "com.alexanderpeppe.notecast.DEBUG_DIAGNOSTICS"
        private const val LOG_TAG = "NoteCastBle"
        private const val EXTERNAL_MIDI_SOURCES_ASSET = "external_midi_sources.json"
        private const val EXTERNAL_MIDI_SOURCES_ASSET_DIR = "external_midi_sources"
        private const val EXTERNAL_MIDI_SOURCES_LOCAL_DIR = "external_midi_sources"
        private const val KUHMANN_SEARCH_MAX_LIMIT = 100
        private const val KUHMANN_MAX_DOWNLOAD_BYTES = 5 * 1024 * 1024
        private const val SCAN_WINDOW_MS = 12_000L
        private const val AUTO_RECONNECT_SCAN_WINDOW_MS = 4_500L
        private const val RECENT_BLE_SCAN_TTL_MS = 60_000L
        private const val CONNECTION_ATTACH_VERIFY_DELAY_MS = 1_500L
        private const val BLE_MIDI_READY_SETTLE_MS = 2_000L
        private const val ROLL_SUSTAIN_NOTE = 18
        private const val PEDAL_BINARY_ON_THRESHOLD = 64
        private const val SCHEDULE_AHEAD_NS = 45_000_000L
        private const val START_DELAY_NS = 160_000_000L
        private const val PROGRESS_POST_INTERVAL_NS = 500_000_000L
        private const val MAX_TRACKED_NOTE_STACK = 127
        private const val PLAYBACK_THREAD_NAME = "NoteCastPlayback"
        private const val LIBRARY_THREAD_NAME = "NoteCastLibrary"
        private const val DIAGNOSTIC_FIRST_PIANO_NOTE = 21 // A0
        private const val DIAGNOSTIC_LAST_PIANO_NOTE = 108 // C8
        private const val DIAGNOSTIC_PEDAL_TEST_VELOCITY = 72
        private const val DIAGNOSTIC_PEDAL_TEST_HOLD_MS = 450L
        private val DIAGNOSTIC_PEDAL_TEST_CHORD = intArrayOf(60, 64, 67, 72) // C4, E4, G4, C5
        private const val PREFS_NAME = "pianobeam"
        private const val PREF_LAST_DEVICE_ADDRESS = "last_device_address"
        private const val PREF_LAST_DEVICE_NAME = "last_device_name"
        private const val PREF_KNOWN_DEVICES = "known_devices"
        private const val PREF_HIDDEN_DEVICES = "hidden_devices"
        private const val PREF_DEVICE_ALIASES = "device_aliases"
        private const val PREF_MANUAL_DISCONNECT = "manual_disconnect"

        private val MIDI_SERVICE_UUID: UUID = UUID.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")
        private val OPAQUE_BLE_NAME_REGEX = Regex("^[0-9A-Fa-f]{8,}$")
        private val MIDI_NAME_HINTS = listOf(
            "widi",
            "cme",
            "thru6",
            "thru 6",
            "midi",
            "md-bt",
            "ud-bt"
        )
        private val GENERIC_BLE_NAME_PREFIXES = listOf(
            "elk-ble"
        )
    }

    inner class LocalBinder : Binder() {
        fun service(): NoteCastService = this@NoteCastService
    }

    private val binder = LocalBinder()
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.Main.immediate)
    private val playbackDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, PLAYBACK_THREAD_NAME).apply {
            priority = Thread.NORM_PRIORITY + 1
        }
    }.asCoroutineDispatcher()
    private val libraryDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, LIBRARY_THREAD_NAME).apply {
            priority = Thread.NORM_PRIORITY - 1
        }
    }.asCoroutineDispatcher()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var repository: MidiRepository
    private lateinit var midiManager: MidiManager
    private lateinit var bluetoothManager: BluetoothManager
    private lateinit var prefs: SharedPreferences
    private lateinit var mediaSession: MediaSession
    private lateinit var mediaSessionVolumeProvider: VolumeProvider

    val sessionController: MediaController
        get() = mediaSession.controller

    private val devicesByAddress = linkedMapOf<String, BluetoothDevice>()
    private val bleScanItemsByAddress = linkedMapOf<String, BleMidiDeviceItem>()
    private val bleScanSeenAtMsByAddress = linkedMapOf<String, Long>()
    private val bleScanSeenAtMsByName = linkedMapOf<String, Long>()
    private val midiDevicesByConnectionId = linkedMapOf<String, MidiDeviceInfo>()
    private var scanCallback: ScanCallback? = null
    private var scanTimeoutJob: Job? = null
    private var kuhmannSearchJob: Job? = null
    private var kuhmannDownloadJob: Job? = null
    private var scanAutoConnectKnownDevices = false
    private var scanPreferredReconnectAddress: String? = null
    private var scanFallbackReconnectAddress: String? = null
    private var scanReconnectFallbackEnabled = false
    private var scanSessionId = 0L
    private var scanStartedAtMs = 0L
    private val scanResultCountsByAddress = linkedMapOf<String, Int>()
    private var lastScanSummary = "No BLE scan has completed yet."
    @Volatile
    private var autoReconnectPausedForDevicePicker = false
    private val midiDeviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(device: MidiDeviceInfo) {
            refreshAndroidMidiDevices()
        }

        override fun onDeviceRemoved(device: MidiDeviceInfo) {
            val removedConnectionId = midiConnectionId(device)
            val openedConnectionId = connectedMidiDeviceInfo?.let { midiConnectionId(it) }
            val removedCurrentDevice = connectedMidiDeviceInfo?.id == device.id ||
                sameConnectionTarget(openedConnectionId, removedConnectionId)
            refreshAndroidMidiDevices()
            val connection = _state.value.connection
            if (connection.connected && (sameConnectionTarget(connection.address, removedConnectionId) || removedCurrentDevice)) {
                handleConnectionLost(text(R.string.service_device_disconnected, connection.deviceName ?: text(R.string.service_midi_device_lower)))
            }
        }
    }
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    refreshBluetoothState()
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                        BluetoothAdapter.STATE_TURNING_OFF,
                        BluetoothAdapter.STATE_OFF -> handleBluetoothTurnedOff()
                        BluetoothAdapter.STATE_ON -> {
                            AppEventLog.append("Bluetooth turned on.")
                            refreshKnownDevices()
                            if (appSettings.autoReconnectEnabled) autoReconnectIfPossible()
                        }
                    }
                }
                BluetoothDevice.ACTION_PAIRING_REQUEST -> noteBluetoothPairingRequest(intent)
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> noteBluetoothBondStateChanged(intent)
                BluetoothDevice.ACTION_ACL_CONNECTED -> refreshKnownDevices()
                BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED -> noteBluetoothDeviceDisconnected(intent.bluetoothDeviceExtra())
            }
        }
    }
    private var bluetoothStateReceiverRegistered = false

    private var midiDevice: MidiDevice? = null
    private var connectedMidiDeviceInfo: MidiDeviceInfo? = null
    private var midiInputPort: MidiInputPort? = null
    private var midiOutputPort: MidiOutputPort? = null
    private var playbackJob: Job? = null
    private var recordingCountdownJob: Job? = null
    private var diagnosticJob: Job? = null
    private var connectionMonitorJob: Job? = null
    private var connectionVerificationJob: Job? = null
    private var reconnectJob: Job? = null
    private val playbackItemAliasesLock = Any()
    private val playbackItemAliases = mutableMapOf<String, String>()
    private val connectionGeneration = AtomicLong(0L)
    private val playbackGeneration = AtomicLong(0L)
    @Volatile
    private var appSettings: AppSettings = AppSettings()
    private var activePlaybackTitleItem: MidiLibraryItem? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var foreground = false
    @Volatile
    private var skipRequest: Int = 0
    @Volatile
    private var seekRequestUs: Long = -1L
    private val pendingPauseCleanups = AtomicInteger(0)
    private val sustainPedalRestoreRequests = AtomicLong(0L)
    private val routingRevision = AtomicLong(0L)
    private val sourceNoteLedger = MidiSourceNoteLedger()
    @Volatile
    private var currentPlaybackPedalOnlyChannels: Set<Int> = emptySet()
    @Volatile
    private var currentPlaybackNoteChannels: Set<Int> = emptySet()
    private val sourceChannelStateLock = Any()
    private var sourceChannelStateSongId: String? = null
    private var sourcePlaybackState = MidiPlaybackState()

    private data class PreparedSequenceCacheKey(
        val itemId: String,
        val storedFileName: String,
        val importedAtMs: Long,
        val fileLength: Long,
        val fileModifiedAtMs: Long,
        val tempoPercent: Int,
        val transposeSemitones: Int,
        val excludeDrumChannelFromTranspose: Boolean,
        val channelSignature: String,
        val instrumentOverrideSignature: String,
        val channelAssignmentSignature: String,
        val acousticPianoInputChannel: Int,
        val mergeAllInstrumentsToPianoChannel: Boolean,
        val foldChannel2IntoPianoChannel: Boolean,
        val foldPedalsIntoPianoChannel: Boolean
    )

    private data class PreparedPlaybackData(
        val sequence: MidiFileParser.MidiSequence,
        val channels: List<PlaybackChannelInfo>,
        val seekIndex: MidiSeekIndex = MidiSeekIndex(sequence.events)
    )

    private data class PlaybackMidiMessage(
        val data: ByteArray,
        val sourceChannel: Int?,
        val destinationResolved: Boolean,
        val trackSourceNote: Boolean,
        val bypassSourceControls: Boolean
    )

    private data class ActiveMidiNote(
        val channel: Int,
        val note: Int,
        val count: Int
    )

    private inner class RollSustainNoteState {
        private val pressedByChannel = BooleanArray(16)

        fun messagesFor(controllerMessage: ByteArray, enabled: Boolean): List<ByteArray> {
            if (!enabled || !controllerMessage.isSustainControllerMessage()) return emptyList()
            val channel = controllerMessage.midiChannelNumber() ?: return emptyList()
            val index = channel - 1
            if (index !in pressedByChannel.indices) return emptyList()
            val pressed = (controllerMessage[2].toInt() and 0xFF) >= 64
            if (pressedByChannel[index] == pressed) return emptyList()
            pressedByChannel[index] = pressed
            val status = ((if (pressed) 0x90 else 0x80) or index).toByte()
            val velocity = if (pressed) 127 else 0
            return listOf(byteArrayOf(status, ROLL_SUSTAIN_NOTE.toByte(), velocity.toByte()))
        }

        fun clear() {
            pressedByChannel.fill(false)
        }
    }

    private val sequenceCacheLock = Any()
    private val preparedSequenceCache = object : LinkedHashMap<PreparedSequenceCacheKey, PreparedPlaybackData>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PreparedSequenceCacheKey, PreparedPlaybackData>?): Boolean =
            size > 4
    }
    private val kuhmannSearchCacheLock = Any()
    private val kuhmannSearchCache = object : LinkedHashMap<KuhmannSearchNetworkKey, KuhmannRawSearchResponse>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<KuhmannSearchNetworkKey, KuhmannRawSearchResponse>?): Boolean =
            size > 24
    }

    private val activePlaybackNotesLock = Any()
    private val activePlaybackNotes = IntArray(16 * 128)
    private val peakPlaybackNoteStack = IntArray(16 * 128)
    private val touchedPlaybackNotes = BooleanArray(16 * 128)
    private val sustainPedalStateLock = Any()
    private var sustainPedalChannelsMask = 0
    private var sustainPedalPressedForUi = false
    private val bluetoothConnectionFailureLock = Any()
    private val bluetoothConnectionFailuresByTarget = LinkedHashMap<String, Int>()
    private val midiSendLock = Any()
    private val recordingLock = Any()
    private val recordingEvents = mutableListOf<MidiFileWriter.RecordedEvent>()
    private var recordingStartedNs = 0L
    private var recordingStoppedNs = 0L
    private var recordingId = UUID.randomUUID().toString()
    @Volatile
    private var recordingCheckpointError: String? = null
    private var recordingReceiver: MidiReceiver? = null
    private var recordingParser: MidiStreamParser? = null
    private var pendingRecording: PendingRecording? = null
    // Always acquire this before recordingLock. Checkpoint IO never holds the MIDI callback lock.
    private val recordingRecoveryLock = Any()
    private val recordingRecoveryStore by lazy {
        RecordingRecoveryStore(File(noBackupFilesDir, "recording.recovery"))
    }
    private var recordingRecoveryJob: Job? = null
    private var destroying = false
    private val playbackSurfaceUpdatePending = AtomicBoolean(false)

    private data class PreparedLibrarySnapshot(
        val publicationId: Long,
        val files: List<MidiLibraryItem>,
        val linkedFiles: List<MidiLibraryItem>,
        val unavailableLinkedFileIds: Set<String>,
        val playlists: List<MidiPlaylist>,
        val filesById: Map<String, MidiLibraryItem>,
        val playlistsById: Map<String, MidiPlaylist>
    )

    // These source-identity caches are accessed only on libraryDispatcher. A playlist-only
    // mutation therefore reuses the exact files list/map references (and vice versa).
    private var preparedFilesSource: List<MidiLibraryItem>? = null
    private var preparedLinkedFilesSource: List<MidiLibraryItem>? = null
    private var preparedFiles: List<MidiLibraryItem> = emptyList()
    private var preparedFilesById: Map<String, MidiLibraryItem> = emptyMap()
    private var preparedPlaylistsSource: List<MidiPlaylist>? = null
    private var preparedPlaylists: List<MidiPlaylist> = emptyList()
    private var preparedPlaylistsById: Map<String, MidiPlaylist> = emptyMap()
    private var nextLibraryPublicationId = 0L
    private var publishedLibraryPublicationId = 0L
    @Volatile
    private var libraryFilesById: Map<String, MidiLibraryItem> = emptyMap()
    @Volatile
    private var libraryPlaylistsById: Map<String, MidiPlaylist> = emptyMap()

    private val _state = MutableStateFlow(AppUiState())
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    private fun text(resId: Int, vararg args: Any): String =
        getString(resId, *args)

    private fun unknownError(throwable: Throwable): String =
        throwable.message ?: text(R.string.service_unknown_error)

    private fun ExternalMidiSource.localizedInitialMessage(): String = when {
        isKuhmann -> text(R.string.external_kuhmann_initial)
        isMutopia -> text(R.string.external_mutopia_initial)
        else -> initialMessage
    }

    private fun ExternalMidiSource.localizedSearchMessage(): String = when {
        isKuhmann -> text(R.string.external_kuhmann_search)
        isMutopia -> text(R.string.external_mutopia_search)
        else -> searchMessage
    }

    private fun ExternalMidiSource.localizedResultLabel(): String = when {
        isKuhmann -> text(R.string.external_kuhmann_result_label)
        isMutopia -> text(R.string.external_mutopia_result_label)
        else -> resultLabel
    }

    private fun ExternalMidiSource.localizedFoundMessageSuffix(): String = when {
        isKuhmann -> text(R.string.external_kuhmann_found_suffix)
        isMutopia -> text(R.string.external_mutopia_found_suffix)
        else -> foundMessageSuffix
    }

    override fun onCreate() {
        super.onCreate()
        AppEventLog.install(applicationContext)
        repository = MidiRepository(applicationContext)
        midiManager = getSystemService(MidiManager::class.java)
        bluetoothManager = getSystemService(BluetoothManager::class.java)
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        createNotificationChannel()
        createMediaSession()
        restoreRecordingRecovery()
        loadExternalMidiSources()
        restoreRememberedDevice()
        midiManager.registerDeviceCallback(midiDeviceCallback, mainHandler)
        registerBluetoothStateReceiver()
        refreshKnownDevices()
        reloadLibrary(text(R.string.service_ready), ensureDemos = true)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun loadExternalMidiSources() {
        val sources = buildList {
            addAll(loadBundledExternalMidiSources())
            addAll(loadBundledExternalMidiSourceDirectory())
            addAll(loadLocalExternalMidiSources())
        }.mergedExternalMidiSources()
        val selectedSource = sources.firstOrNull { it.key == _state.value.kuhmann.source.key } ?: sources.first()
        _state.update {
            it.copy(
                kuhmann = it.kuhmann.copy(
                    availableSources = sources,
                    source = selectedSource,
                    message = selectedSource.localizedInitialMessage()
                )
            )
        }
    }

    private fun loadBundledExternalMidiSources(): List<ExternalMidiSource> =
        runCatching {
            assets.open(EXTERNAL_MIDI_SOURCES_ASSET).use { input ->
                ExternalMidiSource.fromJson(input.readBytes().toString(Charsets.UTF_8))
            }
        }.onFailure { t ->
            Log.w(LOG_TAG, "Could not load $EXTERNAL_MIDI_SOURCES_ASSET; using built-in external MIDI sources.", t)
        }.getOrElse {
            ExternalMidiSource.DefaultSources
        }

    private fun loadBundledExternalMidiSourceDirectory(): List<ExternalMidiSource> =
        runCatching {
            assets.list(EXTERNAL_MIDI_SOURCES_ASSET_DIR)
                .orEmpty()
                .filter { it.endsWith(".json", ignoreCase = true) }
                .sorted()
                .flatMap { fileName ->
                    assets.open("$EXTERNAL_MIDI_SOURCES_ASSET_DIR/$fileName").use { input ->
                        ExternalMidiSource.fromJsonOrEmpty(input.readBytes().toString(Charsets.UTF_8))
                    }
                }
        }.onFailure { t ->
            Log.w(LOG_TAG, "Could not load bundled external MIDI source extensions.", t)
        }.getOrElse {
            emptyList()
        }

    private fun loadLocalExternalMidiSources(): List<ExternalMidiSource> =
        externalMidiSourceDirectories().flatMap { directory ->
            runCatching {
                directory.mkdirs()
                directory
                    .listFiles { file -> file.isFile && file.extension.equals("json", ignoreCase = true) }
                    .orEmpty()
                    .sortedBy { it.name.lowercase(Locale.US) }
                    .flatMap { file ->
                        runCatching {
                            ExternalMidiSource.fromJsonOrEmpty(file.readText(Charsets.UTF_8))
                        }.onFailure { t ->
                            Log.w(LOG_TAG, "Could not load external MIDI source file ${file.absolutePath}.", t)
                        }.getOrElse {
                            emptyList()
                        }
                    }
            }.onFailure { t ->
                Log.w(LOG_TAG, "Could not inspect external MIDI source directory ${directory.absolutePath}.", t)
            }.getOrElse {
                emptyList()
            }
        }

    private fun externalMidiSourceDirectories(): List<File> =
        listOfNotNull(
            File(filesDir, EXTERNAL_MIDI_SOURCES_LOCAL_DIR),
            getExternalFilesDir(null)?.let { File(it, EXTERNAL_MIDI_SOURCES_LOCAL_DIR) }
        ).distinctBy { file ->
            runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        }

    private fun List<ExternalMidiSource>.mergedExternalMidiSources(): List<ExternalMidiSource> {
        val merged = LinkedHashMap<String, ExternalMidiSource>()
        forEach { source ->
            merged[source.key] = source
        }
        return merged.values.toList().ifEmpty { ExternalMidiSource.DefaultSources }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_PAUSE -> togglePlaybackFromMediaControls()
            ACTION_PREVIOUS -> skipToPrevious()
            ACTION_NEXT -> skipToNext()
            ACTION_STOP -> stopPlaybackOrQuietOutputs()
            ACTION_DEBUG_SCAN -> {
                logEvent("ADB requested BLE MIDI scan.")
                startBleScan()
            }
            ACTION_DEBUG_DIAGNOSTICS -> logEvent("ADB diagnostics:\n${connectionDiagnostics()}")
        }
        return if (needsService()) START_STICKY else START_NOT_STICKY
    }

    private fun needsService(): Boolean = _state.value.let { it.playback.isActive || it.recording.needsService }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!needsService()) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroying = true
        val wasActive = _state.value.playback.isActive
        stopBleScan()
        unregisterBluetoothStateReceiver()
        runCatching { midiManager.unregisterDeviceCallback(midiDeviceCallback) }
        connectionGeneration.incrementAndGet()
        playbackGeneration.incrementAndGet()
        playbackJob?.cancel()
        recordingCountdownJob?.cancel()
        diagnosticJob?.cancel()
        kuhmannSearchJob?.cancel()
        kuhmannDownloadJob?.cancel()
        connectionMonitorJob?.cancel()
        connectionVerificationJob?.cancel()
        reconnectJob?.cancel()
        if (wasActive) sendPanicMessages()
        closeMidiConnection()
        HardwareTestHooks.onServiceDestroyed()
        releaseWakeLock()
        if (::mediaSession.isInitialized) {
            mediaSession.isActive = false
            mediaSession.release()
        }
        serviceJob.cancel()
        libraryDispatcher.close()
        playbackDispatcher.close()
        super.onDestroy()
    }

    fun applySettings(settings: AppSettings) {
        if (!_state.value.connection.connected) {
            val titleSourceChanged = appSettings.songTitleSource != settings.songTitleSource
            appSettings = settings
            if (titleSourceChanged) refreshPlaybackTitles()
            return
        }
        serviceScope.launch(playbackDispatcher) {
            applySettingsOnPlaybackThread(settings)
        }
    }

    // The ADB command provider exists only in debug builds. These guarded entry points keep
    // its commands on the same dispatchers and playback paths as the app's normal controls.
    internal fun hardwareTestSettings(): AppSettings {
        check(BuildConfig.DEBUG)
        return appSettings
    }

    internal fun hardwareTestRequireIdle() {
        check(BuildConfig.DEBUG)
        val state = _state.value
        check(!state.playback.isActive && diagnosticJob?.isActive != true && !state.playback.sustainPedalPressed) {
            "Stop playback and piano diagnostics before beginning a hardware test session"
        }
        check(!state.recording.needsService && !state.recording.isRecovering && !state.recording.hasPendingRecording) {
            "Finish recording and recovery before beginning a hardware test session"
        }
    }

    internal suspend fun hardwareTestApplySettings(settings: AppSettings) {
        check(BuildConfig.DEBUG)
        withContext(playbackDispatcher) { applySettingsOnPlaybackThread(settings) }
    }

    internal fun hardwareTestPlay(items: List<MidiLibraryItem>, playlist: Boolean) {
        check(BuildConfig.DEBUG)
        check(_state.value.connection.connected && midiInputPort != null) { "Connect a MIDI receiver first" }
        check(!_state.value.recording.needsService) { "Recording is active" }
        require(items.isNotEmpty() && items.all { HardwareTestHooks.playbackFile(it.id) != null }) {
            "Only fixtures loaded by the active hardware test session can be played"
        }
        playItems(
            if (playlist && appSettings.shufflePlaylistsByDefault) items.shuffled() else items,
            playlistName = if (playlist) "Hardware test" else null,
            playlistId = if (playlist) "hardware-test" else null,
            startIndex = 0
        )
    }

    internal suspend fun hardwareTestBarrier() {
        check(BuildConfig.DEBUG)
        withContext(playbackDispatcher) { Unit }
    }

    internal suspend fun hardwareTestStop() {
        check(BuildConfig.DEBUG)
        val previousJob = withContext(Dispatchers.Main.immediate) {
            playbackJob.also { stopPlayback(userRequested = false) }
        }
        previousJob?.join()
        _state.first { !it.playback.isActive }
        hardwareTestBarrier()
    }

    internal suspend fun hardwareTestPanic() {
        check(BuildConfig.DEBUG)
        hardwareTestStop()
        withContext(Dispatchers.Main.immediate) { sendStoppedOutputCleanup() }.join()
    }

    internal fun hardwareTestRestoreLastPlayback(snapshot: LastPlaybackSnapshot) {
        check(BuildConfig.DEBUG && !_state.value.playback.isActive)
        _state.update { it.copy(lastPlayback = snapshot) }
    }

    internal fun hardwareTestRecordingId(): String? {
        check(BuildConfig.DEBUG)
        return synchronized(recordingLock) {
            if (_state.value.recording.needsService || _state.value.recording.hasPendingRecording) {
                pendingRecording?.id ?: recordingId
            } else null
        }
    }

    internal fun hardwareTestRecordingSnapshot(expectedId: String): PendingRecording? {
        check(BuildConfig.DEBUG)
        return synchronized(recordingLock) {
            check(hardwareTestRecordingId() == expectedId) { "The test recording has been replaced or ended" }
            pendingRecording ?: snapshotRecording(_state.value.recording.title)
        }
    }

    internal suspend fun hardwareTestCancelRecording(expectedId: String) {
        check(BuildConfig.DEBUG)
        withContext(Dispatchers.Main) {
            val currentId = hardwareTestRecordingId()
            check(currentId == null || currentId == expectedId) { "A different recording is active; preserving it" }
            if (currentId != null) cancelRecording()
        }
        _state.first { !it.recording.needsService && !it.recording.hasPendingRecording }
    }

    private fun applySettingsOnPlaybackThread(settings: AppSettings) {
        val previousSettings = appSettings
        val volumeBehaviorChanged = previousSettings.volumeControlMode != settings.volumeControlMode
        val pedalOutputChanged = previousSettings.pedalOutputMode != settings.pedalOutputMode
        val pedalValueChanged = previousSettings.pedalValueMode != settings.pedalValueMode
        val activeSongId = _state.value.playback.currentItemId
        val previousControls = previousSettings.channelControlsForSong(activeSongId)
        val controls = settings.channelControlsForSong(activeSongId)
        val channelVolumesChanged = previousControls.volumeSignature() != controls.volumeSignature()
        val muteSoloChanged = previousControls.muteSoloSignature() != controls.muteSoloSignature()
        val instrumentOverridesChanged = activeSongId != null &&
            previousSettings.instrumentOverridesForSong(activeSongId) != settings.instrumentOverridesForSong(activeSongId)
        val instrumentLockChanged = previousSettings.lockedInstrumentProgram != settings.lockedInstrumentProgram
        val channelAssignmentsChanged = activeSongId != null &&
            previousSettings.channelAssignmentsForSong(activeSongId) != settings.channelAssignmentsForSong(activeSongId)
        val routingBehaviorChanged =
            previousSettings.acousticPianoInputChannel != settings.acousticPianoInputChannel ||
                previousSettings.mergeAllInstrumentsToPianoChannel != settings.mergeAllInstrumentsToPianoChannel ||
                previousSettings.foldChannel2IntoPianoChannel != settings.foldChannel2IntoPianoChannel ||
                previousSettings.foldPedalsIntoPianoChannel != settings.foldPedalsIntoPianoChannel
        val playbackRoutingChanged = routingBehaviorChanged || channelAssignmentsChanged || instrumentOverridesChanged ||
            instrumentLockChanged
        val pedalPlaybackChanged =
            playbackRoutingChanged || muteSoloChanged || pedalOutputChanged || pedalValueChanged
        if (muteSoloChanged || pedalOutputChanged || pedalValueChanged) {
            sendPanicMessages()
        } else if (playbackRoutingChanged) {
            // Notes are tracked after routing, so this targets the actual old destination.
            // Pedals are released even when no note is currently held.
            sendActiveNoteOffMessages(releasePedals = true)
        }
        appSettings = settings
        if (previousSettings.songTitleSource != settings.songTitleSource) {
            serviceScope.launch(Dispatchers.Main.immediate) { refreshPlaybackTitles() }
        }
        if (pedalPlaybackChanged) {
            routingRevision.incrementAndGet()
        }
        if (playbackRoutingChanged) {
            activeSongId?.let { songId ->
                sendRoutingTransitionSetup(previousSettings, settings, songId)
            }
        }
        if (volumeBehaviorChanged || channelVolumesChanged || muteSoloChanged) {
            sendVolumeMessages(_state.value.volumePercent)
        }
    }

    private fun playbackTitle(item: MidiLibraryItem): String =
        (libraryFilesById[displayPlaybackItemId(item.id)] ?: item).displayTitle(appSettings.songTitleSource)

    private fun refreshPlaybackTitles() {
        fun itemFor(id: String?): MidiLibraryItem? = id?.let {
            libraryFilesById[it] ?: activePlaybackTitleItem?.takeIf { item -> displayPlaybackItemId(item.id) == it }
        }
        _state.update { state ->
            val currentItem = itemFor(state.playback.currentItemId)
            val lastItem = itemFor(state.lastPlayback.itemId)
            state.copy(
                playback = currentItem?.let {
                    state.playback.copy(currentTitle = it.displayTitle(appSettings.songTitleSource))
                } ?: state.playback,
                lastPlayback = lastItem?.let {
                    state.lastPlayback.copy(title = it.displayTitle(appSettings.songTitleSource))
                } ?: state.lastPlayback
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
    }

    fun playDiagnosticChromaticScale(velocity: Int, noteLengthMs: Int) {
        if (midiInputPort == null || !_state.value.connection.connected) {
            postMessage(text(R.string.service_connect_piano_test))
            return
        }

        val cleanVelocity = velocity.coerceIn(1, 127)
        val cleanNoteLengthMs = noteLengthMs.coerceIn(50, 1_000)
        val previousDiagnosticJob = diagnosticJob
        val job = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            var playedAnyNote = false
            try {
                previousDiagnosticJob?.cancel()
                previousDiagnosticJob?.join()
                stopActivePlaybackForPianoTest()
                withContext(Dispatchers.Main) {
                    postMessage(text(R.string.service_piano_test_playing))
                }
                sendActiveNoteOffMessages(releasePedals = false)
                delay(80L)
                val noteOffDelayMs = 35L
                val pianoChannelIndex = appSettings.acousticPianoInputChannel.coerceIn(1, 16) - 1
                for (note in DIAGNOSTIC_FIRST_PIANO_NOTE..DIAGNOSTIC_LAST_PIANO_NOTE) {
                    coroutineContext.ensureActive()
                    val port = midiInputPort ?: throw IOException(text(R.string.service_midi_connection_lost_no_period))
                    val noteOn = byteArrayOf((0x90 or pianoChannelIndex).toByte(), note.toByte(), cleanVelocity.toByte())
                    val noteOff = byteArrayOf((0x80 or pianoChannelIndex).toByte(), note.toByte(), 0)
                    sendTrackedMidiData(port, noteOn, System.nanoTime())
                    playedAnyNote = true
                    delay(cleanNoteLengthMs.toLong())
                    sendTrackedMidiData(port, noteOff, System.nanoTime())
                    delay(noteOffDelayMs)
                }
                withContext(Dispatchers.Main) {
                    postMessage(text(R.string.service_piano_test_finished))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (io: IOException) {
                withContext(Dispatchers.Main) {
                    handleConnectionLost(text(R.string.service_midi_connection_lost))
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    postMessage(text(R.string.service_could_not_play_piano_test, unknownError(t)))
                }
            } finally {
                if (playedAnyNote) sendActiveNoteOffMessages(releasePedals = false)
                if (diagnosticJob === coroutineContext[Job]) {
                    diagnosticJob = null
                }
            }
        }
        diagnosticJob = job
        job.start()
    }

    fun stopDiagnosticChromaticScale() {
        val job = diagnosticJob
        if (job == null || !job.isActive) {
            postMessage(text(R.string.service_no_piano_test))
            return
        }
        diagnosticJob = null
        serviceScope.launch(Dispatchers.IO) {
            job.cancel()
            job.join()
            sendActiveNoteOffMessages(releasePedals = false)
            withContext(Dispatchers.Main) {
                postMessage(text(R.string.service_piano_test_stopped))
            }
        }
    }

    fun setPianoTestSustainPedal(pressed: Boolean, playSustainedChord: Boolean) {
        if (midiInputPort == null || !_state.value.connection.connected) {
            postMessage(text(R.string.service_connect_sustain_test))
            return
        }

        val previousDiagnosticJob = diagnosticJob
        if (pressed && playSustainedChord) {
            val job = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    previousDiagnosticJob?.cancel()
                    previousDiagnosticJob?.join()
                    stopActivePlaybackForPianoTest()
                    withContext(Dispatchers.Main) {
                        postMessage(text(R.string.service_pedal_test_chord_on))
                    }
                    sendActiveNoteOffMessages(releasePedals = true)
                    delay(80L)
                    val sent = sendSustainPedalMessages(pressed = true)
                    if (!sent) {
                        withContext(Dispatchers.Main) {
                            postMessage(text(R.string.service_could_not_send_pedal_on))
                        }
                        return@launch
                    }
                    delay(60L)
                    val port = midiInputPort ?: throw IOException(text(R.string.service_midi_connection_lost_no_period))
                    val pianoChannelIndex = appSettings.acousticPianoInputChannel.coerceIn(1, 16) - 1
                    DIAGNOSTIC_PEDAL_TEST_CHORD.forEach { note ->
                        sendTrackedMidiData(
                            port,
                            byteArrayOf((0x90 or pianoChannelIndex).toByte(), note.toByte(), DIAGNOSTIC_PEDAL_TEST_VELOCITY.toByte()),
                            System.nanoTime()
                        )
                    }
                    delay(DIAGNOSTIC_PEDAL_TEST_HOLD_MS)
                    DIAGNOSTIC_PEDAL_TEST_CHORD.forEach { note ->
                        sendTrackedMidiData(
                            port,
                            byteArrayOf((0x80 or pianoChannelIndex).toByte(), note.toByte(), 0),
                            System.nanoTime()
                        )
                    }
                    withContext(Dispatchers.Main) {
                        postMessage(text(R.string.service_pedal_chord_released))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (io: IOException) {
                    withContext(Dispatchers.Main) {
                        handleConnectionLost(text(R.string.service_midi_connection_lost))
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        postMessage(text(R.string.service_could_not_run_pedal_test, unknownError(t)))
                    }
                } finally {
                    if (diagnosticJob === coroutineContext[Job]) {
                        diagnosticJob = null
                    }
                }
            }
            diagnosticJob = job
            job.start()
            return
        }

        serviceScope.launch(Dispatchers.IO) {
            previousDiagnosticJob?.cancel()
            previousDiagnosticJob?.join()
            if (!pressed) sendActiveNoteOffMessages(releasePedals = false)
            val sent = sendSustainPedalMessages(pressed)
            withContext(Dispatchers.Main) {
                if (sent) {
                    postMessage(if (pressed) text(R.string.service_pedal_test_on) else text(R.string.service_pedal_test_off))
                } else {
                    postMessage(if (pressed) text(R.string.service_could_not_send_pedal_on) else text(R.string.service_could_not_send_pedal_off))
                }
            }
        }
    }

    private suspend fun stopActivePlaybackForPianoTest() {
        val existingPlaybackJob = playbackJob
        val wasActive = _state.value.playback.isActive || existingPlaybackJob?.isActive == true
        if (!wasActive) return

        val generation = playbackGeneration.incrementAndGet()
        playbackJob = null
        skipRequest = 0
        seekRequestUs = -1L
        clearPlaybackItemAliases()
        existingPlaybackJob?.cancel()
        sendPanicMessages()
        existingPlaybackJob?.join()
        withContext(Dispatchers.Main) {
            if (!isCurrentPlayback(generation)) return@withContext
            _state.update {
                it.copy(
                    playback = PlaybackUiState(),
                    playbackChannels = emptyList(),
                    kuhmann = it.kuhmann.copy(activePlaybackResultKey = null),
                    lastMessage = text(R.string.service_playback_stopped_for_piano_test)
                )
            }
            updatePlaybackSurfaces(updateNotification = true)
            stopForegroundIfNeeded()
            releaseWakeLock()
        }
    }

    fun setAutoReconnectPausedForDevicePicker(paused: Boolean) {
        autoReconnectPausedForDevicePicker = paused
        if (paused && scanAutoConnectKnownDevices) {
            stopBleScan(connectReconnectFallback = false)
        }
    }

    fun importMidiFiles(uris: List<android.net.Uri>) {
        if (uris.isEmpty() || _state.value.importState.importing) return
        val totalItems = uris.size
        val startMessage = text(R.string.service_import_selected_items, totalItems)
        AppEventLog.append(startMessage)
        _state.update {
            it.copy(
                importState = ImportUiState(
                    importing = true,
                    processedItems = 0,
                    totalItems = totalItems,
                    message = startMessage
                ),
                lastMessage = startMessage
            )
        }
        serviceScope.launch(libraryDispatcher) {
            var lastProgressPostMs = 0L
            var lastLoggedFailureCount = 0
            var processedItems = 0
            var importedFiles = 0
            var failedItems = 0
            val result = runCatching {
                repository.importMidiOrZipBatch(uris) { progress ->
                    processedItems = progress.processedItems
                    importedFiles = progress.importedFiles
                    failedItems = progress.failedItems
                    val now = SystemClock.elapsedRealtime()
                    val shouldPost = progress.processedItems == progress.totalItems ||
                        progress.processedItems == 1 ||
                        now - lastProgressPostMs >= 250L
                    if (shouldPost) {
                        lastProgressPostMs = now
                        val progressMessage = text(R.string.service_import_progress_short, progress.processedItems, progress.totalItems)
                        mainHandler.post {
                            _state.update {
                                it.copy(
                                    importState = ImportUiState(
                                        importing = true,
                                        processedItems = progress.processedItems,
                                        totalItems = progress.totalItems,
                                        importedFiles = progress.importedFiles,
                                        failedItems = progress.failedItems,
                                        message = progressMessage
                                    ),
                                    lastMessage = progressMessage
                                )
                            }
                        }
                    }
                    if (
                        progress.failedItems > lastLoggedFailureCount ||
                        progress.processedItems == progress.totalItems ||
                        progress.processedItems % 50 == 0
                    ) {
                        lastLoggedFailureCount = progress.failedItems
                        AppEventLog.append(
                            "MIDI import progress ${progress.processedItems}/${progress.totalItems}: " +
                                "${progress.importedFiles} files imported, ${progress.failedItems} failed"
                        )
                    }
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val prepared = result.getOrNull()?.snapshot?.let { prepareLibrarySnapshot(it) }
            withContext(Dispatchers.Main) {
                result.onSuccess { importResult ->
                    val imported = importResult.importedItems.size
                    val playlistsCreated = importResult.createdPlaylists.size
                    val failed = importResult.failedItems
                    val zipWithoutMidi = importResult.zipWithoutMidiItems
                    val playlistTarget = if (playlistsCreated == 1) {
                        text(R.string.service_import_playlist_name, importResult.createdPlaylists.first().name)
                    } else {
                        text(R.string.service_import_playlists_count, playlistsCreated)
                    }
                    val message = when {
                        imported > 0 && failed == 0 && playlistsCreated > 0 ->
                            text(R.string.service_import_midi_into, imported, playlistTarget)
                        imported > 0 && failed == 0 ->
                            text(R.string.service_import_midi_success, imported)
                        imported > 0 && playlistsCreated > 0 ->
                            text(R.string.service_import_midi_into_failed, imported, playlistTarget, failed)
                        imported > 0 ->
                            text(R.string.service_import_midi_partial, imported, failed)
                        zipWithoutMidi > 0 && zipWithoutMidi == failed ->
                            text(R.string.service_zip_no_midi)
                        else ->
                            text(R.string.service_could_not_import_midi)
                    }
                    publishLibrary(requireNotNull(prepared), message)
                    _state.update {
                        it.copy(
                            importState = ImportUiState(
                                importing = false,
                                processedItems = totalItems,
                                totalItems = totalItems,
                                importedFiles = imported,
                                failedItems = failed,
                                message = message
                            )
                        )
                    }
                }.onFailure { throwable ->
                    val message = text(R.string.service_import_failed, throwable.message ?: text(R.string.service_import_failure_fallback))
                    AppEventLog.append("MIDI import failed after $processedItems/$totalItems items: ${throwable.message ?: throwable::class.java.simpleName}")
                    postMessage(message)
                    _state.update {
                        it.copy(
                            importState = ImportUiState(
                                importing = false,
                                processedItems = processedItems,
                                totalItems = totalItems,
                                importedFiles = importedFiles,
                                failedItems = failedItems.coerceAtLeast(1),
                                message = message
                            )
                        )
                    }
                }
            }
        }
    }

    fun artworkFileFor(itemId: String): File? =
        _state.value.files.firstOrNull { it.id == itemId }?.let(repository::artworkFileFor)

    fun importFolder(uri: android.net.Uri) {
        if (_state.value.importState.importing) return
        val startMessage = text(R.string.service_folder_scanning)
        _state.update {
            it.copy(importState = ImportUiState(importing = true, message = startMessage), lastMessage = startMessage)
        }
        serviceScope.launch(libraryDispatcher) {
            var lastProgressPostMs = 0L
            val result = runCatching {
                repository.importFolder(uri) { progress ->
                    val now = SystemClock.elapsedRealtime()
                    if (progress.processedItems == progress.totalItems || now - lastProgressPostMs >= 250L) {
                        lastProgressPostMs = now
                        val message = text(R.string.service_import_progress_short, progress.processedItems, progress.totalItems)
                        mainHandler.post {
                            _state.update {
                                it.copy(importState = ImportUiState(
                                    importing = true,
                                    processedItems = progress.processedItems,
                                    totalItems = progress.totalItems,
                                    importedFiles = progress.importedFiles,
                                    failedItems = progress.failedItems,
                                    message = message
                                ), lastMessage = message)
                            }
                        }
                    }
                }
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val prepared = result.getOrNull()?.snapshot?.let { prepareLibrarySnapshot(it) }
            withContext(Dispatchers.Main) {
                result.onSuccess { imported ->
                    val summary = if (imported.importedItems.isEmpty() && imported.failedItems == 0 && imported.failedFolders == 0) {
                        text(R.string.service_folder_empty)
                    } else {
                        text(R.string.service_folder_imported, imported.importedItems.size, imported.createdPlaylists.size)
                    }
                    val message = if (imported.failedItems + imported.failedFolders + imported.failedArtwork > 0) {
                        text(R.string.service_folder_partial, summary, imported.failedItems, imported.failedFolders, imported.failedArtwork)
                    } else summary
                    publishLibrary(requireNotNull(prepared), message)
                    _state.update {
                        it.copy(importState = ImportUiState(
                            processedItems = imported.importedItems.size + imported.failedItems,
                            totalItems = imported.importedItems.size + imported.failedItems,
                            importedFiles = imported.importedItems.size,
                            failedItems = imported.failedItems,
                            message = message
                        ))
                    }
                    AppEventLog.append(message)
                }.onFailure { error ->
                    val message = text(R.string.service_folder_failed, error.message ?: text(R.string.service_import_failure_fallback))
                    _state.update { it.copy(importState = ImportUiState(failedItems = 1, message = message), lastMessage = message) }
                    AppEventLog.append(message)
                }
            }
        }
    }

    fun selectExternalMidiSource(source: ExternalMidiSource) {
        val current = _state.value.kuhmann
        val selectedSource = externalMidiSourceForKey(source.key) ?: source
        if (current.source.key == selectedSource.key) return
        _state.update {
            it.copy(
                kuhmann = it.kuhmann.copy(
                    searching = false,
                    downloading = false,
                    source = selectedSource,
                    results = emptyList(),
                    message = selectedSource.localizedInitialMessage(),
                    lastImportedKeys = emptyList(),
                    activePlaybackResultKey = null
                )
            )
        }
    }

    fun searchKuhmannMidi(query: String, format: Int?, pianoOnly: Boolean, channel: Int?, limit: Int) {
        searchExternalMidi(externalMidiSourceForKey(ExternalMidiSource.Kuhmann.key) ?: ExternalMidiSource.Kuhmann, query, format, pianoOnly, channel, limit)
    }

    fun searchExternalMidi(source: ExternalMidiSource, query: String, format: Int?, pianoOnly: Boolean, channel: Int?, limit: Int) {
        val selectedSource = externalMidiSourceForKey(source.key) ?: source
        val cleanQuery = query.trim()
        val cleanChannel = channel?.coerceIn(1, 16)
        val cleanLimit = limit.coerceIn(1, 100)
        if (cleanQuery.isBlank()) {
            _state.update {
                it.copy(
                    kuhmann = it.kuhmann.copy(
                        source = selectedSource,
                        query = cleanQuery,
                        format = format,
                        pianoOnly = pianoOnly,
                        channel = cleanChannel,
                        limit = cleanLimit,
                        results = emptyList(),
                        lastImportedKeys = emptyList(),
                        message = text(R.string.external_empty_hint)
                    )
                )
            }
            return
        }
        kuhmannSearchJob?.cancel()
        kuhmannSearchJob = null
        cachedKuhmannSearchResults(selectedSource, cleanQuery, format, pianoOnly, cleanChannel, cleanLimit)?.let { response ->
            val message = response.kuhmannSearchMessage(selectedSource)
            _state.update {
                it.copy(
                    kuhmann = it.kuhmann.copy(
                        searching = false,
                        source = selectedSource,
                        query = cleanQuery,
                        format = format,
                        pianoOnly = pianoOnly,
                        channel = cleanChannel,
                        limit = cleanLimit,
                        results = response.results,
                        message = message,
                        lastImportedKeys = emptyList()
                    ),
                    lastMessage = message
                )
            }
            return
        }
        if (!ApsNetworkStatus.canReachInternet(this)) {
            val message = ApsNetworkStatus.userMessage(this)
            _state.update {
                it.copy(
                    kuhmann = it.kuhmann.copy(
                        searching = false,
                        source = selectedSource,
                        query = cleanQuery,
                        format = format,
                        pianoOnly = pianoOnly,
                        channel = cleanChannel,
                        limit = cleanLimit,
                        message = message
                    ),
                    lastMessage = message
                )
            }
            return
        }
        _state.update {
            it.copy(
                kuhmann = it.kuhmann.copy(
                    searching = true,
                    source = selectedSource,
                    query = cleanQuery,
                    format = format,
                    pianoOnly = pianoOnly,
                    channel = cleanChannel,
                    limit = cleanLimit,
                    results = emptyList(),
                    message = selectedSource.localizedSearchMessage()
                )
            )
        }
        kuhmannSearchJob = serviceScope.launch(Dispatchers.IO) {
            runCatching {
                fetchKuhmannSearchResults(selectedSource, cleanQuery, format, pianoOnly, cleanChannel, cleanLimit)
            }.onSuccess { response ->
                withContext(Dispatchers.Main) {
                    val message = response.kuhmannSearchMessage(selectedSource)
                    _state.update {
                        it.copy(
                            kuhmann = it.kuhmann.copy(
                                searching = false,
                                source = selectedSource,
                                results = response.results,
                                message = message,
                                lastImportedKeys = emptyList()
                            ),
                            lastMessage = message
                        )
                    }
                }
            }.onFailure { t ->
                if (t is CancellationException) throw t
                withContext(Dispatchers.Main) {
                    val message = ApsNetworkStatus.userMessage(this@NoteCastService, t)
                    _state.update {
                        it.copy(
                            kuhmann = it.kuhmann.copy(searching = false, message = message),
                            lastMessage = message
                        )
                    }
                }
            }
        }
    }

    fun downloadKuhmannMidi(results: List<KuhmannMidiResult>) {
        val uniqueResults = results.distinctBy { it.stableKey }.filter { it.url.isNotBlank() }
        if (uniqueResults.isEmpty()) return
        val source = uniqueResults.first().source
        if (!ApsNetworkStatus.canReachInternet(this)) {
            val message = ApsNetworkStatus.userMessage(this)
            _state.update {
                it.copy(
                    kuhmann = it.kuhmann.copy(downloading = false, message = message),
                    lastMessage = message
                )
            }
            return
        }
        kuhmannDownloadJob?.cancel()
        _state.update {
            it.copy(
                kuhmann = it.kuhmann.copy(
                    downloading = true,
                    source = source,
                    message = text(R.string.service_import_external_start, uniqueResults.size, source.displayName)
                )
            )
        }
        kuhmannDownloadJob = serviceScope.launch(Dispatchers.IO) {
            var failed = 0
            var networkFailure = false
            val stagedImports = mutableListOf<MidiRepository.StagedMidiBytesImport>()
            var stagedImportsCommitted = false
            try {
                uniqueResults.forEach { result ->
                    ensureActive()
                    runCatching {
                        val bytes = downloadExternalMidiBytes(result)
                        withContext(libraryDispatcher) {
                            repository.stageMidiBytesImport(
                                MidiRepository.MidiBytesImportRequest(
                                    key = result.stableKey,
                                    bytes = bytes,
                                    displayName = result.filename.ifBlank { "${result.title}.mid" },
                                    preferredTitle = result.title,
                                    notePrefix = result.externalImportNote()
                                )
                            ).also { staged -> stagedImports += staged }
                        }
                    }.onFailure { t ->
                        if (t is CancellationException) throw t
                        failed++
                        if (ApsNetworkStatus.isLikelyNetworkFailure(t)) networkFailure = true
                        logEvent("${result.source.displayName} MIDI download/import failed key=${result.stableKey} title=${result.title}: ${t.message ?: t::class.java.simpleName}")
                    }
                }
                val batchResult = runCatching {
                    withContext(libraryDispatcher) {
                        repository.commitStagedMidiImports(stagedImports).also {
                            stagedImportsCommitted = true
                        }.let { committed ->
                            committed to prepareLibrarySnapshot(committed.snapshot)
                        }
                    }
                }
                batchResult.exceptionOrNull()?.let { error ->
                    if (error is CancellationException) throw error
                    failed += stagedImports.size
                    logEvent("${source.displayName} MIDI batch save failed: ${unknownError(error)}")
                }
                val importedItemsByResultKey = batchResult.getOrNull()?.first?.importedItemsByKey.orEmpty()
                val imported = importedItemsByResultKey.size
                val importedKeys = uniqueResults.map { it.stableKey }.filter { it in importedItemsByResultKey }
                val prepared = batchResult.getOrNull()?.second
                withContext(Dispatchers.Main) {
                    val message = when {
                        batchResult.exceptionOrNull() is MidiRepository.LibraryRecoveryException ->
                            unknownError(requireNotNull(batchResult.exceptionOrNull()))
                        imported > 0 && failed == 0 -> text(R.string.service_import_source_success, imported, source.displayName)
                        imported > 0 -> text(R.string.service_import_source_failed, imported, source.displayName, failed)
                        networkFailure -> ApsNetworkStatus.userMessage(this@NoteCastService)
                        else -> text(R.string.service_could_not_import_external, source.displayName)
                    }
                    if (prepared != null) publishLibrary(prepared, message) else postMessage(message)
                    val previewItemId = _state.value.playback.currentItemId
                    val importedPlaybackItem = previewItemId
                        ?.externalPreviewResultKey()
                        ?.let { resultKey -> importedItemsByResultKey[resultKey] }
                    if (previewItemId != null && importedPlaybackItem != null) {
                        aliasPlaybackItemId(previewItemId, importedPlaybackItem.id)
                    }
                    _state.update {
                        val playback = if (
                            importedPlaybackItem != null &&
                            it.playback.isActive &&
                            (it.playback.currentItemId == previewItemId || it.playback.currentItemId == importedPlaybackItem.id)
                        ) {
                            it.playback.copy(
                                currentItemId = importedPlaybackItem.id,
                                currentTitle = playbackTitle(importedPlaybackItem),
                                durationUs = importedPlaybackItem.durationUs.takeIf { duration -> duration > 0L }
                                    ?: it.playback.durationUs
                            )
                        } else {
                            it.playback
                        }
                        it.copy(
                            playback = playback,
                            lastPlayback = if (playback.isActive) {
                                playback.toLastPlaybackSnapshot(it.playbackChannels)
                            } else {
                                it.lastPlayback
                            },
                            kuhmann = it.kuhmann.copy(
                                downloading = false,
                                source = source,
                                message = message,
                                lastImportedKeys = importedKeys
                            )
                        )
                    }
                }
            } finally {
                if (!stagedImportsCommitted && stagedImports.isNotEmpty()) {
                    repository.discardStagedMidiImports(stagedImports)
                }
            }
        }
    }

    fun playKuhmannMidi(result: KuhmannMidiResult) {
        if (result.url.isBlank()) return
        if (midiInputPort == null || !_state.value.connection.connected) {
            postMessage(text(R.string.service_connect_before_playing))
            return
        }
        if (!ApsNetworkStatus.canReachInternet(this)) {
            val message = ApsNetworkStatus.userMessage(this)
            _state.update {
                it.copy(
                    kuhmann = it.kuhmann.copy(message = message),
                    lastMessage = message
                )
            }
            return
        }

        val title = result.title.ifBlank { result.filename.ifBlank { text(R.string.service_external_midi_file, result.source.displayName) } }
        val temporaryItemId = "external-preview-${result.source.key}-${result.id}-${SystemClock.elapsedRealtime()}"
        val previewItem = MidiLibraryItem(
            id = temporaryItemId,
            title = title,
            originalName = result.filename.ifBlank { "$title.mid" },
            storedFileName = "",
            durationUs = 0L,
            importedAtMs = System.currentTimeMillis()
        )
        val generation = playbackGeneration.incrementAndGet()
        val replacingActivePlayback = _state.value.playback.isActive || playbackJob?.isActive == true
        val previousPlaybackJob = playbackJob
        skipRequest = 0
        seekRequestUs = -1L
        diagnosticJob?.cancel()
        previousPlaybackJob?.cancel()
        clearPlaybackItemAliases()
        activePlaybackTitleItem = previewItem
        _state.update {
            val playback = PlaybackUiState(
                mode = PlaybackMode.Preparing,
                currentTitle = playbackTitle(previewItem),
                currentItemId = temporaryItemId,
                currentTrackNumber = 1,
                totalTracks = 1
            )
            it.copy(
                playback = playback,
                playbackChannels = emptyList(),
                lastPlayback = playback.toLastPlaybackSnapshot(emptyList()),
                kuhmann = it.kuhmann.copy(
                    source = result.source,
                    message = text(R.string.service_preparing_title, playbackTitle(previewItem)),
                    activePlaybackResultKey = result.stableKey
                ),
                lastMessage = if (replacingActivePlayback) text(R.string.service_switching_to_title, playbackTitle(previewItem)) else text(R.string.service_preparing_title, playbackTitle(previewItem))
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
        playbackJob = serviceScope.launch(playbackDispatcher) {
            if (replacingActivePlayback) {
                previousPlaybackJob?.join()
                sendPanicMessages()
                delay(120)
            }
            runExternalPreviewPlayback(result, title, temporaryItemId, generation)
        }
    }

    fun deleteMidiFile(itemId: String) {
        stopPlaybackIfUsing(itemId)
        launchLibraryMutation(text(R.string.service_remove_midi_file)) {
            repository.deleteFile(itemId)
        }
    }

    fun deleteMidiFiles(itemIds: List<String>) {
        val cleanIds = itemIds.filter { it.isNotBlank() }.distinct()
        if (cleanIds.isEmpty()) return
        if (cleanIds.any { _state.value.playback.currentItemId == it }) stopPlayback(userRequested = true)
        launchLibraryMutation(text(R.string.service_remove_midi_files, cleanIds.size)) {
            repository.deleteFiles(cleanIds)
        }
    }

    fun renameMidiFile(itemId: String, title: String) {
        launchLibraryMutation(text(R.string.service_rename_midi_file)) {
            repository.renameFile(itemId, title)
        }
    }

    fun createPlaylist(name: String) {
        launchLibraryMutation(text(R.string.service_create_playlist)) {
            repository.createPlaylist(name).snapshot
        }
    }

    fun createPlaylist(name: String, itemIds: List<String>) {
        val count = itemIds.distinct().size
        launchLibraryMutation(text(R.string.service_create_playlist_with_count, count)) {
            repository.createPlaylist(name, itemIds).snapshot
        }
    }

    fun deletePlaylist(playlistId: String) {
        if (_state.value.playback.playlistId == playlistId) stopPlayback(userRequested = false)
        launchLibraryMutation(text(R.string.service_delete_playlist)) {
            repository.deletePlaylist(playlistId)
        }
    }

    fun renamePlaylist(playlistId: String, name: String) {
        launchLibraryMutation(text(R.string.service_rename_playlist)) {
            repository.renamePlaylist(playlistId, name)
        }
    }

    fun setPlaylistColor(playlistId: String, colorHex: String?) {
        launchLibraryMutation(text(R.string.service_update_playlist_color)) {
            repository.setPlaylistColor(playlistId, colorHex)
        }
    }

    fun duplicatePlaylist(playlistId: String) {
        launchLibraryMutation(text(R.string.service_duplicate_playlist)) {
            repository.duplicatePlaylist(playlistId).snapshot
        }
    }

    fun addToPlaylist(playlistId: String, itemId: String) {
        launchLibraryMutation(text(R.string.service_add_to_playlist)) {
            repository.addToPlaylist(playlistId, itemId)
        }
    }

    fun addToPlaylist(playlistId: String, itemIds: List<String>) {
        launchLibraryMutation(text(R.string.service_add_files_to_playlist, itemIds.size)) {
            repository.addToPlaylist(playlistId, itemIds)
        }
    }

    fun addDeviceFilesToPlaylist(playlistId: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        postMessage(text(R.string.service_adding_device_files))
        serviceScope.launch(libraryDispatcher) {
            try {
                val mutation = repository.addDeviceFilesToPlaylist(playlistId, uris)
                val prepared = prepareLibrarySnapshot(mutation.snapshot)
                val selectedSources = uris.mapTo(HashSet()) { it.toString() }
                val availableIds = mutation.snapshot.linkedFiles
                    .filter { it.sourceUri in selectedSources }.mapTo(HashSet()) { it.id }
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(unavailableLinkedFileIds = it.unavailableLinkedFileIds - availableIds) }
                    publishLibrary(prepared, text(R.string.service_add_files_to_playlist, mutation.value.size))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    postMessage(text(R.string.service_device_files_failed, unknownError(error)))
                }
            }
        }
    }

    fun locatePlaylistFile(itemId: String, uri: Uri) {
        stopPlaybackIfUsing(itemId)
        serviceScope.launch(libraryDispatcher) {
            try {
                val prepared = prepareLibrarySnapshot(repository.relinkPlaylistFile(itemId, uri))
                withContext(Dispatchers.Main) {
                    _state.update {
                        it.copy(
                            unavailableLinkedFileIds = it.unavailableLinkedFileIds - itemId,
                            playback = if (it.playback.currentItemId == itemId && it.playback.mode == PlaybackMode.Error) {
                                PlaybackUiState()
                            } else it.playback
                        )
                    }
                    publishLibrary(prepared, text(R.string.service_playlist_updated))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    postMessage(text(R.string.service_relink_failed, unknownError(error)))
                }
            }
        }
    }

    fun removeFromPlaylist(playlistId: String, index: Int) {
        // A running queue owns its item list. Stop before dropping a link that the queue
        // could still read, since removing its last reference also releases source access.
        val itemId = libraryPlaylistsById[playlistId]?.itemIds?.getOrNull(index)
        if (itemId != null && libraryFilesById[itemId]?.sourceUri != null &&
            _state.value.playback.playlistId == playlistId) {
            stopPlayback(userRequested = false)
        }
        launchLibraryMutation(text(R.string.service_remove_from_playlist)) {
            repository.removeFromPlaylist(playlistId, index)
        }
    }

    fun movePlaylistItem(playlistId: String, fromIndex: Int, direction: Int) {
        launchLibraryMutation(text(R.string.service_playlist_updated)) {
            repository.movePlaylistItem(playlistId, fromIndex, direction)
        }
    }

    fun exportMidiFile(itemId: String, uri: Uri) {
        val item = libraryFilesById[itemId] ?: return
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                contentResolver.openOutputStream(uri).use { output ->
                    requireNotNull(output) { "Could not open export destination." }
                    output.write(repository.readMidiBytes(item))
                }
            }.onSuccess {
                withContext(Dispatchers.Main) { postMessage(text(R.string.service_exported_title, playbackTitle(item))) }
            }.onFailure {
                withContext(Dispatchers.Main) { postMessage(text(R.string.service_could_not_export_title, playbackTitle(item))) }
            }
        }
    }

    fun shareMidiFileIntent(itemId: String): Intent? {
        val item = libraryFilesById[itemId] ?: return null
        val uri = item.sourceUri?.let(Uri::parse) ?: run {
            val file = repository.fileFor(item)
            if (!file.exists()) return null
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = "audio/midi"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, item.originalName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun exportLibraryBackup(uri: Uri) {
        serviceScope.launch(libraryDispatcher) {
            runCatching {
                val json = repository.exportBackupJson()
                contentResolver.openOutputStream(uri).use { output ->
                    requireNotNull(output) { "Could not open backup destination." }
                    output.write(json.toByteArray(Charsets.UTF_8))
                }
            }.onSuccess {
                withContext(Dispatchers.Main) { postMessage(text(R.string.service_library_backup_exported)) }
            }.onFailure {
                withContext(Dispatchers.Main) { postMessage(text(R.string.service_could_not_export_library_backup)) }
            }
        }
    }

    fun restoreLibraryBackup(uri: Uri) {
        stopPlayback(userRequested = false)
        serviceScope.launch(libraryDispatcher) {
            runCatching {
                val json = contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Could not open backup file." }
                    input.readBytes().toString(Charsets.UTF_8)
                }
                repository.restoreBackupJson(json)
                prepareLibrarySnapshot(repository.ensureDemoMidi())
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    publishLibrary(it, text(R.string.service_library_backup_restored))
                }
            }.onFailure {
                withContext(Dispatchers.Main) { postMessage(text(R.string.service_could_not_restore_library_backup)) }
            }
        }
    }

    fun purgeLibrary() {
        stopPlayback(userRequested = false)
        serviceScope.launch(libraryDispatcher) {
            runCatching {
                prepareLibrarySnapshot(repository.purgeLibrary())
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    publishLibrary(it, text(R.string.service_library_purged))
                }
            }.onFailure {
                withContext(Dispatchers.Main) { postMessage(text(R.string.service_could_not_purge_library)) }
            }
        }
    }

    fun autoReconnectIfPossible(force: Boolean = false) {
        reconnectIfPossible(force = force, requestedAddress = null)
    }

    fun reconnect(address: String) {
        if (address.isBlank()) return
        reconnectIfPossible(force = true, requestedAddress = address)
    }

    private fun reconnectIfPossible(force: Boolean, requestedAddress: String?) {
        if (autoReconnectPausedForDevicePicker && !force) return
        if (_state.value.connection.connected || _state.value.connection.connecting) return
        if (_state.value.connection.scanning) {
            if (requestedAddress == null) return
            stopBleScan(connectReconnectFallback = false)
        }
        if (force) clearManualDisconnectSuppression()
        if (manualDisconnectSuppressed() && !force) return
        refreshKnownDevices()
        val allCandidates = knownReconnectCandidates()
        val refreshedCandidates = if (requestedAddress == null) {
            allCandidates
        } else {
            allCandidates.filter { candidate -> sameConnectionTarget(candidate.address, requestedAddress) }
                .ifEmpty {
                    val requestedName = _state.value.connection
                        .takeIf { connection -> sameConnectionTarget(connection.rememberedDeviceAddress, requestedAddress) }
                        ?.rememberedDeviceName
                        ?: text(R.string.service_preferred_midi_device)
                    listOf(KnownMidiDevice(requestedAddress, requestedName))
                }
        }
        val preferred = refreshedCandidates.firstOrNull() ?: return
        val available = refreshedCandidates.firstNotNullOfOrNull { candidate ->
            availableAutoReconnectAddress(candidate.address)?.let { address -> candidate to address }
        }
        if (available != null) {
            val (candidate, address) = available
            postMessage(text(R.string.service_reconnecting_to, candidate.name))
            connect(address)
            return
        }
        val allowFallback = requestedAddress == null
        val initialFallbackAddress = if (allowFallback) {
            refreshedCandidates
                .drop(1)
                .firstNotNullOfOrNull { availableAutoReconnectAddress(it.address) }
        } else {
            null
        }
        if (!hasScanPermission()) {
            postMessage(text(R.string.service_bluetooth_scan_permission_needed_for, preferred.name))
            return
        }
        postMessage(text(R.string.service_looking_known_ble))
        startBleScan(
            autoConnectKnownDevices = true,
            initialFallbackAddress = initialFallbackAddress,
            preferredReconnectAddress = preferred.address,
            reconnectFallbackEnabled = allowFallback
        )
    }

    fun refreshBluetoothState() {
        val adapter = bluetoothManager.adapter
        _state.update {
            it.copy(
                connection = it.connection.copy(
                    bluetoothAvailable = adapter != null,
                    bluetoothEnabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
                )
            )
        }
    }

    fun refreshKnownDevices() {
        refreshBluetoothState()
        refreshBondedBluetoothDevices()
        refreshAndroidMidiDevices()
    }

    fun startBleScan(
        autoConnectKnownDevices: Boolean = false,
        initialFallbackAddress: String? = null,
        preferredReconnectAddress: String? = null,
        reconnectFallbackEnabled: Boolean = autoConnectKnownDevices
    ) {
        if (!autoConnectKnownDevices) clearHiddenDevices()
        refreshKnownDevices()
        if (!hasScanPermission()) {
            postMessage(text(R.string.service_bluetooth_scan_permission_required))
            return
        }
        val adapter = bluetoothManager.adapter
        if (adapter == null) {
            postMessage(text(R.string.service_no_bluetooth_hardware))
            return
        }
        if (!isBluetoothEnabled()) {
            _state.update {
                it.copy(
                    connection = it.connection.copy(bluetoothEnabled = false, scanning = false),
                    lastMessage = text(R.string.service_bluetooth_off_scan)
                )
            }
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            postMessage(text(R.string.service_ble_scan_unavailable))
            return
        }

        stopBleScan(connectReconnectFallback = false)
        beginBleScanSession(autoConnectKnownDevices)
        refreshBondedBluetoothDevices()
        refreshAndroidMidiDevices()
        scanAutoConnectKnownDevices = autoConnectKnownDevices
        scanPreferredReconnectAddress = preferredReconnectAddress ?: knownReconnectCandidates().firstOrNull()?.address
        scanFallbackReconnectAddress = initialFallbackAddress
        scanReconnectFallbackEnabled = reconnectFallbackEnabled
        val message = when {
            autoConnectKnownDevices -> text(R.string.service_looking_known_ble)
            _state.value.connection.connected -> text(R.string.service_looking_another_ble)
            else -> text(R.string.service_scanning_nearby)
        }
        _state.update {
            it.copy(
                bleDevices = mergedDeviceList(),
                connection = it.connection.copy(scanning = true, bluetoothEnabled = true, message = message),
                lastMessage = message
            )
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                addScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { addScanResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                scanTimeoutJob?.cancel()
                scanTimeoutJob = null
                scanCallback = null
                finishBleScanSession("failed with Android error $errorCode")
                clearReconnectScanState()
                val message = text(R.string.service_ble_scan_failed, errorCode)
                _state.update {
                    it.copy(
                        connection = it.connection.copy(scanning = false, message = message),
                        lastMessage = message
                    )
                }
            }
        }

        scanCallback = callback
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
            .build()

        try {
            scanner.startScan(null, settings, callback)
            scanTimeoutJob = serviceScope.launch {
                delay(if (autoConnectKnownDevices) AUTO_RECONNECT_SCAN_WINDOW_MS else SCAN_WINDOW_MS)
                stopBleScan(connectReconnectFallback = true)
            }
        } catch (security: SecurityException) {
            finishBleScanSession("stopped because Bluetooth permission was denied")
            clearReconnectScanState()
            val message = text(R.string.service_bluetooth_permission_denied)
            _state.update {
                it.copy(
                    connection = it.connection.copy(scanning = false, message = message),
                    lastMessage = message
                )
            }
        }
    }

    private fun beginBleScanSession(autoConnectKnownDevices: Boolean) {
        scanSessionId += 1
        scanStartedAtMs = SystemClock.elapsedRealtime()
        scanResultCountsByAddress.clear()
        devicesByAddress.clear()
        bleScanItemsByAddress.clear()
        bleScanSeenAtMsByAddress.clear()
        bleScanSeenAtMsByName.clear()
        val mode = if (autoConnectKnownDevices) "auto-reconnect" else "manual"
        lastScanSummary = "BLE scan[$scanSessionId] is running in $mode mode."
        logEvent(lastScanSummary)
    }

    private fun finishBleScanSession(reason: String) {
        val session = scanSessionId
        val startedAt = scanStartedAtMs
        val durationMs = if (startedAt > 0L) SystemClock.elapsedRealtime() - startedAt else 0L
        val advertisementCount = scanResultCountsByAddress.values.sum()
        val devices = bleScanItemsByAddress.values.toList()
        val deviceSummary = devices
            .sortedWith(
                compareByDescending<BleMidiDeviceItem> { it.standardBleMidi }
                    .thenByDescending { it.likelyMidi }
                    .thenByDescending { it.rssi ?: -999 }
                    .thenBy { it.name }
            )
            .take(10)
            .joinToString("; ") { device ->
                val count = scanResultCountsByAddress[device.address] ?: 0
                val midi = when {
                    device.standardBleMidi -> "standard-midi"
                    device.likelyMidi -> "likely-midi"
                    else -> "plain-ble"
                }
                "${device.name}/${device.address} rssi=${device.rssi ?: "?"} $midi ads=$count"
            }
            .ifBlank { "none" }
        val moreDevices = (devices.size - 10).coerceAtLeast(0)
        val suffix = if (moreDevices > 0) "; +$moreDevices more" else ""
        lastScanSummary = "BLE scan[$session] $reason after ${durationMs}ms: ${devices.size} devices, $advertisementCount advertisements; $deviceSummary$suffix"
        logEvent(lastScanSummary)
        scanStartedAtMs = 0L
    }

    @SuppressLint("MissingPermission")
    fun stopBleScan() {
        stopBleScan(connectReconnectFallback = false)
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan(connectReconnectFallback: Boolean) {
        scanTimeoutJob?.cancel()
        scanTimeoutJob = null
        val shouldUseFallback = connectReconnectFallback && scanAutoConnectKnownDevices && scanReconnectFallbackEnabled
        val fallbackAddress = scanFallbackReconnectAddress
        val callback = scanCallback ?: run {
            clearReconnectScanState()
            _state.update { it.copy(connection = it.connection.scanStopped()) }
            return
        }
        scanCallback = null
        runCatching {
            if (hasScanPermission()) bluetoothManager.adapter?.bluetoothLeScanner?.stopScan(callback)
        }
        finishBleScanSession(if (connectReconnectFallback) "timed out" else "stopped")
        clearReconnectScanState()
        _state.update { it.copy(connection = it.connection.scanStopped()) }
        if (shouldUseFallback && fallbackAddress != null && !_state.value.connection.connected && !_state.value.connection.connecting) {
            val fallback = knownReconnectCandidates().firstOrNull { sameConnectionTarget(it.address, fallbackAddress) }
            postMessage(text(R.string.service_preferred_not_found_reconnecting, fallback?.name ?: text(R.string.service_known_midi_device)))
            mainHandler.post { connect(availableConnectionAddress(fallbackAddress) ?: fallbackAddress) }
        }
    }

    fun connect(address: String) {
        refreshAndroidMidiDevices()
        val resolvedAddress = availableConnectionAddress(address) ?: address
        val currentConnection = _state.value.connection
        if (
            (currentConnection.connected || currentConnection.connecting) &&
            sameConnectionTarget(currentConnection.address, resolvedAddress)
        ) {
            val name = currentConnection.deviceName ?: currentConnection.rememberedDeviceName ?: text(R.string.service_that_midi_device)
            postMessage(if (currentConnection.connecting) text(R.string.service_already_connecting, name) else text(R.string.service_already_connected, name))
            return
        }
        clearManualDisconnectSuppression()
        if (isAndroidMidiConnectionId(resolvedAddress)) {
            connectAndroidMidiDevice(resolvedAddress)
            return
        }
        val device = devicesByAddress[resolvedAddress]
        if (device == null) {
            updateConnectionMessage(text(R.string.service_scan_list_missing))
            return
        }
        if (!hasConnectPermission()) {
            updateConnectionMessage(text(R.string.service_connect_permission_required))
            return
        }
        val directlyConnectable = isDirectBluetoothMidiConnectionAvailable(resolvedAddress)
        if (!isRecentlyScannedBleDevice(resolvedAddress) && !directlyConnectable) {
            val name = runCatching { displayNameForBluetoothDevice(resolvedAddress, device, null) }.getOrDefault(text(R.string.service_that_ble_device))
            updateConnectionMessage(text(R.string.service_device_not_seen, name))
            return
        }
        val generation = connectionGeneration.incrementAndGet()
        stopBleScan()
        prepareForConnectionChange()
        val name = displayNameForBluetoothDevice(resolvedAddress, device, null)
        logEvent(
            "Connecting BLE MIDI name=$name address=$resolvedAddress known=${isKnownDeviceAddress(resolvedAddress)} " +
                "recent=${isRecentlyScannedBleDevice(resolvedAddress)} bonded=${isBondedBluetoothDevice(device)}"
        )
        _state.update {
            it.copy(
                connection = ConnectionUiState(
                    connected = false,
                    connecting = true,
                    scanning = false,
                    deviceName = name,
                    address = resolvedAddress,
                    rememberedDeviceName = rememberedDeviceName(),
                    rememberedDeviceAddress = rememberedDeviceAddress(),
                    autoReconnectSuppressed = manualDisconnectSuppressed(),
                    message = text(R.string.service_connecting_to, name)
                ),
                lastMessage = text(R.string.service_connecting_to, name)
            )
        }

        try {
            midiManager.openBluetoothDevice(device, { openedDevice ->
                if (!isCurrentConnectionAttempt(generation, resolvedAddress) || !isBluetoothEnabled()) {
                    runCatching { openedDevice?.close() }
                    return@openBluetoothDevice
                }
                if (openedDevice == null) {
                    logEvent("BLE MIDI open returned null for $name address=$resolvedAddress")
                    val failureMessage = bluetoothConnectionFailureMessage(
                        connectionId = resolvedAddress,
                        info = null,
                        baseMessage = text(R.string.service_could_not_open_ble, name)
                    )
                    _state.update {
                        it.copy(
                            connection = rememberedConnection(message = failureMessage),
                            lastMessage = text(R.string.service_connection_failed)
                        )
                    }
                    return@openBluetoothDevice
                }
                finishMidiConnection(openedDevice, name, resolvedAddress, generation)
            }, mainHandler)
        } catch (security: SecurityException) {
            if (isCurrentConnectionAttempt(generation, resolvedAddress)) {
                logEvent("BLE MIDI connect permission denied for $name address=$resolvedAddress")
                _state.update {
                    it.copy(
                        connection = rememberedConnection(message = text(R.string.service_bluetooth_connect_permission_denied)),
                        lastMessage = text(R.string.service_connection_permission_denied)
                    )
                }
            }
        } catch (t: Throwable) {
            if (isCurrentConnectionAttempt(generation, resolvedAddress)) {
                logEvent("BLE MIDI connect failed for $name address=$resolvedAddress: ${t.message ?: t::class.java.simpleName}")
                val failureMessage = bluetoothConnectionFailureMessage(
                    connectionId = resolvedAddress,
                    info = null,
                    baseMessage = text(R.string.service_android_could_not_start_ble)
                )
                _state.update {
                    it.copy(
                        connection = rememberedConnection(message = failureMessage),
                        lastMessage = text(R.string.service_connection_failed_detail, unknownError(t))
                    )
                }
            }
        }
    }

    private fun prepareForConnectionChange() {
        val wasActive = _state.value.playback.isActive
        connectionMonitorJob?.cancel()
        connectionVerificationJob?.cancel()
        connectionVerificationJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        playbackGeneration.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        diagnosticJob?.cancel()
        diagnosticJob = null
        skipRequest = 0
        seekRequestUs = -1L
        sendActiveNoteOffMessages()
        if (wasActive) sendPanicMessages()
        closeMidiConnection()
        if (wasActive) {
            _state.update { it.copy(playback = PlaybackUiState(), playbackChannels = emptyList()) }
            updatePlaybackSurfaces(updateNotification = true)
            stopForegroundIfNeeded()
            releaseWakeLock()
        }
    }

    fun disconnect() {
        connectionGeneration.incrementAndGet()
        connectionMonitorJob?.cancel()
        connectionVerificationJob?.cancel()
        connectionVerificationJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        diagnosticJob?.cancel()
        diagnosticJob = null
        suppressAutoReconnectAfterManualDisconnect()
        stopPlayback(userRequested = true)
        closeMidiConnection()
        _state.update {
            it.copy(
                connection = rememberedConnection(message = text(R.string.service_disconnected)),
                lastMessage = text(R.string.service_disconnected_period)
            )
        }
    }

    fun continueOffline() {
        connectionGeneration.incrementAndGet()
        reconnectJob?.cancel()
        reconnectJob = null
        stopBleScan()
        suppressAutoReconnectAfterManualDisconnect()
        _state.update {
            it.copy(
                connection = rememberedConnection(message = text(R.string.service_auto_reconnect_paused)),
                lastMessage = text(R.string.service_continuing_offline)
            )
        }
    }

    fun renameDevice(address: String, name: String) {
        val cleanName = cleanStoredDeviceName(name)
        if (cleanName.isBlank()) return
        val aliases = deviceAliases().toMutableMap()
        connectionTargetAliases(address).forEach { aliasAddress ->
            aliases[aliasAddress] = cleanName
        }
        val updatedKnownDevices = knownDevices().map { known ->
            if (sameConnectionTarget(known.address, address)) known.copy(name = cleanName) else known
        }
        val editor = prefs.edit()
            .putString(PREF_DEVICE_ALIASES, aliases.toSortedMap().entries.joinToString("\n") { "${it.key}\t${it.value}" })
            .putString(PREF_KNOWN_DEVICES, updatedKnownDevices.joinToString("\n") { "${it.address}\t${it.name}" })
        if (sameConnectionTarget(rememberedDeviceAddress(), address)) {
            editor.putString(PREF_LAST_DEVICE_NAME, cleanName)
        }
        editor.apply()
        _state.update {
            val connection = it.connection
            val updatedConnection = if (sameConnectionTarget(connection.address, address)) {
                connection.copy(
                    deviceName = cleanName,
                    rememberedDeviceName = rememberedDeviceName(),
                    rememberedDeviceAddress = rememberedDeviceAddress()
                )
            } else {
                connection.copy(
                    rememberedDeviceName = rememberedDeviceName(),
                    rememberedDeviceAddress = rememberedDeviceAddress()
                )
            }
            it.copy(
                bleDevices = mergedDeviceList(),
                connection = updatedConnection,
                lastMessage = text(R.string.service_renamed_device, cleanName)
            )
        }
    }

    fun addDevice(address: String) {
        val currentItem = mergedDeviceList().firstOrNull { sameConnectionTarget(it.address, address) }
        val cleanName = cleanStoredDeviceName(
            currentItem?.name ?: deviceAlias(address) ?: text(R.string.service_saved_adapter_default, shortBluetoothIdentifier(address))
        ).ifBlank { text(R.string.service_midi_device_lower) }
        val updatedKnownDevices = (listOf(KnownMidiDevice(address, cleanName)) + knownDevices().filterNot {
            sameConnectionTarget(it.address, address)
        }).take(8)
        val hidden = hiddenDevices() - connectionTargetAliases(address)
        prefs.edit()
            .putString(PREF_KNOWN_DEVICES, updatedKnownDevices.joinToString("\n") { "${it.address}\t${it.name}" })
            .putString(PREF_HIDDEN_DEVICES, hidden.sorted().joinToString("\n"))
            .putBoolean(PREF_MANUAL_DISCONNECT, false)
            .apply()
        _state.update {
            it.copy(
                bleDevices = mergedDeviceList(),
                connection = it.connection.copy(
                    rememberedDeviceName = rememberedDeviceName(),
                    rememberedDeviceAddress = rememberedDeviceAddress(),
                    autoReconnectSuppressed = manualDisconnectSuppressed()
                ),
                lastMessage = text(R.string.service_add_device, cleanName)
            )
        }
    }

    fun removeDevice(address: String) {
        val connection = _state.value.connection
        val name = _state.value.bleDevices.firstOrNull { it.address == address }?.name
            ?: (if (connection.address == address) connection.deviceName else null)
            ?: text(R.string.service_midi_device_lower)
        val wasCurrentConnection = connection.address == address
        if (wasCurrentConnection) {
            connectionGeneration.incrementAndGet()
            connectionMonitorJob?.cancel()
            connectionVerificationJob?.cancel()
            connectionVerificationJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            stopPlayback(userRequested = true)
            closeMidiConnection()
        }

        hideDevice(address)
        connectionTargetAliases(address).forEach { alias ->
            devicesByAddress.remove(alias)
            bleScanItemsByAddress.remove(alias)
            midiDevicesByConnectionId.remove(alias)
        }

        val remainingKnownDevices = knownDevices().filterNot { sameConnectionTarget(it.address, address) }
        val remainingAliases = deviceAliases().filterNot { (aliasAddress, _) ->
            sameConnectionTarget(aliasAddress, address)
        }
        val editor = prefs.edit()
            .putString(PREF_KNOWN_DEVICES, remainingKnownDevices.joinToString("\n") { "${it.address}\t${it.name}" })
            .putString(PREF_DEVICE_ALIASES, remainingAliases.toSortedMap().entries.joinToString("\n") { "${it.key}\t${it.value}" })
            .putBoolean(PREF_MANUAL_DISCONNECT, false)
        if (sameConnectionTarget(rememberedDeviceAddress(), address)) {
            editor.remove(PREF_LAST_DEVICE_ADDRESS)
                .remove(PREF_LAST_DEVICE_NAME)
        }
        editor.apply()

        _state.update {
            val updatedConnection = if (wasCurrentConnection) {
                rememberedConnection(message = text(R.string.service_remove_device_from_app, name))
            } else {
                it.connection.copy(
                    rememberedDeviceName = rememberedDeviceName(),
                    rememberedDeviceAddress = rememberedDeviceAddress(),
                    autoReconnectSuppressed = manualDisconnectSuppressed()
                )
            }
            it.copy(
                bleDevices = mergedDeviceList(),
                connection = updatedConnection,
                lastMessage = text(R.string.service_remove_device_from_list, name)
            )
        }
    }

    fun forgetRememberedDevice() {
        disconnect()
        prefs.edit()
            .remove(PREF_LAST_DEVICE_ADDRESS)
            .remove(PREF_LAST_DEVICE_NAME)
            .remove(PREF_KNOWN_DEVICES)
            .remove(PREF_DEVICE_ALIASES)
            .remove(PREF_HIDDEN_DEVICES)
            .putBoolean(PREF_MANUAL_DISCONNECT, false)
            .apply()
        _state.update {
            it.copy(
                connection = it.connection.copy(
                    rememberedDeviceAddress = null,
                    rememberedDeviceName = null,
                    autoReconnectSuppressed = false,
                    message = text(R.string.service_no_preferred_midi_device)
                ),
                lastMessage = text(R.string.service_forgot_preferred_midi_device)
            )
        }
    }

    fun connectionDiagnostics(): String {
        refreshKnownDevices()
        val connection = _state.value.connection
        val known = knownDevices()
        return buildString {
            appendLine("Bluetooth hardware: ${if (connection.bluetoothAvailable) "available" else "not reported"}")
            appendLine("Bluetooth: ${if (connection.bluetoothEnabled) "on" else "off"}")
            appendLine("Connected: ${connection.deviceName ?: "no"}")
            appendLine("Preferred: ${connection.rememberedDeviceName ?: "none"}")
            appendLine("Reconnect paused: ${if (connection.autoReconnectSuppressed) "yes" else "no"}")
            appendLine("Known saved devices: ${known.size}")
            known.forEach { device ->
                appendLine("- ${device.name} (${device.address})")
            }
            appendLine("Last BLE scan: $lastScanSummary")
            appendLine("Visible MIDI devices: ${_state.value.bleDevices.size}")
            _state.value.bleDevices.forEach { device ->
                appendLine("- ${device.name} (${device.source}, ${device.detail})")
            }
        }.trim()
    }

    private fun connectAndroidMidiDevice(connectionId: String) {
        clearManualDisconnectSuppression()
        val info = midiDevicesByConnectionId[connectionId]
        if (info == null) {
            postMessage(text(R.string.service_android_midi_unavailable))
            return
        }
        val name = displayNameForMidiDevice(info)
        if (!isAvailableAndroidMidiConnection(connectionId)) {
            val message = if (isBluetoothMidiConnection(connectionId, info)) {
                text(R.string.service_android_bt_not_attached, name)
            } else {
                text(R.string.service_android_not_attached, name)
            }
            postMessage(message)
            return
        }
        val generation = connectionGeneration.incrementAndGet()
        stopBleScan()
        prepareForConnectionChange()
        _state.update {
            it.copy(
                connection = ConnectionUiState(
                    connected = false,
                    connecting = true,
                    scanning = false,
                    bluetoothAvailable = it.connection.bluetoothAvailable,
                    bluetoothEnabled = it.connection.bluetoothEnabled,
                    deviceName = name,
                    address = connectionId,
                    rememberedDeviceName = rememberedDeviceName(),
                    rememberedDeviceAddress = rememberedDeviceAddress(),
                    autoReconnectSuppressed = manualDisconnectSuppressed(),
                    message = text(R.string.service_connecting_to, name)
                ),
                lastMessage = text(R.string.service_connecting_to, name)
            )
        }

        try {
            midiManager.openDevice(info, { openedDevice ->
                val needsBluetooth = isBluetoothMidiConnection(connectionId, info)
                if (!isCurrentConnectionAttempt(generation, connectionId) || (needsBluetooth && !isBluetoothEnabled())) {
                    runCatching { openedDevice?.close() }
                    return@openDevice
                }
                if (openedDevice == null) {
                    val message = if (needsBluetooth) {
                        bluetoothConnectionFailureMessage(
                            connectionId = connectionId,
                            info = info,
                            baseMessage = text(R.string.service_could_not_open_midi, name)
                        )
                    } else {
                        text(R.string.service_could_not_open_midi, name)
                    }
                    _state.update {
                        it.copy(
                            connection = rememberedConnection(message = message),
                            lastMessage = text(R.string.service_connection_failed)
                        )
                    }
                    return@openDevice
                }
                finishMidiConnection(openedDevice, name, connectionId, generation)
            }, mainHandler)
        } catch (t: Throwable) {
            if (isCurrentConnectionAttempt(generation, connectionId)) {
                val needsBluetooth = isBluetoothMidiConnection(connectionId, info)
                val message = if (needsBluetooth) {
                    bluetoothConnectionFailureMessage(
                        connectionId = connectionId,
                        info = info,
                        baseMessage = text(R.string.service_android_could_not_start_midi)
                    )
                } else {
                    text(R.string.service_android_could_not_start_midi)
                }
                _state.update {
                    it.copy(
                        connection = rememberedConnection(message = message),
                        lastMessage = text(R.string.service_connection_failed_detail, unknownError(t))
                    )
                }
            }
        }
    }

    private fun finishMidiConnection(openedDevice: MidiDevice, name: String, connectionId: String, generation: Long) {
        if (!isCurrentConnectionAttempt(generation, connectionId)) {
            runCatching { openedDevice.close() }
            return
        }
        // A Bluetooth MIDI open callback can arrive without device metadata.
        val info: MidiDeviceInfo? = openedDevice.info
        if (info == null) {
            logEvent("MIDI device $name opened without device metadata connectionId=$connectionId")
            runCatching { openedDevice.close() }
            if (isCurrentConnectionAttempt(generation, connectionId)) {
                val baseMessage = text(R.string.service_could_not_open_midi, name)
                val message = if (isBluetoothMidiConnection(connectionId, null)) {
                    bluetoothConnectionFailureMessage(connectionId, null, baseMessage)
                } else {
                    baseMessage
                }
                _state.update {
                    it.copy(
                        connection = rememberedConnection(message = message),
                        lastMessage = text(R.string.service_connection_failed)
                    )
                }
            }
            return
        }
        logEvent("Opened MIDI device name=$name connectionId=$connectionId info=${midiDeviceDebugSummary(info)}")
        val inputPort = runCatching {
            val inputPortInfo = info.ports.firstOrNull { it.type == MidiDeviceInfo.PortInfo.TYPE_INPUT }
            val portNumber = inputPortInfo?.portNumber ?: 0
            openedDevice.openInputPort(portNumber)
        }.getOrNull()
        if (inputPort == null) {
            logEvent("MIDI device $name opened without an available input port.")
            runCatching { openedDevice.close() }
            if (isCurrentConnectionAttempt(generation, connectionId)) {
                val message = if (isBluetoothMidiConnection(connectionId, info)) {
                    bluetoothConnectionFailureMessage(
                        connectionId = connectionId,
                        info = info,
                        baseMessage = text(R.string.service_opened_no_input_port, name)
                    )
                } else {
                    text(R.string.service_opened_no_input_port, name)
                }
                _state.update {
                    it.copy(
                        connection = rememberedConnection(message = message),
                        lastMessage = text(R.string.service_no_input_port)
                    )
                }
            }
            return
        }
        val outputPort = runCatching {
            val outputPortInfo = info.ports.firstOrNull { it.type == MidiDeviceInfo.PortInfo.TYPE_OUTPUT }
            outputPortInfo?.let { openedDevice.openOutputPort(it.portNumber) }
        }.getOrNull()
        if (!isCurrentConnectionAttempt(generation, connectionId)) {
            runCatching { inputPort.close() }
            runCatching { outputPort?.close() }
            runCatching { openedDevice.close() }
            return
        }
        midiDevice = openedDevice
        midiInputPort = inputPort
        midiOutputPort = outputPort
        connectedMidiDeviceInfo = info
        logEvent("MIDI ports for $name: input=open output=${if (outputPort == null) "unavailable" else "open"}")
        connectionVerificationJob?.cancel()
        connectionVerificationJob = null
        if (!isConnectionHealthy(connectionId)) {
            _state.update {
                it.copy(
                    connection = it.connection.copy(
                        connecting = true,
                        message = text(R.string.service_waiting_android_bt_attach, name)
                    ),
                    lastMessage = text(R.string.service_waiting_android_bt_attach, name)
                )
            }
            scheduleInitialConnectionVerification(name, connectionId, generation)
            return
        }
        if (isBluetoothMidiConnection(connectionId, info)) {
            _state.update {
                it.copy(
                    connection = it.connection.copy(
                        connecting = true,
                        message = text(R.string.service_finalizing_ble, name)
                    ),
                    lastMessage = text(R.string.service_finalizing_ble, name)
                )
            }
            scheduleInitialConnectionVerification(name, connectionId, generation, BLE_MIDI_READY_SETTLE_MS)
            return
        }
        markMidiConnectionConnected(name, connectionId)
    }

    private fun markMidiConnectionConnected(name: String, connectionId: String) {
        reconnectJob?.cancel()
        reconnectJob = null
        rememberConnectedDevice(connectionId, name)
        clearBluetoothConnectionFailures(connectionId, connectedMidiDeviceInfo)
        logEvent("Connected MIDI name=$name connectionId=$connectionId")
        _state.update {
            it.copy(
                connection = ConnectionUiState(
                    connected = true,
                    connecting = false,
                    scanning = false,
                    bluetoothAvailable = it.connection.bluetoothAvailable,
                    bluetoothEnabled = it.connection.bluetoothEnabled,
                    deviceName = name,
                    address = connectionId,
                    rememberedDeviceName = name,
                    rememberedDeviceAddress = connectionId,
                    autoReconnectSuppressed = false,
                    message = text(R.string.service_connected_to, name)
                ),
                lastMessage = text(R.string.service_connected_to_period, name)
            )
        }
        startConnectionMonitor(name, connectionId)
    }

    private fun scheduleInitialConnectionVerification(
        name: String,
        connectionId: String,
        generation: Long,
        delayMs: Long = CONNECTION_ATTACH_VERIFY_DELAY_MS
    ) {
        connectionVerificationJob?.cancel()
        connectionVerificationJob = serviceScope.launch {
            delay(delayMs)
            if (!isCurrentConnectionAttempt(generation, connectionId)) return@launch
            if (isConnectionHealthy(connectionId)) {
                markMidiConnectionConnected(name, connectionId)
                return@launch
            }
            val needsBluetooth = isBluetoothMidiConnection(connectionId, connectedMidiDeviceInfo)
            val message = if (needsBluetooth) {
                text(R.string.service_opened_ble_attach_failed, name)
            } else {
                text(R.string.service_opened_no_longer_attached, name)
            }
            val finalMessage = if (needsBluetooth) {
                bluetoothConnectionFailureMessage(connectionId, connectedMidiDeviceInfo, message)
            } else {
                message
            }
            logEvent("$name opened as MIDI, but verification failed. needsBluetooth=$needsBluetooth")
            closeMidiConnection()
            _state.update {
                it.copy(
                    connection = rememberedConnection(message = finalMessage),
                    playback = PlaybackUiState(),
                    playbackChannels = emptyList(),
                    lastMessage = if (needsBluetooth) text(R.string.service_ble_attach_not_finished, name) else text(R.string.service_no_longer_attached, name)
                )
            }
            updatePlaybackSurfaces(updateNotification = true)
            stopForegroundIfNeeded()
            releaseWakeLock()
        }
    }

    private fun startConnectionMonitor(name: String, connectionId: String) {
        connectionMonitorJob?.cancel()
        connectionMonitorJob = serviceScope.launch(Dispatchers.Default) {
            var missedChecks = 0
            while (isActive) {
                delay(2_000L)
                val connection = _state.value.connection
                if (!connection.connected || connection.address != connectionId) return@launch
                val healthy = withContext(Dispatchers.Main) { isConnectionHealthy(connectionId) }
                if (healthy) {
                    missedChecks = 0
                } else {
                    missedChecks++
                    if (missedChecks >= 2) {
                        withContext(Dispatchers.Main) {
                            handleConnectionLost(text(R.string.service_device_disconnected, name))
                        }
                        return@launch
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isConnectionHealthy(connectionId: String): Boolean {
        if (midiInputPort == null || midiDevice == null) return false
        val openedInfo = connectedMidiDeviceInfo
        val needsBluetooth = isBluetoothMidiConnection(connectionId, openedInfo)
        if (needsBluetooth) {
            refreshBluetoothState()
            if (!isBluetoothEnabled()) return false
        }
        refreshAndroidMidiDevices()
        val openedConnectionId = openedInfo?.let { midiConnectionId(it) }
        val midiDevicePresent = midiDevicesByConnectionId.keys.any { availableConnectionId ->
            sameConnectionTarget(availableConnectionId, connectionId) ||
                sameConnectionTarget(availableConnectionId, openedConnectionId)
        }
        return midiDevicePresent && (!needsBluetooth || isBluetoothMidiConnectionAttached(connectionId, openedInfo))
    }

    private fun isBluetoothMidiConnection(connectionId: String, info: MidiDeviceInfo?): Boolean {
        return info?.type == MidiDeviceInfo.TYPE_BLUETOOTH ||
            info?.let { midiBluetoothDevice(it) } != null ||
            bluetoothAddressFromConnectionId(connectionId) != null ||
            !isAndroidMidiConnectionId(connectionId)
    }

    private fun isLikelyBluetoothConnectionTarget(connectionId: String): Boolean =
        bluetoothAddressFromConnectionId(connectionId) != null || !isAndroidMidiConnectionId(connectionId)

    @SuppressLint("MissingPermission")
    private fun bluetoothConnectionFailureKey(connectionId: String, info: MidiDeviceInfo?): String? {
        val bluetoothAddress = bluetoothAddressFromConnectionId(connectionId)
            ?: info?.let { midiBluetoothDevice(it) }?.let { device ->
                runCatching { device.address }.getOrNull()
            }
            ?: connectionId.takeUnless { isAndroidMidiConnectionId(it) }
        return bluetoothAddress?.takeIf { it.isNotBlank() }
    }

    private fun bluetoothConnectionFailureMessage(
        connectionId: String,
        info: MidiDeviceInfo?,
        baseMessage: String
    ): String {
        val key = bluetoothConnectionFailureKey(connectionId, info) ?: return baseMessage
        val failures = synchronized(bluetoothConnectionFailureLock) {
            val next = (bluetoothConnectionFailuresByTarget[key] ?: 0) + 1
            bluetoothConnectionFailuresByTarget[key] = next
            if (bluetoothConnectionFailuresByTarget.size > 24) {
                val eldest = bluetoothConnectionFailuresByTarget.keys.firstOrNull()
                if (eldest != null && eldest != key) bluetoothConnectionFailuresByTarget.remove(eldest)
            }
            next
        }
        return if (failures >= 2) {
            "$baseMessage ${text(R.string.service_bluetooth_factory_reset_tip)}"
        } else {
            baseMessage
        }
    }

    private fun clearBluetoothConnectionFailures(connectionId: String, info: MidiDeviceInfo?) {
        val keys = buildSet {
            bluetoothConnectionFailureKey(connectionId, info)?.let(::add)
            connectionTargetAliases(connectionId).forEach { alias ->
                bluetoothConnectionFailureKey(alias, null)?.let(::add)
            }
        }
        if (keys.isEmpty()) return
        synchronized(bluetoothConnectionFailureLock) {
            keys.forEach { bluetoothConnectionFailuresByTarget.remove(it) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isBluetoothMidiConnectionAttached(connectionId: String, info: MidiDeviceInfo?): Boolean {
        val device = bluetoothDeviceForMidiConnection(connectionId, info) ?: return true
        if (!hasConnectPermission()) return true
        return runCatching {
            bluetoothManager.getConnectionState(device, BluetoothProfile.GATT) == BluetoothProfile.STATE_CONNECTED ||
                bluetoothManager.getConnectedDevices(BluetoothProfile.GATT).any { connectedDevice ->
                    bluetoothDevicesReferToSameDevice(device, connectedDevice)
                }
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun bluetoothDevicesReferToSameDevice(left: BluetoothDevice, right: BluetoothDevice): Boolean {
        val leftAddress = runCatching { left.address }.getOrNull()
        val rightAddress = runCatching { right.address }.getOrNull()
        if (!leftAddress.isNullOrBlank() && leftAddress == rightAddress) return true
        val leftName = runCatching { left.name }.getOrNull()
        val rightName = runCatching { right.name }.getOrNull()
        return !leftName.isNullOrBlank() && leftName == rightName
    }

    private fun bluetoothDeviceForMidiConnection(connectionId: String, info: MidiDeviceInfo?): BluetoothDevice? {
        info?.let { midiBluetoothDevice(it) }?.let { return it }
        val bluetoothAddress = bluetoothAddressFromConnectionId(connectionId)
            ?: connectionId.takeUnless { isAndroidMidiConnectionId(it) }
        return bluetoothAddress?.let { devicesByAddress[it] }
    }

    @SuppressLint("MissingPermission")
    private fun noteBluetoothPairingRequest(intent: Intent) {
        val device = intent.bluetoothDeviceExtra() ?: return
        val address = runCatching { device.address }.getOrNull() ?: return
        val variant = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, BluetoothDevice.ERROR)
        val key = intent.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, BluetoothDevice.ERROR)
        val name = runCatching { displayNameForBluetoothDevice(address, device, null) }.getOrDefault(text(R.string.service_bluetooth_device))
        logEvent("Bluetooth pairing request for $name address=$address variant=${pairingVariantName(variant)} key=${if (key == BluetoothDevice.ERROR) "none" else "present"}")
        notePairingForCurrentMidiLink(address, name, "pairing request")
    }

    @SuppressLint("MissingPermission")
    private fun noteBluetoothBondStateChanged(intent: Intent) {
        val device = intent.bluetoothDeviceExtra() ?: return
        val address = runCatching { device.address }.getOrNull() ?: return
        val previousState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
        val newState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
        val name = runCatching { displayNameForBluetoothDevice(address, device, null) }.getOrDefault(text(R.string.service_bluetooth_device))
        logEvent("Bluetooth bond state for $name address=$address: ${bondStateName(previousState)} -> ${bondStateName(newState)}")
        if (newState == BluetoothDevice.BOND_BONDING) notePairingForCurrentMidiLink(address, name, "bonding state")
        if (!currentConnectionMatchesBluetoothDevice(address)) return
        val connection = _state.value.connection
        if (!connection.connected && !connection.connecting) return
        val message = when (newState) {
            BluetoothDevice.BOND_BONDING -> text(R.string.service_pairing_ok, name)
            BluetoothDevice.BOND_BONDED -> text(R.string.service_connected_with_pairing, name)
            BluetoothDevice.BOND_NONE -> if (previousState == BluetoothDevice.BOND_BONDING && connection.connected) {
                text(R.string.service_pairing_not_completed, name)
            } else {
                null
            }
            else -> null
        } ?: return
        _state.update {
            it.copy(
                connection = it.connection.copy(message = message),
                lastMessage = message
            )
        }
    }

    private fun notePairingForCurrentMidiLink(
        address: String,
        name: String,
        source: String
    ) {
        if (!currentConnectionMatchesBluetoothDevice(address)) return
        val connection = _state.value.connection
        if (!connection.connected && !connection.connecting) return
        logEvent(
            "Android Bluetooth pairing requested for active BLE MIDI link name=$name address=$address source=$source"
        )
        val message = text(R.string.service_pairing_ok, name)
        _state.update {
            it.copy(
                connection = it.connection.copy(message = message),
                lastMessage = message
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun noteBluetoothDeviceDisconnected(device: BluetoothDevice?) {
        if (device == null) return
        val address = runCatching { device.address }.getOrNull() ?: return
        val connection = _state.value.connection
        if (!connection.connected && !connection.connecting) return
        if (!currentConnectionMatchesBluetoothDevice(address)) return
        val name = connection.deviceName ?: runCatching { safeDeviceName(device) }.getOrDefault(text(R.string.service_midi_device_lower))
        AppEventLog.append("$name reported a Bluetooth-layer disconnect; waiting for MIDI I/O confirmation.")
        scheduleConnectionVerification(text(R.string.service_device_disconnected, name))
    }

    private fun scheduleConnectionVerification(message: String) {
        val connection = _state.value.connection
        val address = connection.address ?: return
        if (!connection.connected && !connection.connecting) return
        val generation = connectionGeneration.get()
        connectionVerificationJob?.cancel()
        connectionVerificationJob = serviceScope.launch {
            delay(1_200L)
            if (connectionGeneration.get() != generation) return@launch
            val current = _state.value.connection
            if ((!current.connected && !current.connecting) || current.address != address) return@launch
            if (!isConnectionHealthy(address)) handleConnectionLost(message)
        }
    }

    @SuppressLint("MissingPermission")
    private fun currentConnectionMatchesBluetoothDevice(address: String): Boolean {
        val connectionAddress = _state.value.connection.address ?: return false
        if (connectionAddress == address) return true
        if (connectionAddress == androidBluetoothMidiConnectionId(address)) return true
        if (!isAndroidMidiConnectionId(connectionAddress)) return false
        val bluetoothDevice = midiDevicesByConnectionId[connectionAddress]?.let { midiBluetoothDevice(it) }
            ?: midiDevice?.info?.let { midiBluetoothDevice(it) }
        return runCatching { bluetoothDevice?.address == address }.getOrDefault(false)
    }

    private fun handleBluetoothTurnedOff() {
        AppEventLog.append("Bluetooth turned off.")
        connectionGeneration.incrementAndGet()
        stopBleScan()
        if (_state.value.connection.connected || _state.value.connection.connecting) {
            handleConnectionLost(text(R.string.service_bluetooth_turned_off))
        } else {
            _state.update {
                it.copy(
                    connection = it.connection.copy(
                        bluetoothEnabled = false,
                        scanning = false,
                        connecting = false,
                        message = text(R.string.service_bluetooth_off)
                    ),
                    lastMessage = text(R.string.service_bluetooth_off_period)
                )
            }
        }
    }

    private fun handleConnectionLost(message: String) {
        val connection = _state.value.connection
        if (!connection.connected && !connection.connecting) return
        val deviceName = connection.deviceName ?: connection.rememberedDeviceName ?: text(R.string.service_midi_device_lower)
        logEvent("Connection lost for $deviceName address=${connection.address ?: "unknown"}: $message")
        connectionMonitorJob?.cancel()
        connectionVerificationJob?.cancel()
        connectionVerificationJob = null
        connectionGeneration.incrementAndGet()
        playbackGeneration.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        skipRequest = 0
        seekRequestUs = -1L
        clearPlaybackItemAliases()
        closeMidiConnection()
        val timeoutSeconds = appSettings.reconnectTimeoutSeconds.coerceIn(10, 180)
        _state.update {
            it.copy(
                connection = rememberedConnection(message = text(R.string.service_reconnecting_for, message, timeoutSeconds)),
                playback = PlaybackUiState(),
                playbackChannels = emptyList(),
                kuhmann = it.kuhmann.copy(activePlaybackResultKey = null),
                lastMessage = text(R.string.service_connection_lost_name, deviceName)
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
        stopForegroundIfNeeded()
        releaseWakeLock()
        if (appSettings.autoReconnectEnabled && !manualDisconnectSuppressed()) {
            startTimedReconnect(deviceName, timeoutSeconds)
        }
    }

    private fun startTimedReconnect(deviceName: String, timeoutSeconds: Int) {
        reconnectJob?.cancel()
        reconnectJob = serviceScope.launch {
            val deadline = System.currentTimeMillis() + timeoutSeconds.coerceIn(10, 180) * 1_000L
            while (isActive && System.currentTimeMillis() < deadline) {
                if (_state.value.connection.connected) return@launch
                autoReconnectIfPossible()
                delay(appSettings.reconnectIntervalSeconds.coerceIn(3, 60) * 1_000L)
            }
            if (!_state.value.connection.connected) {
                stopBleScan()
                val rememberedAddress = rememberedDeviceAddress()
                val message = if (!rememberedAddress.isNullOrBlank() && isLikelyBluetoothConnectionTarget(rememberedAddress)) {
                    bluetoothConnectionFailureMessage(
                        connectionId = rememberedAddress,
                        info = null,
                        baseMessage = text(R.string.service_could_not_reconnect, deviceName)
                    )
                } else {
                    text(R.string.service_could_not_reconnect, deviceName)
                }
                _state.update {
                    it.copy(
                        connection = rememberedConnection(message = message),
                        lastMessage = text(R.string.service_reconnect_timed_out)
                    )
                }
            }
        }
    }

    fun playFile(itemId: String) {
        val item = libraryFilesById[itemId]
        if (item == null) {
            postMessage(text(R.string.service_could_not_find_midi_file))
            return
        }
        playItems(listOf(item), playlistName = null, playlistId = null, startIndex = 0)
    }

    fun playPlaylist(playlistId: String, shuffled: Boolean? = null) {
        val playlist = libraryPlaylistsById[playlistId]
        if (playlist == null) {
            postMessage(text(R.string.service_could_not_find_playlist))
            return
        }
        val items = playlist.itemIds.mapNotNull { libraryFilesById[it] }
        if (items.isEmpty()) {
            postMessage(text(R.string.service_playlist_empty))
            return
        }
        val shouldShuffle = shuffled ?: appSettings.shufflePlaylistsByDefault
        playItems(if (shouldShuffle) items.shuffled() else items, playlist.name, playlistId = playlist.id, startIndex = 0)
    }

    fun playPlaylistFromIndex(playlistId: String, startIndex: Int) {
        val playlist = libraryPlaylistsById[playlistId]
        if (playlist == null) {
            postMessage(text(R.string.service_could_not_find_playlist))
            return
        }
        if (startIndex !in playlist.itemIds.indices) {
            postMessage(text(R.string.service_could_not_find_playlist_track))
            return
        }
        val items = playlist.itemIds.mapNotNull { libraryFilesById[it] }
        val selectedItemId = playlist.itemIds[startIndex]
        val playbackStartIndex = items.indexOfFirst { it.id == selectedItemId }
        if (items.isEmpty() || playbackStartIndex < 0) {
            postMessage(text(R.string.service_could_not_find_playlist_track))
            return
        }
        playItems(items, playlist.name, playlistId = playlist.id, startIndex = playbackStartIndex)
    }

    fun pausePlayback() {
        if (!_state.value.playback.isPlaying) return
        pendingPauseCleanups.incrementAndGet()
        _state.update {
            val playback = it.playback.copy(mode = PlaybackMode.Paused)
            it.copy(
                playback = playback,
                lastPlayback = playback.toLastPlaybackSnapshot(it.playbackChannels),
                lastMessage = text(R.string.service_playback_paused)
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
        serviceScope.launch(playbackDispatcher) {
            try {
                sendActiveNoteOffMessages()
            } finally {
                val remainingCleanups = pendingPauseCleanups.decrementAndGet().coerceAtLeast(0)
                if (remainingCleanups == 0 && _state.value.playback.isPlaying) {
                    // Resume may have arrived while cleanup was queued; request a post-cleanup restore.
                    sustainPedalRestoreRequests.incrementAndGet()
                }
            }
        }
    }

    fun resumePlayback() {
        if (!_state.value.playback.isPaused) return
        sustainPedalRestoreRequests.incrementAndGet()
        _state.update {
            val playback = it.playback.copy(mode = PlaybackMode.Playing)
            it.copy(
                playback = playback,
                lastPlayback = playback.toLastPlaybackSnapshot(it.playbackChannels),
                lastMessage = text(R.string.service_playback_resumed)
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
    }

    fun seekPlayback(progressUs: Long) {
        val playback = _state.value.playback
        if (!playback.isActive || playback.durationUs <= 0L) return
        val cleanProgressUs = progressUs.coerceIn(0L, playback.durationUs)
        seekRequestUs = cleanProgressUs
        _state.update {
            val playback = it.playback.copy(progressUs = cleanProgressUs)
            it.copy(
                playback = playback,
                lastPlayback = playback.toLastPlaybackSnapshot(it.playbackChannels),
                lastMessage = text(R.string.service_seeking_to, cleanProgressUs.formatClockTime())
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
    }

    fun skipToNext() {
        val playback = _state.value.playback
        if (!playback.isActive || playback.isPreparing) return
        seekRequestUs = -1L
        skipRequest = 1
        _state.update {
            val playback = it.playback.copy(mode = PlaybackMode.Playing)
            it.copy(
                playback = playback,
                lastPlayback = playback.toLastPlaybackSnapshot(it.playbackChannels),
                lastMessage = text(R.string.service_skip_next)
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
        serviceScope.launch(Dispatchers.IO) { sendPanicMessages() }
    }

    fun skipToPrevious() {
        val playback = _state.value.playback
        if (!playback.isActive || playback.isPreparing) return
        seekRequestUs = -1L
        skipRequest = -1
        _state.update {
            val playback = it.playback.copy(mode = PlaybackMode.Playing)
            it.copy(
                playback = playback,
                lastPlayback = playback.toLastPlaybackSnapshot(it.playbackChannels),
                lastMessage = text(R.string.service_skip_previous)
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
        serviceScope.launch(Dispatchers.IO) { sendPanicMessages() }
    }

    private fun togglePlaybackFromMediaControls() {
        val playback = _state.value.playback
        when {
            playback.isPlaying -> pausePlayback()
            playback.isPaused -> resumePlayback()
            playback.isPreparing -> stopPlayback()
        }
    }

    fun setVolume(percent: Int) {
        val cleanPercent = percent.coerceIn(APP_VOLUME_MIN_PERCENT, APP_VOLUME_MAX_PERCENT)
        _state.update { it.copy(volumePercent = cleanPercent) }
        if (::mediaSessionVolumeProvider.isInitialized) {
            mediaSessionVolumeProvider.setCurrentVolume(cleanPercent)
        }
        if (appSettings.volumeControlMode == VolumeControlMode.StandardMidiVolume) {
            serviceScope.launch(playbackDispatcher) {
                sendVolumeMessages(cleanPercent)
            }
        }
    }

    private fun adjustVolume(direction: Int) {
        val currentPercent = _state.value.volumePercent
        val adjustedPercent = adjustedAppVolumePercent(currentPercent, direction)
        if (adjustedPercent != currentPercent) {
            setVolume(adjustedPercent)
        }
    }

    private fun restoreRecordingRecovery() {
        _state.update { it.copy(recording = it.recording.copy(isRecovering = true)) }
        serviceScope.launch(Dispatchers.IO) {
            val result = runCatching {
                synchronized(recordingRecoveryLock) {
                    recordingRecoveryStore.read()?.also { recovered ->
                        synchronized(recordingLock) { pendingRecording = recovered }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { recovered ->
                    _state.update {
                        it.copy(recording = recovered?.toUiState(text(R.string.service_recording_recovered)) ?: RecordingUiState())
                    }
                }.onFailure { error ->
                    // Do not allow a new take to overwrite a recovery file we cannot read.
                    _state.update {
                        it.copy(recording = RecordingUiState(
                            hasPendingRecording = true,
                            message = text(R.string.service_recording_recovery_failed, unknownError(error))
                        ))
                    }
                }
            }
        }
    }

    private fun PendingRecording.toUiState(message: String) = RecordingUiState(
        hasPendingRecording = true,
        title = title,
        eventCount = events.size,
        durationUs = durationUs,
        message = message
    )

    /** Called under recordingLock; stopping freezes the endpoint before disconnect or save IO. */
    private fun snapshotRecording(title: String): PendingRecording? =
        recordingEvents.takeIf { it.isNotEmpty() }?.let { events ->
            val endTimeUs = if (recordingStartedNs == 0L) 0L else {
                val endNs = recordingStoppedNs.takeIf { it != 0L } ?: System.nanoTime()
                ((endNs - recordingStartedNs) / 1_000L).coerceAtLeast(0L)
            }
            PendingRecording(title, events.toList(), recordingId, endTimeUs = endTimeUs)
        }

    private fun checkpointRecording() = synchronized(recordingRecoveryLock) {
        val capture = synchronized(recordingLock) {
            pendingRecording ?: snapshotRecording(_state.value.recording.title)
        }
        if (capture != null) recordingRecoveryStore.write(capture)
    }

    private fun startRecordingCheckpoints() {
        recordingRecoveryJob?.cancel()
        recordingRecoveryJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(1_000L)
                runCatching { checkpointRecording() }.onSuccess {
                    recordingCheckpointError = null
                }.onFailure { error ->
                    recordingCheckpointError = text(R.string.service_recording_checkpoint_failed, unknownError(error))
                    withContext(Dispatchers.Main) {
                        _state.update {
                            it.copy(recording = it.recording.copy(
                                message = recordingCheckpointError ?: it.recording.message
                            ))
                        }
                    }
                }
            }
        }
    }

    fun startRecording(title: String) {
        val current = _state.value.recording
        if (current.isRecovering || current.needsService) return
        if (current.hasPendingRecording) {
            postMessage(text(R.string.service_recording_resolve_pending))
            return
        }
        if (!_state.value.connection.connected || midiOutputPort == null) {
            postMessage(text(R.string.service_connect_before_recording))
            return
        }
        val cleanTitle = title.trim().ifBlank { text(R.string.record_default_title) }
        _state.update { it.copy(recording = RecordingUiState(isCountingDown = true, title = cleanTitle)) }
        // Recording has its own foreground lifetime, including count-in and the final save.
        try {
            startService(Intent(this, NoteCastService::class.java))
            startForegroundForRecording()
            acquireWakeLock()
        } catch (error: Exception) {
            _state.update { it.copy(recording = RecordingUiState(message = unknownError(error))) }
            finishRecordingLifetime()
            return
        }
        val countdownSeconds = appSettings.recordingCountdownSeconds.coerceIn(0, 8)
        if (countdownSeconds > 0) {
            recordingCountdownJob = serviceScope.launch {
                for (remaining in countdownSeconds downTo 1) {
                    _state.update {
                        it.copy(
                            recording = it.recording.copy(
                                message = if (appSettings.recordingMetronomeEnabled) {
                                    text(R.string.service_count_in, remaining)
                                } else {
                                    text(R.string.service_recording_starts_in_dots, remaining)
                                }
                            ),
                            lastMessage = text(R.string.service_recording_starts_in, remaining)
                        )
                    }
                    updateNotification(cleanTitle)
                    delay(1_000L)
                }
                beginRecording(cleanTitle)
            }
            return
        }
        beginRecording(cleanTitle)
    }

    private fun beginRecording(cleanTitle: String) {
        val outputPort = midiOutputPort
        if (outputPort == null || _state.value.recording.hasPendingRecording || _state.value.recording.isSaving) {
            preserveRecordingOnDisconnect()
            return
        }
        val parser = MidiStreamParser()
        val receiver = object : MidiReceiver() {
            override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
                recordIncomingMidi(parser, msg, offset, count, timestamp)
            }

            override fun onFlush() {
                synchronized(recordingLock) {
                    if (recordingParser === parser) parser.reset()
                }
            }
        }
        synchronized(recordingLock) {
            recordingEvents.clear()
            recordingId = UUID.randomUUID().toString()
            recordingCheckpointError = null
            recordingStartedNs = if (appSettings.autoTrimRecordingSilence) 0L else System.nanoTime()
            recordingStoppedNs = 0L
            recordingReceiver = receiver
            recordingParser = parser
            _state.update {
                it.copy(
                    recording = RecordingUiState(
                        isRecording = true,
                        title = cleanTitle,
                        message = text(R.string.service_waiting_midi_input)
                    ),
                    lastMessage = text(R.string.service_recording_started, cleanTitle)
                )
            }
        }
        runCatching {
            outputPort.connect(receiver)
            startRecordingCheckpoints()
            updateNotification(cleanTitle)
        }.onFailure {
            preserveRecordingOnDisconnect()
            postMessage(text(R.string.service_recording_failed_to_start))
        }
    }

    fun finishRecording(title: String) {
        val current = _state.value.recording
        if (current.isRecovering || current.isSaving || (!current.isRecording && !current.hasPendingRecording)) return
        stopRecordingReceiver()
        recordingRecoveryJob?.cancel()
        val cleanTitle = title.trim().ifBlank { current.title.ifBlank { text(R.string.record_default_title) } }
        val pending = synchronized(recordingLock) {
            (pendingRecording?.copy(title = cleanTitle)
                ?: snapshotRecording(cleanTitle))
                ?.also {
                    pendingRecording = it
                    recordingEvents.clear()
                    recordingStartedNs = 0L
                }
        }
        if (pending == null) {
            if (current.hasPendingRecording) {
                restoreRecordingRecovery()
            } else {
                _state.update { it.copy(recording = RecordingUiState(message = text(R.string.service_recording_discarded_no_input))) }
                finishRecordingLifetime()
            }
            return
        }
        _state.update { it.copy(recording = pending.toUiState(text(R.string.record_saving)).copy(isSaving = true)) }
        updateNotification(cleanTitle)
        serviceScope.launch(Dispatchers.IO) {
            try {
                // A failed checkpoint must not prevent a save to a working library.
                runCatching { checkpointRecording() }.onFailure { Log.w(LOG_TAG, "Recording checkpoint failed", it) }
                val bytes = pending.midiBytes()
                val (item, prepared) = withContext(libraryDispatcher) {
                    val mutation = repository.saveRecordedMidi(
                        title = cleanTitle,
                        bytes = bytes,
                        targetPlaylistId = appSettings.recordingTargetPlaylistId,
                        recordingId = pending.id
                    )
                    val prepared = prepareLibrarySnapshot(mutation.snapshot)
                    // Complete cleanup with the committed write, even if the UI coroutine is cancelled.
                    synchronized(recordingRecoveryLock) {
                        recordingRecoveryStore.delete()
                        synchronized(recordingLock) { pendingRecording = null }
                    }
                    mutation.value to prepared
                }
                withContext(Dispatchers.Main) {
                    publishLibrary(prepared, text(R.string.service_recording_saved_title, playbackTitle(item)))
                    _state.update { it.copy(recording = RecordingUiState(message = text(R.string.service_recording_saved, playbackTitle(item)))) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    _state.update {
                        it.copy(
                            recording = pending.toUiState(text(R.string.service_could_not_save_recording, unknownError(error))),
                            lastMessage = text(R.string.service_recording_save_failed)
                        )
                    }
                }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { finishRecordingLifetime() }
            }
        }
    }

    fun exportPendingRecording(uri: Uri, title: String) {
        val current = _state.value.recording
        if (current.isSaving || current.isRecovering || !current.hasPendingRecording) return
        val pending = synchronized(recordingLock) { pendingRecording } ?: return
        val copy = pending.copy(title = title.trim().ifBlank { pending.title })
        _state.update { it.copy(recording = current.copy(isSaving = true)) }
        serviceScope.launch(Dispatchers.IO) {
            try {
                contentResolver.openOutputStream(uri, "wt").use { output ->
                    requireNotNull(output) { "Could not open export destination." }
                    output.write(copy.midiBytes())
                }
                _state.update { it.copy(recording = current.copy(message = text(R.string.service_recording_copy_exported))) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _state.update { it.copy(recording = current.copy(message = text(R.string.service_could_not_save_recording, unknownError(error)))) }
            } finally {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { finishRecordingLifetime() }
            }
        }
    }

    fun cancelRecording() {
        if (_state.value.recording.isSaving || _state.value.recording.isRecovering) return
        recordingCountdownJob?.cancel()
        recordingCountdownJob = null
        stopRecordingReceiver()
        recordingRecoveryJob?.cancel()
        val current = _state.value.recording
        _state.update { it.copy(recording = current.copy(isRecording = false, isCountingDown = false, isSaving = true)) }
        serviceScope.launch(Dispatchers.IO) {
            val result = runCatching {
                synchronized(recordingRecoveryLock) {
                    recordingRecoveryStore.delete()
                    synchronized(recordingLock) {
                        pendingRecording = null
                        recordingEvents.clear()
                        recordingStartedNs = 0L
                    }
                }
            }
            withContext(Dispatchers.Main) {
                result.onSuccess {
                    _state.update { it.copy(recording = RecordingUiState(message = text(R.string.service_recording_cancelled))) }
                }.onFailure { error ->
                    preserveRecordingOnDisconnect()
                    _state.update { it.copy(recording = it.recording.copy(isSaving = false, hasPendingRecording = true, message = unknownError(error))) }
                }
                finishRecordingLifetime()
            }
        }
    }

    private fun preserveRecordingOnDisconnect() {
        recordingCountdownJob?.cancel()
        recordingCountdownJob = null
        recordingRecoveryJob?.cancel()
        stopRecordingReceiver()
        synchronized(recordingLock) {
            if (_state.value.recording.isRecording) {
                pendingRecording = snapshotRecording(_state.value.recording.title)
                recordingEvents.clear()
                recordingStartedNs = 0L
                _state.update {
                    it.copy(recording = pendingRecording?.toUiState(text(R.string.service_recording_interrupted))
                        ?: RecordingUiState(message = text(R.string.service_recording_discarded_no_input)))
                }
            } else if (_state.value.recording.isCountingDown) {
                _state.update { it.copy(recording = RecordingUiState(message = text(R.string.service_recording_cancelled))) }
            }
        }
        // onDestroy cannot depend on a coroutine surviving serviceJob.cancel().
        runCatching { checkpointRecording() }.onFailure { Log.w(LOG_TAG, "Recording recovery could not be saved", it) }
        if (!destroying) finishRecordingLifetime()
    }

    private fun finishRecordingLifetime() {
        if (destroying) return
        if (_state.value.playback.isActive) {
            updateNotification(_state.value.playback.currentTitle ?: text(R.string.app_name))
        } else {
            stopForegroundIfNeeded()
            releaseWakeLock()
        }
    }

    fun stopPlayback(userRequested: Boolean = true) {
        val generation = playbackGeneration.incrementAndGet()
        val wasActive = _state.value.playback.isActive
        playbackJob?.cancel()
        playbackJob = null
        skipRequest = 0
        seekRequestUs = -1L
        clearPlaybackItemAliases()
        serviceScope.launch(Dispatchers.IO) {
            if (wasActive) sendPanicMessages()
            withContext(Dispatchers.Main) {
                if (!isCurrentPlayback(generation)) return@withContext
                _state.update {
                    it.copy(
                        playback = PlaybackUiState(),
                        playbackChannels = emptyList(),
                        kuhmann = it.kuhmann.copy(activePlaybackResultKey = null),
                        lastMessage = if (userRequested) text(R.string.service_playback_stopped) else it.lastMessage
                    )
                }
                updatePlaybackSurfaces(updateNotification = true)
                stopForegroundIfNeeded()
                releaseWakeLock()
            }
        }
    }

    fun stopPlaybackOrQuietOutputs() {
        if (_state.value.playback.isActive) {
            stopPlayback(userRequested = true)
        } else {
            sendStoppedOutputCleanup()
        }
    }

    private fun sendStoppedOutputCleanup(): Job {
        val generation = playbackGeneration.incrementAndGet()
        playbackJob?.cancel()
        playbackJob = null
        skipRequest = 0
        seekRequestUs = -1L
        return serviceScope.launch(Dispatchers.IO) {
            repeat(2) { index ->
                sendPanicMessages(clearTrackedNotesAfterSend = index == 1)
                delay(120)
            }
            withContext(Dispatchers.Main) {
                if (!isCurrentPlayback(generation)) return@withContext
                _state.update {
                    it.copy(
                        playback = PlaybackUiState(),
                        playbackChannels = emptyList(),
                        lastMessage = text(R.string.service_stop_cleanup)
                    )
                }
                updatePlaybackSurfaces(updateNotification = true)
                stopForegroundIfNeeded()
                releaseWakeLock()
            }
        }
    }

    private fun playItems(items: List<MidiLibraryItem>, playlistName: String?, playlistId: String?, startIndex: Int) {
        if (midiInputPort == null || !_state.value.connection.connected) {
            postMessage(text(R.string.service_connect_before_playing))
            return
        }
        if (items.isEmpty()) {
            postMessage(text(R.string.service_nothing_to_play))
            return
        }
        val cleanStartIndex = startIndex.coerceIn(items.indices)
        val generation = playbackGeneration.incrementAndGet()
        val replacingActivePlayback = _state.value.playback.isActive || playbackJob?.isActive == true
        val firstItem = items[cleanStartIndex]
        activePlaybackTitleItem = firstItem
        val previousPlaybackJob = playbackJob
        skipRequest = 0
        seekRequestUs = -1L
        diagnosticJob?.cancel()
        previousPlaybackJob?.cancel()
        clearPlaybackItemAliases()
        _state.update {
            val playback = PlaybackUiState(
                mode = PlaybackMode.Preparing,
                currentTitle = playbackTitle(firstItem),
                currentItemId = firstItem.id,
                playlistName = playlistName,
                playlistId = playlistId,
                currentTrackNumber = cleanStartIndex + 1,
                totalTracks = items.size,
                durationUs = firstItem.durationUs
            )
            it.copy(
                playback = playback,
                playbackChannels = emptyList(),
                lastPlayback = playback.toLastPlaybackSnapshot(emptyList()),
                kuhmann = it.kuhmann.copy(activePlaybackResultKey = null),
                lastMessage = if (replacingActivePlayback) text(R.string.service_switching_to_title, playbackTitle(firstItem)) else text(R.string.service_preparing_title, playbackTitle(firstItem))
            )
        }
        updatePlaybackSurfaces(updateNotification = true)
        playbackJob = serviceScope.launch(playbackDispatcher) {
            if (replacingActivePlayback) {
                previousPlaybackJob?.join()
                sendPanicMessages()
                delay(120)
            }
            runPlayback(items, playlistName, playlistId, generation, cleanStartIndex)
        }
    }

    private suspend fun runPlayback(items: List<MidiLibraryItem>, playlistName: String?, playlistId: String?, generation: Long, startIndex: Int) {
        var completedNormally = false
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            withContext(Dispatchers.Main) {
                acquireWakeLock()
                startForegroundForPlayback(playbackTitle(items[startIndex]))
            }
            var index = startIndex
            while (index in items.indices) {
                coroutineContext.ensureActive()
                val item = items[index]
                val settingsSnapshot = appSettings
                withContext(Dispatchers.Main) {
                    if (!isCurrentPlayback(generation)) return@withContext
                    activePlaybackTitleItem = item
                    _state.update {
                        val playback = PlaybackUiState(
                            mode = PlaybackMode.Preparing,
                            currentTitle = playbackTitle(item),
                            currentItemId = item.id,
                            playlistName = playlistName,
                            playlistId = playlistId,
                            currentTrackNumber = index + 1,
                            totalTracks = items.size,
                            progressUs = 0L,
                            durationUs = item.durationUs
                        )
                        it.copy(
                            playback = playback,
                            playbackChannels = emptyList(),
                            lastPlayback = playback.toLastPlaybackSnapshot(emptyList()),
                            lastMessage = text(R.string.service_preparing_title, playbackTitle(item))
                        )
                    }
                    updatePlaybackSurfaces(updateNotification = true)
                }
                val playbackData = loadPreparedSequence(item, settingsSnapshot)
                val sequence = playbackData.sequence
                coroutineContext.ensureActive()
                withContext(Dispatchers.Main) {
                    if (!isCurrentPlayback(generation)) return@withContext
                    _state.update {
                        val playback = PlaybackUiState(
                            mode = PlaybackMode.Playing,
                            currentTitle = playbackTitle(item),
                            currentItemId = item.id,
                            playlistName = playlistName,
                            playlistId = playlistId,
                            currentTrackNumber = index + 1,
                            totalTracks = items.size,
                            progressUs = 0L,
                            durationUs = sequence.durationUs
                        )
                        it.copy(
                            playback = playback,
                            playbackChannels = playbackData.channels,
                            lastPlayback = playback.toLastPlaybackSnapshot(playbackData.channels),
                            lastMessage = text(R.string.service_playing_title, playbackTitle(item))
                        )
                    }
                    updatePlaybackSurfaces(updateNotification = true)
                }
                sendVolumeMessages(_state.value.volumePercent)
                try {
                    playSequence(sequence, item, generation, playbackData.seekIndex)
                    sendPanicMessages()
                    delay(250)
                    nextTrackIndex(index, items.size, playlistName != null, settingsSnapshot)?.let { next ->
                        index = next
                    } ?: break
                } catch (skip: TrackSkipRequest) {
                    sendPanicMessages()
                    delay(160)
                    index = if (skip.direction > 0) index + 1 else (index - 1).coerceAtLeast(0)
                }
            }
            completedNormally = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (missing: MidiRepository.LinkedMidiUnavailableException) {
            if (isCurrentPlayback(generation)) {
                withContext(Dispatchers.Main) {
                    val item = libraryFilesById[missing.itemId]
                    val title = item?.let(::playbackTitle) ?: _state.value.playback.currentTitle.orEmpty()
                    val message = text(R.string.service_linked_file_unavailable, title)
                    _state.update {
                        val playback = it.playback.copy(mode = PlaybackMode.Error, error = message)
                        it.copy(
                            unavailableLinkedFileIds = it.unavailableLinkedFileIds + missing.itemId,
                            playback = playback,
                            playbackChannels = emptyList(),
                            lastPlayback = playback.toLastPlaybackSnapshot(emptyList()),
                            lastMessage = message
                        )
                    }
                    updatePlaybackSurfaces(updateNotification = true)
                }
            }
        } catch (io: IOException) {
            if (isCurrentPlayback(generation)) {
                withContext(Dispatchers.Main) {
                    handleConnectionLost(text(R.string.service_midi_connection_lost))
                }
            }
        } catch (t: Throwable) {
            if (isCurrentPlayback(generation)) {
                withContext(Dispatchers.Main) {
                    _state.update {
                        it.copy(
                            playback = PlaybackUiState(mode = PlaybackMode.Error, error = t.message ?: text(R.string.service_playback_failed)),
                            playbackChannels = emptyList(),
                            lastMessage = text(R.string.service_playback_error_detail, unknownError(t))
                        )
                    }
                    updatePlaybackSurfaces(updateNotification = true)
                }
                sendPanicMessages()
            }
        } finally {
            if (isCurrentPlayback(generation)) sendPanicMessages()
            withContext(Dispatchers.Main) {
                if (!isCurrentPlayback(generation)) return@withContext
                if (completedNormally) {
                    _state.update {
                        it.copy(
                            playback = PlaybackUiState(),
                            playbackChannels = emptyList(),
                            lastMessage = if (playlistName == null) text(R.string.service_playback_finished) else text(R.string.service_playlist_finished)
                        )
                    }
                    updatePlaybackSurfaces(updateNotification = true)
                }
                stopForegroundIfNeeded()
                releaseWakeLock()
                playbackJob = null
            }
        }
    }

    private suspend fun runExternalPreviewPlayback(
        result: KuhmannMidiResult,
        title: String,
        temporaryItemId: String,
        generation: Long
    ) {
        var completedNormally = false
        var playbackStarted = false
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            withContext(Dispatchers.Main) {
                acquireWakeLock()
                startForegroundForPlayback(_state.value.playback.currentTitle ?: title)
            }

            val bytes = withContext(Dispatchers.IO) { downloadExternalMidiBytes(result) }
            coroutineContext.ensureActive()
            val parsed = MidiFileParser.parse(bytes, result.filename.ifBlank { title })
            val prepared = prepareSequence(
                sequence = parsed,
                settings = appSettings
            )
            val channels = parsed.playbackChannelInfos()
            val playbackData = PreparedPlaybackData(
                sequence = prepared,
                channels = channels
            )
            val item = MidiLibraryItem(
                id = temporaryItemId,
                title = title,
                originalName = result.filename.ifBlank { "$title.mid" },
                storedFileName = "",
                durationUs = prepared.durationUs,
                importedAtMs = System.currentTimeMillis(),
                notes = text(R.string.service_external_preview_note, result.source.displayName)
            )

            coroutineContext.ensureActive()
            withContext(Dispatchers.Main) {
                if (!isCurrentPlayback(generation)) return@withContext
                _state.update {
                    val playback = PlaybackUiState(
                        mode = PlaybackMode.Playing,
                        currentTitle = playbackTitle(item),
                        currentItemId = displayPlaybackItemId(item.id),
                        currentTrackNumber = 1,
                        totalTracks = 1,
                        progressUs = 0L,
                        durationUs = prepared.durationUs
                    )
                    it.copy(
                        playback = playback,
                        playbackChannels = playbackData.channels,
                        lastPlayback = playback.toLastPlaybackSnapshot(playbackData.channels),
                        kuhmann = it.kuhmann.copy(
                            source = result.source,
                            message = text(R.string.service_playing_title_period, playbackTitle(item)),
                            activePlaybackResultKey = result.stableKey
                        ),
                        lastMessage = text(R.string.service_playing_title, playbackTitle(item))
                    )
                }
                updatePlaybackSurfaces(updateNotification = true)
            }
            playbackStarted = true
            sendVolumeMessages(_state.value.volumePercent)
            playSequence(prepared, item, generation, playbackData.seekIndex)
            sendPanicMessages()
            delay(250)
            completedNormally = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (skip: TrackSkipRequest) {
            sendPanicMessages()
            completedNormally = true
        } catch (io: IOException) {
            if (isCurrentPlayback(generation)) {
                withContext(Dispatchers.Main) {
                    if (playbackStarted && !ApsNetworkStatus.isLikelyNetworkFailure(io)) {
                        handleConnectionLost(text(R.string.service_midi_connection_lost))
                    } else {
                        val message = if (ApsNetworkStatus.isLikelyNetworkFailure(io)) {
                            ApsNetworkStatus.userMessage(this@NoteCastService, io)
                        } else {
                            text(R.string.service_could_not_play_title, title, unknownError(io))
                        }
                        _state.update {
                            it.copy(
                                playback = PlaybackUiState(mode = PlaybackMode.Error, error = message),
                                playbackChannels = emptyList(),
                                kuhmann = it.kuhmann.copy(message = message, activePlaybackResultKey = null),
                                lastMessage = message
                            )
                        }
                        updatePlaybackSurfaces(updateNotification = true)
                    }
                }
                sendPanicMessages()
            }
        } catch (t: Throwable) {
            if (isCurrentPlayback(generation)) {
                val message = text(R.string.service_could_not_play_title, title, unknownError(t))
                withContext(Dispatchers.Main) {
                    _state.update {
                        it.copy(
                            playback = PlaybackUiState(mode = PlaybackMode.Error, error = message),
                            playbackChannels = emptyList(),
                            kuhmann = it.kuhmann.copy(message = message, activePlaybackResultKey = null),
                            lastMessage = message
                        )
                    }
                    updatePlaybackSurfaces(updateNotification = true)
                }
                sendPanicMessages()
            }
        } finally {
            if (isCurrentPlayback(generation)) sendPanicMessages()
            withContext(Dispatchers.Main) {
                if (!isCurrentPlayback(generation)) return@withContext
                if (completedNormally) {
                    val message = text(R.string.service_external_playback_finished, result.source.displayName)
                    _state.update {
                        it.copy(
                            playback = PlaybackUiState(),
                            playbackChannels = emptyList(),
                            kuhmann = it.kuhmann.copy(message = message, activePlaybackResultKey = null),
                            lastMessage = message
                        )
                    }
                    updatePlaybackSurfaces(updateNotification = true)
                }
                clearPlaybackItemAliases()
                stopForegroundIfNeeded()
                releaseWakeLock()
                playbackJob = null
            }
        }
    }

    private class TrackSkipRequest(val direction: Int) : RuntimeException()

    private fun isCurrentPlayback(generation: Long): Boolean =
        playbackGeneration.get() == generation

    private fun aliasPlaybackItemId(temporaryItemId: String, libraryItemId: String) {
        synchronized(playbackItemAliasesLock) {
            playbackItemAliases[temporaryItemId] = libraryItemId
        }
    }

    private fun clearPlaybackItemAliases() {
        synchronized(playbackItemAliasesLock) {
            playbackItemAliases.clear()
        }
    }

    private fun displayPlaybackItemId(itemId: String): String =
        synchronized(playbackItemAliasesLock) {
            playbackItemAliases[itemId] ?: itemId
        }

    private fun externalMidiSourceForKey(key: String): ExternalMidiSource? =
        _state.value.kuhmann.availableSources.firstOrNull { it.key == key }
            ?: ExternalMidiSource.defaultForKey(key)

    private fun String.externalPreviewResultKey(): String? {
        val externalPrefix = "external-preview-"
        if (startsWith(externalPrefix)) {
            val parts = removePrefix(externalPrefix).split('-', limit = 3)
            val sourceKey = parts.getOrNull(0).orEmpty()
            val id = parts.getOrNull(1)?.toIntOrNull() ?: return null
            val source = externalMidiSourceForKey(sourceKey) ?: return null
            return "${source.key}:$id"
        }
        val legacyKuhmannPrefix = "kuhmann-preview-"
        if (startsWith(legacyKuhmannPrefix)) {
            val idText = removePrefix(legacyKuhmannPrefix).substringBefore('-', missingDelimiterValue = "")
            val id = idText.toIntOrNull() ?: return null
            return "${ExternalMidiSource.Kuhmann.key}:$id"
        }
        return null
    }

    private suspend fun loadPreparedSequence(
        item: MidiLibraryItem,
        settings: AppSettings
    ): PreparedPlaybackData = withContext(Dispatchers.IO) {
        // Providers may not expose reliable size or modification metadata. Read links afresh
        // on each play so edits, lost access, and a located replacement cannot hit a stale cache.
        val currentItem = libraryFilesById[item.id] ?: item
        if (currentItem.sourceUri != null) {
            val parsed = try {
                MidiFileParser.parse(repository.readMidiBytes(currentItem), currentItem.title)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: MidiRepository.LinkedMidiUnavailableException) {
                throw error
            } catch (error: Exception) {
                throw MidiRepository.LinkedMidiUnavailableException(currentItem.id, error)
            }
            withContext(Dispatchers.Main) {
                _state.update { it.copy(unavailableLinkedFileIds = it.unavailableLinkedFileIds - currentItem.id) }
            }
            return@withContext PreparedPlaybackData(
                sequence = prepareSequence(parsed, settings),
                channels = parsed.playbackChannelInfos()
            )
        }
        val file = HardwareTestHooks.playbackFile(item.id) ?: repository.fileFor(item)
        val key = PreparedSequenceCacheKey(
            itemId = item.id,
            storedFileName = item.storedFileName,
            importedAtMs = item.importedAtMs,
            fileLength = file.length(),
            fileModifiedAtMs = file.lastModified(),
            tempoPercent = settings.tempoPercent.coerceIn(50, 150),
            transposeSemitones = settings.transposeSemitones,
            excludeDrumChannelFromTranspose = settings.excludeDrumChannelFromTranspose,
            channelSignature = settings.channelControlsForSong(item.id).cacheSignature(),
            instrumentOverrideSignature = settings.instrumentOverrideSignatureForSong(item.id),
            channelAssignmentSignature = settings.channelAssignmentSignatureForSong(item.id),
            acousticPianoInputChannel = settings.acousticPianoInputChannel.coerceIn(1, 16),
            mergeAllInstrumentsToPianoChannel = settings.mergeAllInstrumentsToPianoChannel,
            foldChannel2IntoPianoChannel = settings.foldChannel2IntoPianoChannel,
            foldPedalsIntoPianoChannel = settings.foldPedalsIntoPianoChannel
        )
        synchronized(sequenceCacheLock) { preparedSequenceCache[key] }?.let { cached ->
            return@withContext cached
        }

        val parsed = MidiFileParser.parse(file.readBytes(), item.title)
        val prepared = prepareSequence(parsed, settings)
        val channels = parsed.playbackChannelInfos()
        val playbackData = PreparedPlaybackData(
            sequence = prepared,
            channels = channels
        )
        synchronized(sequenceCacheLock) {
            preparedSequenceCache[key] = playbackData
        }
        playbackData
    }

    private fun nextTrackIndex(
        currentIndex: Int,
        totalTracks: Int,
        isPlaylist: Boolean,
        settings: AppSettings
    ): Int? {
        if (settings.repeatMode == RepeatMode.One) return currentIndex
        if (settings.playbackAdvanceMode == PlaybackAdvanceMode.StopAfterCurrent) return null
        val next = currentIndex + 1
        if (next < totalTracks) return next
        if (isPlaylist && settings.repeatMode == RepeatMode.Playlist && totalTracks > 0) return 0
        return null
    }

    private fun prepareSequence(
        sequence: MidiFileParser.MidiSequence,
        settings: AppSettings
    ): MidiFileParser.MidiSequence {
        val tempoPercent = settings.tempoPercent.coerceIn(50, 150)
        val adjustedEvents = sequence.events.mapNotNull { event ->
            transformMidiData(event.data, settings)?.let { data ->
                event.copy(
                    timeUs = scaleForTempo(event.timeUs, tempoPercent),
                    data = data
                )
            }
        }
        // Run zero-time resets/initialization before the live program setup that playSequence
        // emits at the first channel event. Keeping setup out of the cached sequence also makes
        // live merge and instrument changes reversible without rebuilding playback.
        val zeroTimeSystemEvents = adjustedEvents.filter { event ->
            event.timeUs == 0L && !event.data.firstStatusIsChannelMessage()
        }
        val remainingEvents = adjustedEvents.filterNot { event ->
            event.timeUs == 0L && !event.data.firstStatusIsChannelMessage()
        }
        return sequence.copy(
            durationUs = scaleForTempo(sequence.durationUs, tempoPercent),
            events = zeroTimeSystemEvents + remainingEvents
        )
    }

    private fun scaleForTempo(timeUs: Long, tempoPercent: Int): Long =
        ((timeUs.coerceAtLeast(0L) * 100L) / tempoPercent.coerceIn(50, 150)).coerceAtLeast(0L)

    private fun ByteArray.firstStatusIsChannelMessage(): Boolean {
        val status = firstOrNull()?.toInt()?.and(0xFF) ?: return false
        return status in 0x80..0xEF
    }

    private fun resetSourceChannelState(songId: String) {
        synchronized(sourceChannelStateLock) {
            sourceChannelStateSongId = songId
            sourcePlaybackState = MidiPlaybackState()
        }
    }

    private fun trackSourceChannelState(songId: String, data: ByteArray) {
        synchronized(sourceChannelStateLock) {
            if (sourceChannelStateSongId != songId) resetSourceChannelState(songId)
            sourcePlaybackState.accept(data)
        }
    }

    private fun primeSourceChannelState(songId: String, state: MidiPlaybackState) {
        synchronized(sourceChannelStateLock) {
            sourceChannelStateSongId = songId
            sourcePlaybackState = state.copy()
        }
    }

    private fun primeSourceNoteLedger(state: MidiPlaybackState) {
        sourceNoteLedger.reset()
        state.channels.forEach { (channel, channelState) ->
            channelState.notes.forEachIndexed { note, count ->
                repeat(count) { sourceNoteLedger.primeSilentNoteOn(channel, note) }
            }
        }
    }

    private fun sourceChannelStateSnapshot(songId: String): Map<Int, MidiPlaybackState.Channel> =
        synchronized(sourceChannelStateLock) {
            if (sourceChannelStateSongId == songId) sourcePlaybackState.copy().channels else emptyMap()
        }

    private fun transformMidiData(data: ByteArray, settings: AppSettings): ByteArray? {
        if (data.isEmpty()) return null
        val status = data[0].toInt() and 0xFF
        if (status !in 0x80..0xEF) return data
        val channelNumber = (status and 0x0F) + 1

        val copy = data.copyOf()
        val messageType = status and 0xF0
        if (
            settings.transposeSemitones != 0 &&
            (messageType == 0x80 || messageType == 0x90) &&
            copy.size > 1 &&
            !(settings.excludeDrumChannelFromTranspose && channelNumber == 10)
        ) {
            copy[1] = (copy[1].toInt() and 0xFF)
                .plus(settings.transposeSemitones)
                .coerceIn(0, 127)
                .toByte()
        }

        return copy
    }

    private fun applyLiveVolume(message: PlaybackMidiMessage): ByteArray? {
        val data = message.data
        if (data.isEmpty()) return null
        val status = data[0].toInt() and 0xFF
        if (status !in 0x80..0xEF) return data
        val encodedChannel = (status and 0x0F) + 1
        val sourceChannel = message.sourceChannel?.takeIf { it in 1..16 } ?: encodedChannel
        val songId = _state.value.playback.currentItemId
        val instrumentOverride = appSettings.effectiveInstrumentOverrideForSong(songId, sourceChannel)
        val controls = appSettings.channelControlsForSong(songId)
        val control = controls.channelControl(sourceChannel)
        val soloActive = controls.any { it.solo }
        val outputChannel = if (message.destinationResolved) {
            encodedChannel
        } else {
            outputChannelForCurrentPlayback(sourceChannel)
        }

        // Routing a source onto a different channel makes it share that channel's live state. Notes
        // merge correctly; pitch bend and RPN do not - see MidiMergePolicy.shouldSuppressMergedExpression.
        // Without this, a folded source's slide bends whichever part is actually playing on the
        // shared channel, and the part that wrote the slide may not have a note on it at all.
        if (outputChannel != sourceChannel && MidiMergePolicy.shouldSuppressMergedExpression(data)) {
            return null
        }

        val messageType = status and 0xF0
        val controller = if (data.size > 1) data[1].toInt() and 0xFF else -1
        val value = if (data.size > 2) data[2].toInt() and 0xFF else -1
        if (appSettings.mergeAllInstrumentsToPianoChannel) {
            val pianoChannel = appSettings.acousticPianoInputChannel.coerceIn(1, 16)
            val canonicalMergeProgram =
                messageType == 0xC0 && encodedChannel == pianoChannel && data.size > 1 &&
                    (data[1].toInt() and 0xFF) == 0
            if (
                !canonicalMergeProgram &&
                MidiMergePolicy.shouldSuppressSourceMessage(data, mergeAllEnabled = true)
            ) {
                return null
            }
            if (canonicalMergeProgram) {
                return data.withMidiChannel(outputChannel)
            }
        }
        if (message.bypassSourceControls) {
            return data.withMidiChannel(outputChannel)
        }
        if (instrumentOverride != null && messageType == 0xB0 && (controller == 0 || controller == 32)) {
            return null
        }
        if (messageType == 0xC0 && data.size > 1 && instrumentOverride != null) {
            val program = data[1].toInt() and 0xFF
            return if (program == instrumentOverride) data.withMidiChannel(outputChannel) else null
        }
        val noteOffMessage = isNoteOffMessage(messageType, value)
        val safetyControllerMessage = isSafetyControllerMessage(messageType, controller, value)
        val programChangeMessage = messageType == 0xC0
        if (control.muted || (soloActive && !control.solo)) {
            return if (noteOffMessage || safetyControllerMessage || programChangeMessage) {
                data.withMidiChannel(outputChannel)
            } else {
                null
            }
        }
        if (messageType != 0x90 && messageType != 0xB0) return data.withMidiChannel(outputChannel)
        val masterPercent = _state.value.volumePercent

        if (appSettings.volumeControlMode == VolumeControlMode.StandardMidiVolume && messageType == 0xB0 && data.size > 2 && controller == 7) {
            val copy = data.copyOf()
            copy[2] = controlChangeVolumeValue(control, soloActive, masterPercent).toByte()
            return copy.withMidiChannel(outputChannel)
        }
        if (
            messageType == 0x90 &&
            data.size > 2 &&
            (data[2].toInt() and 0xFF) > 0
        ) {
            if (appSettings.pedalOutputMode == PedalOutputMode.StandardControllersAndRollNote18 && controller == ROLL_SUSTAIN_NOTE) {
                return data.withMidiChannel(outputChannel)
            }
            val rawVelocity = data[2].toInt() and 0xFF
            val scaled = if (appSettings.volumeControlMode == VolumeControlMode.LegacyVolumeScaling) {
                scaledMidiVelocity(rawVelocity, masterPercent, control.volumePercent)
            } else {
                rawVelocity.coerceIn(1, 127)
            }
            if (scaled <= 0) return null
            val adjusted = scaledMidiVelocityMinimum(scaled)
            val copy = data.copyOf()
            copy[2] = adjusted.toByte()
            return copy.withMidiChannel(outputChannel)
        }
        return data.withMidiChannel(outputChannel)
    }

    private fun outputChannelForCurrentPlayback(
        sourceChannel: Int,
        settings: AppSettings = appSettings,
        songId: String? = _state.value.playback.currentItemId
    ): Int =
        MidiChannelRouter.outputChannel(
            sourceChannel = sourceChannel,
            channelInfo = _state.value.playbackChannels.firstOrNull { it.channel == sourceChannel },
            instrumentOverrideProgram = settings.effectiveInstrumentOverrideForSong(songId, sourceChannel),
            explicitAssignments = settings.channelAssignmentsForSong(songId),
            acousticPianoInputChannel = settings.acousticPianoInputChannel,
            foldChannel2IntoPianoChannel = settings.foldChannel2IntoPianoChannel,
            mergeAllInstrumentsToPianoChannel = settings.mergeAllInstrumentsToPianoChannel
        )

    private fun ByteArray.withMidiChannel(outputChannel: Int): ByteArray {
        if (outputChannel !in 1..16 || isEmpty()) return this
        val status = this[0].toInt() and 0xFF
        if (status !in 0x80..0xEF) return this
        val currentChannel = (status and 0x0F) + 1
        if (currentChannel == outputChannel) return this
        return copyOf().also { copy ->
            copy[0] = ((status and 0xF0) or (outputChannel - 1)).toByte()
        }
    }


    private fun pianoSourceChannels(
        settings: AppSettings,
        songId: String?
    ): List<Int> {
        val channelAssignments = settings.channelAssignmentsForSong(songId)
        return _state.value.playbackChannels
            .filter { channelInfo ->
                MidiChannelRouter.isLikelyPianoSource(
                    sourceChannel = channelInfo.channel,
                    channelInfo = channelInfo,
                    instrumentOverrideProgram = settings.effectiveInstrumentOverrideForSong(songId, channelInfo.channel),
                    explicitAssignments = channelAssignments,
                    acousticPianoInputChannel = settings.acousticPianoInputChannel,
                    mergeAllInstrumentsToPianoChannel = settings.mergeAllInstrumentsToPianoChannel
                )
            }
            .map { channelInfo -> channelInfo.channel }
    }

    private fun pianoOutputChannels(
        settings: AppSettings = appSettings,
        songId: String? = _state.value.playback.currentItemId
    ): List<Int> {
        val routedPianoOutputs = pianoSourceChannels(settings, songId)
            .map { channel -> outputChannelForCurrentPlayback(channel, settings, songId) }
            .filter { channel -> channel in 1..16 }
            .distinct()
            .sorted()
        return if (routedPianoOutputs.isEmpty() && currentPlaybackPedalOnlyChannels.isNotEmpty()) {
            listOf(settings.acousticPianoInputChannel.coerceIn(1, 16))
        } else {
            routedPianoOutputs
        }
    }

    private fun isNoteOffMessage(messageType: Int, value: Int): Boolean =
        messageType == 0x80 || (messageType == 0x90 && value == 0)

    private fun isSafetyControllerMessage(messageType: Int, controller: Int, value: Int): Boolean =
        messageType == 0xB0 && (
                controller == 120 ||
                controller == 121 ||
                controller == 123 ||
                (value == 0 && (controller == 64 || controller == 66 || controller == 67 || controller == 69))
            )

    private fun scheduleAheadNsForEvent(data: ByteArray): Long {
        if (data.isEmpty()) return SCHEDULE_AHEAD_NS
        // A reset changes source/routing state too; process it at its playback time.
        if (MidiSystemReset.fromMessage(data) != null) return 0L
        val status = data[0].toInt() and 0xFF
        return if (status in 0x80..0xEF) 0L else SCHEDULE_AHEAD_NS
    }

    private fun sendPlaybackMidiData(data: ByteArray, timestampNs: Long): Boolean {
        val port = midiInputPort ?: throw IOException("MIDI connection was lost")
        var sent = false
        synchronized(midiSendLock) {
            if (!_state.value.playback.isPaused && pendingPauseCleanups.get() == 0) {
                sendToMidiPort(port, data, timestampNs)
                trackPlaybackNoteState(data)
                sent = true
            }
        }
        return sent
    }

    private fun sendTrackedMidiData(port: MidiInputPort, data: ByteArray, timestampNs: Long) {
        synchronized(midiSendLock) {
            sendToMidiPort(port, data, timestampNs)
            trackPlaybackNoteState(data)
        }
    }

    private fun trackPlaybackNoteState(data: ByteArray) {
        if (MidiSystemReset.fromMessage(data) != null) {
            clearActivePlaybackNotes()
            clearSustainPedalState()
            return
        }
        if (data.size < 3) return
        val status = data[0].toInt() and 0xFF
        if (status !in 0x80..0xEF) return
        val channel = status and 0x0F
        val messageType = status and 0xF0
        val note = data[1].toInt() and 0xFF
        val value = data[2].toInt() and 0xFF
        when {
            messageType == 0x90 && value > 0 && note in 0..127 -> incrementActivePlaybackNote(channel, note)
            (messageType == 0x80 || messageType == 0x90) && note in 0..127 -> decrementActivePlaybackNote(channel, note)
            messageType == 0xB0 && (note == 120 || note == 123) -> clearActivePlaybackChannel(channel)
            messageType == 0xB0 && note == 121 -> {
                updateSustainPedalChannel(channel, pressed = false)
            }
            messageType == 0xB0 && note == 64 -> updateSustainPedalChannel(channel, pressed = value >= PEDAL_BINARY_ON_THRESHOLD)
        }
    }

    private fun updateSustainPedalChannel(channel: Int, pressed: Boolean) {
        if (channel !in 0..15) return
        val nextUiPressed = synchronized(sustainPedalStateLock) {
            val bit = 1 shl channel
            sustainPedalChannelsMask = if (pressed) {
                sustainPedalChannelsMask or bit
            } else {
                sustainPedalChannelsMask and bit.inv()
            }
            val nextPressed = sustainPedalChannelsMask != 0
            if (nextPressed == sustainPedalPressedForUi) {
                null
            } else {
                sustainPedalPressedForUi = nextPressed
                nextPressed
            }
        } ?: return
        mainHandler.post {
            _state.update { state ->
                if (state.playback.sustainPedalPressed == nextUiPressed) {
                    state
                } else {
                    val playback = state.playback.copy(sustainPedalPressed = nextUiPressed)
                    state.copy(
                        playback = playback,
                        lastPlayback = if (playback.isActive) {
                            playback.toLastPlaybackSnapshot(state.playbackChannels)
                        } else {
                            state.lastPlayback
                        }
                    )
                }
            }
        }
    }

    private fun clearSustainPedalState() {
        val changed = synchronized(sustainPedalStateLock) {
            val wasPressed = sustainPedalPressedForUi || sustainPedalChannelsMask != 0
            sustainPedalChannelsMask = 0
            sustainPedalPressedForUi = false
            wasPressed
        }
        if (!changed) return
        mainHandler.post {
            _state.update { state ->
                if (!state.playback.sustainPedalPressed) {
                    state
                } else {
                    val playback = state.playback.copy(sustainPedalPressed = false)
                    state.copy(
                        playback = playback,
                        lastPlayback = if (playback.isActive) {
                            playback.toLastPlaybackSnapshot(state.playbackChannels)
                        } else {
                            state.lastPlayback
                        }
                    )
                }
            }
        }
    }

    private fun incrementActivePlaybackNote(channel: Int, note: Int) {
        if (channel !in 0..15 || note !in 0..127) return
        synchronized(activePlaybackNotesLock) {
            val index = channel * 128 + note
            activePlaybackNotes[index] = (activePlaybackNotes[index] + 1).coerceAtMost(MAX_TRACKED_NOTE_STACK)
            // Keep a defensive release for the largest simultaneous stack, not every
            // retrigger in the song. Cumulative history floods BLE/DIN cleanup queues.
            peakPlaybackNoteStack[index] = maxOf(peakPlaybackNoteStack[index], activePlaybackNotes[index])
            touchedPlaybackNotes[index] = true
        }
    }

    private fun decrementActivePlaybackNote(channel: Int, note: Int) {
        if (channel !in 0..15 || note !in 0..127) return
        synchronized(activePlaybackNotesLock) {
            val index = channel * 128 + note
            activePlaybackNotes[index] = (activePlaybackNotes[index] - 1).coerceAtLeast(0)
        }
    }

    private fun clearActivePlaybackChannel(channel: Int) {
        if (channel !in 0..15) return
        synchronized(activePlaybackNotesLock) {
            val offset = channel * 128
            for (note in 0..127) {
                activePlaybackNotes[offset + note] = 0
                peakPlaybackNoteStack[offset + note] = 0
                touchedPlaybackNotes[offset + note] = false
            }
        }
        updateSustainPedalChannel(channel, pressed = false)
    }

    private fun clearActivePlaybackNotes() {
        synchronized(activePlaybackNotesLock) {
            activePlaybackNotes.fill(0)
            peakPlaybackNoteStack.fill(0)
            touchedPlaybackNotes.fill(false)
        }
        clearSustainPedalState()
    }

    private fun activePlaybackNotesSnapshot(): List<ActiveMidiNote> =
        synchronized(activePlaybackNotesLock) {
            buildList {
                activePlaybackNotes.forEachIndexed { index, count ->
                    val quietCount = maxOf(count, peakPlaybackNoteStack[index])
                    if (quietCount > 0 || touchedPlaybackNotes[index]) {
                        add(
                            ActiveMidiNote(
                                channel = index / 128,
                                note = index % 128,
                                count = quietCount.coerceAtLeast(1)
                            )
                        )
                    }
                }
            }
        }

    private fun clearActivePlaybackNotes(notes: List<ActiveMidiNote>) {
        if (notes.isEmpty()) return
        synchronized(activePlaybackNotesLock) {
            notes.forEach { active ->
                if (active.channel in 0..15 && active.note in 0..127) {
                    val index = active.channel * 128 + active.note
                    activePlaybackNotes[index] = (activePlaybackNotes[index] - active.count.coerceAtLeast(0)).coerceAtLeast(0)
                    peakPlaybackNoteStack[index] = (peakPlaybackNoteStack[index] - active.count.coerceAtLeast(0)).coerceAtLeast(0)
                    if (activePlaybackNotes[index] == 0 && peakPlaybackNoteStack[index] == 0) {
                        touchedPlaybackNotes[index] = false
                    }
                }
            }
        }
    }

    private fun playbackMessagesForEvent(
        data: ByteArray,
        rollSustainNoteState: RollSustainNoteState,
        pedalFanInState: MidiPedalFanInState
    ): List<PlaybackMidiMessage> {
        if (MidiSystemReset.fromMessage(data) != null) {
            // A system reset affects every source, including sources sharing a destination.
            pedalFanInState.clear()
            rollSustainNoteState.clear()
            sourceNoteLedger.reset()
        }
        val sourceChannel = data.midiChannelNumber()
        val status = data.firstOrNull()?.toInt()?.and(0xFF) ?: -1
        val isControllerMessage = status in 0xB0..0xBF && data.size >= 3
        val controller = if (isControllerMessage) data[1].toInt() and 0x7F else -1
        if (sourceChannel == null || (!isPedalController(controller) && controller != 121)) {
            return listOf(
                PlaybackMidiMessage(
                    data = data,
                    sourceChannel = sourceChannel,
                    destinationResolved = false,
                    trackSourceNote = true,
                    bypassSourceControls = false
                )
            )
        }

        val routes = pedalDestinationsBySource()
        val valueMode = currentPedalFanInValueMode()
        val rollNoteEnabled = appSettings.pedalOutputMode == PedalOutputMode.StandardControllersAndRollNote18
        val outputMessages = if (isPedalController(controller)) {
            pedalFanInState.update(
                sourceChannel = sourceChannel,
                controller = controller,
                rawValue = data[2].toInt() and 0x7F,
                destinationsBySource = routes,
                valueMode = valueMode
            )
        } else {
            MidiPedalFanInState.SupportedControllers.flatMap { pedalController ->
                pedalFanInState.update(
                    sourceChannel = sourceChannel,
                    controller = pedalController,
                    rawValue = 0,
                    destinationsBySource = routes,
                    valueMode = valueMode
                )
            }
        }
        val routedPedalMessages = pedalOutputMessages(
            outputMessages = outputMessages,
            sourceChannel = sourceChannel,
            rollSustainNoteState = rollSustainNoteState,
            rollNoteEnabled = rollNoteEnabled
        )
        return if (controller == 121) {
            routedPedalMessages + PlaybackMidiMessage(
                data = data,
                sourceChannel = sourceChannel,
                destinationResolved = false,
                trackSourceNote = true,
                bypassSourceControls = false
            )
        } else {
            routedPedalMessages
        }
    }

    private fun pedalOutputMessages(
        outputMessages: List<MidiPedalFanInState.OutputMessage>,
        sourceChannel: Int,
        rollSustainNoteState: RollSustainNoteState,
        rollNoteEnabled: Boolean
    ): List<PlaybackMidiMessage> =
        outputMessages.flatMap { output ->
            val controllerData = output.toMidiData()
            (listOf(controllerData) + rollSustainNoteState.messagesFor(controllerData, rollNoteEnabled))
                .map { transformed ->
                    PlaybackMidiMessage(
                        data = transformed,
                        sourceChannel = sourceChannel,
                        destinationResolved = true,
                        trackSourceNote = false,
                        bypassSourceControls = true
                    )
                }
        }

    private fun currentPedalFanInValueMode(): MidiPedalFanInState.ValueMode =
        when (appSettings.pedalValueMode) {
            PedalValueMode.Binary -> MidiPedalFanInState.ValueMode.Binary
            PedalValueMode.Continuous -> MidiPedalFanInState.ValueMode.Continuous
        }

    private fun pedalDestinationsBySource(
        settings: AppSettings = appSettings,
        songId: String? = _state.value.playback.currentItemId
    ): Map<Int, List<Int>> {
        val foldedOutputs = if (settings.foldPedalsIntoPianoChannel) {
            pianoOutputChannels(settings, songId)
        } else {
            emptyList()
        }
        val controls = settings.channelControlsForSong(songId).normalizedControls()
        val soloActive = controls.values.any { control -> control.solo }
        val soloedPianoOutputs = if (soloActive && foldedOutputs.isNotEmpty()) {
            pianoSourceChannels(settings, songId)
                .filter { channel -> channel in currentPlaybackNoteChannels }
                .filter { channel -> controls[channel]?.let { !it.muted && it.solo } == true }
                .map { channel -> outputChannelForCurrentPlayback(channel, settings, songId) }
                .filter { channel -> channel in foldedOutputs }
                .distinct()
                .sorted()
        } else {
            emptyList()
        }
        return (1..16)
            .mapNotNull { sourceChannel ->
                val control = controls.getValue(sourceChannel)
                val destinations = when {
                    control.muted -> emptyList()
                    !soloActive || control.solo -> if (foldedOutputs.isNotEmpty()) {
                        foldedOutputs
                    } else {
                        listOf(outputChannelForCurrentPlayback(sourceChannel, settings, songId))
                    }
                    // A separate pedal track accompanies the soloed piano when folding is on.
                    // Keep explicit mute effective and leave note-bearing parts subject to solo.
                    sourceChannel in currentPlaybackPedalOnlyChannels -> soloedPianoOutputs
                    else -> emptyList()
                }
                destinations.takeIf { it.isNotEmpty() }?.let { sourceChannel to it }
            }
            .toMap()
    }

    /**
     * Sends one logical source message while preserving the destination chosen for every note-on.
     * This prevents a delayed note-off from being re-resolved onto a new route after a live change.
     */
    private fun sendSourceAwarePlaybackMessage(
        message: PlaybackMidiMessage,
        timestampNs: Long
    ): Boolean {
        val data = message.data
        val status = data.firstOrNull()?.toInt()?.and(0xFF)
        val sourceChannel = message.sourceChannel?.takeIf { it in 1..16 }
        if (message.trackSourceNote && status != null && sourceChannel != null && data.size >= 3) {
            val messageType = status and 0xF0
            val data1 = data[1].toInt() and 0x7F
            val data2 = data[2].toInt() and 0x7F
            val isNoteOn = messageType == 0x90 && data2 > 0
            val isNoteOff = messageType == 0x80 || (messageType == 0x90 && data2 == 0)

            if (isNoteOn) {
                val routed = applyLiveVolume(message)
                if (routed == null) {
                    sourceNoteLedger.recordNoteOn(sourceChannel, data1, outputChannel = null)
                    return true
                }
                val sent = sendPlaybackMidiData(routed, timestampNs)
                if (sent) {
                    sourceNoteLedger.recordNoteOn(
                        sourceChannel = sourceChannel,
                        note = data1,
                        outputChannel = routed.midiChannelNumber()
                    )
                }
                return sent
            }

            if (isNoteOff) {
                val originalOutput = sourceNoteLedger.consumeNoteOff(sourceChannel, data1) ?: return true
                val resolvedMessage = message.copy(
                    data = data.withMidiChannel(originalOutput),
                    destinationResolved = true
                )
                val routed = applyLiveVolume(resolvedMessage) ?: resolvedMessage.data
                val sent = sendPlaybackMidiData(routed, timestampNs)
                if (!sent) {
                    sourceNoteLedger.restoreConsumedVoice(sourceChannel, data1, originalOutput)
                }
                return sent
            }

            if (messageType == 0xB0 && data1 == 121 && sourcePedalOutputIsShared(sourceChannel)) {
                // Pedal fan-in already translated this source's reset without disturbing peers.
                return true
            }

            if (messageType == 0xB0 && data1 == 120) {
                val outputChannel = outputChannelForCurrentPlayback(sourceChannel)
                val sharedOutput = sourceOutputIsShared(sourceChannel)
                val sent = sendPlaybackMidiData(data.withMidiChannel(outputChannel), timestampNs)
                if (sent) {
                    if (sharedOutput) {
                        // All Sound Off is inherently output-wide once sources share a wire channel.
                        sourceNoteLedger.markOutputVoicesReleased(outputChannel)
                    } else {
                        sourceNoteLedger.releaseAndClearSource(sourceChannel)
                    }
                }
                return sent
            }

            if (messageType == 0xB0 && data1 == 123) {
                val releases = sourceNoteLedger.releaseAndClearSource(sourceChannel)
                if (!sourceOutputIsShared(sourceChannel)) {
                    val routed = applyLiveVolume(message) ?: return true
                    return sendPlaybackMidiData(routed, timestampNs)
                }
                releases.forEachIndexed { groupIndex, group ->
                    repeat(group.count) { voiceIndex ->
                        val noteOff = byteArrayOf(
                            (0x80 or (group.outputChannel - 1)).toByte(),
                            group.note.toByte(),
                            0
                        )
                        if (!sendPlaybackMidiData(noteOff, timestampNs)) {
                            sourceNoteLedger.restoreConsumedVoice(sourceChannel, group.note, group.outputChannel)
                            repeat(group.count - voiceIndex - 1) {
                                sourceNoteLedger.restoreConsumedVoice(sourceChannel, group.note, group.outputChannel)
                            }
                            releases.drop(groupIndex + 1).forEach { remaining ->
                                repeat(remaining.count) {
                                    sourceNoteLedger.restoreConsumedVoice(
                                        sourceChannel,
                                        remaining.note,
                                        remaining.outputChannel
                                    )
                                }
                            }
                            return false
                        }
                    }
                }
                return true
            }
        }

        val routed = applyLiveVolume(message) ?: return true
        return sendPlaybackMidiData(routed, timestampNs)
    }

    private fun sourceOutputIsShared(
        sourceChannel: Int,
        settings: AppSettings = appSettings,
        songId: String? = _state.value.playback.currentItemId
    ): Boolean {
        if (settings.mergeAllInstrumentsToPianoChannel) return true
        val target = outputChannelForCurrentPlayback(sourceChannel, settings, songId)
        return _state.value.playbackChannels
            .map { channelInfo -> channelInfo.channel }
            .filter { channel -> channel in 1..16 }
            .distinct()
            .count { channel -> outputChannelForCurrentPlayback(channel, settings, songId) == target } > 1
    }

    private fun sourcePedalOutputIsShared(
        sourceChannel: Int,
        settings: AppSettings = appSettings,
        songId: String? = _state.value.playback.currentItemId
    ): Boolean {
        if (settings.mergeAllInstrumentsToPianoChannel) return true
        val relevantSources = (
            _state.value.playbackChannels.map { channelInfo -> channelInfo.channel } +
                currentPlaybackPedalOnlyChannels +
                sourceChannel
            )
            .filter { channel -> channel in 1..16 }
            .distinct()
        val foldedOutputs = if (settings.foldPedalsIntoPianoChannel) {
            pianoOutputChannels(settings, songId)
        } else {
            emptyList()
        }
        fun destinationsFor(channel: Int): List<Int> =
            if (foldedOutputs.isNotEmpty()) {
                foldedOutputs
            } else {
                listOf(outputChannelForCurrentPlayback(channel, settings, songId))
            }
        val sourceDestinations = destinationsFor(sourceChannel)
        return sourceDestinations.any { destination ->
            relevantSources.count { channel -> destination in destinationsFor(channel) } > 1
        }
    }

    private fun primePedalFanInState(state: MidiPlaybackState, pedalFanInState: MidiPedalFanInState) {
        pedalFanInState.clear()
        state.channels.forEach { (channel, channelState) ->
            MidiPedalFanInState.SupportedControllers.forEach { controller ->
                pedalFanInState.prime(channel, controller, channelState.controllers[controller])
            }
        }
    }

    private fun currentPedalStateMessages(
        rollSustainNoteState: RollSustainNoteState,
        pedalFanInState: MidiPedalFanInState
    ): List<PlaybackMidiMessage> {
        val rollNoteEnabled = appSettings.pedalOutputMode == PedalOutputMode.StandardControllersAndRollNote18
        rollSustainNoteState.clear()
        return pedalOutputMessages(
            outputMessages = pedalFanInState.forcedCurrentStateMessages(
                destinationsBySource = pedalDestinationsBySource(),
                valueMode = currentPedalFanInValueMode()
            ),
            sourceChannel = appSettings.acousticPianoInputChannel.coerceIn(1, 16),
            rollSustainNoteState = rollSustainNoteState,
            rollNoteEnabled = rollNoteEnabled
        )
    }

    private fun ByteArray.isPedalControllerMessage(): Boolean {
        if (size < 3) return false
        val status = this[0].toInt() and 0xFF
        val messageType = status and 0xF0
        val controller = this[1].toInt() and 0xFF
        return messageType == 0xB0 && isPedalController(controller)
    }

    private fun ByteArray.isSustainControllerMessage(): Boolean {
        if (size < 3) return false
        val status = this[0].toInt() and 0xFF
        val messageType = status and 0xF0
        val controller = this[1].toInt() and 0xFF
        return messageType == 0xB0 && controller == 64
    }

    private fun ByteArray.midiChannelNumber(): Int? {
        val status = firstOrNull()?.toInt()?.and(0xFF) ?: return null
        return if (status in 0x80..0xEF) (status and 0x0F) + 1 else null
    }

    private fun isPedalController(controller: Int): Boolean =
        controller == 64 || controller == 66 || controller == 67 || controller == 69

    private suspend fun playSequence(
        sequence: MidiFileParser.MidiSequence,
        item: MidiLibraryItem,
        generation: Long,
        seekIndex: MidiSeekIndex
    ) {
        val clock = MidiPlaybackClock(sequence.durationUs, System.nanoTime(), START_DELAY_NS)
        var lastProgressPostNs = 0L
        var eventIndex = 0
        val rollSustainNoteState = RollSustainNoteState()
        val pedalFanInState = MidiPedalFanInState()
        var handledSustainPedalRestoreRequest = sustainPedalRestoreRequests.get()
        var handledRoutingRevision = routingRevision.get()
        var sentInitialProgramSetup = false
        var restoreControllersAfterReset = false
        resetSourceChannelState(item.id)
        sourceNoteLedger.reset()
        currentPlaybackPedalOnlyChannels = sequence.pedalAnalysis.pedalOnlyChannels
        currentPlaybackNoteChannels = sequence.pedalAnalysis.noteEventCountsByChannel.keys

        fun sendCurrentPedalState() {
            currentPedalStateMessages(rollSustainNoteState, pedalFanInState).forEach { message ->
                sendSourceAwarePlaybackMessage(message, System.nanoTime())
            }
        }

        fun sendCurrentControllerState() {
            val messages = synchronized(sourceChannelStateLock) {
                sourcePlaybackState.controllerMessages(seekIndex.sourceChannels, seekIndex.controllersByChannel)
            }
            messages.forEach { data ->
                sendSourceAwarePlaybackMessage(
                    PlaybackMidiMessage(data, data.midiChannelNumber(), false, false, false),
                    System.nanoTime()
                )
            }
        }

        fun restoreSustainPedalAfterResumeIfRequested() {
            val request = sustainPedalRestoreRequests.get()
            if (request == handledSustainPedalRestoreRequest) return
            handledSustainPedalRestoreRequest = request
            sendCurrentProgramSetupForSong(item.id)
            sendCurrentControllerState()
            sendCurrentPedalState()
        }

        fun refreshRoutingIfNeeded() {
            val revision = routingRevision.get()
            if (revision == handledRoutingRevision) return
            handledRoutingRevision = revision
            rollSustainNoteState.clear()
            val state = synchronized(sourceChannelStateLock) { sourcePlaybackState.copy() }
            primePedalFanInState(state, pedalFanInState)
            sendCurrentProgramSetupForSong(item.id)
            if (!_state.value.playback.isPaused) {
                sendCurrentControllerState()
                sendCurrentPedalState()
                // A simultaneous Resume request is satisfied by this same forced restore.
                handledSustainPedalRestoreRequest = sustainPedalRestoreRequests.get()
            }
        }

        suspend fun applySeek(progressUs: Long) {
            val cleanProgressUs = progressUs.coerceIn(0L, sequence.durationUs)
            sendPanicMessages()
            rollSustainNoteState.clear()
            val position = seekIndex.positionAt(cleanProgressUs)
            primePedalFanInState(position.state, pedalFanInState)
            primeSourceChannelState(item.id, position.state)
            primeSourceNoteLedger(position.state)
            sendCurrentProgramSetupForSong(item.id)
            sentInitialProgramSetup = cleanProgressUs > 0L
            restoreControllersAfterReset = false
            eventIndex = position.eventIndex
            clock.seek(cleanProgressUs, System.nanoTime())
            lastProgressPostNs = 0L
            updatePlaybackProgressFromPlaybackThread(
                generation = generation,
                itemId = item.id,
                progressUs = cleanProgressUs,
                durationUs = sequence.durationUs,
                updateNotification = true
            )
            if (!_state.value.playback.isPaused) {
                sendCurrentControllerState()
                sendCurrentPedalState()
                handledSustainPedalRestoreRequest = sustainPedalRestoreRequests.get()
            }
        }

        while (true) {
            coroutineContext.ensureActive()
            consumeSkipRequest()?.let { throw TrackSkipRequest(it) }
            consumeSeekRequest(sequence.durationUs)?.let { applySeek(it) }
            val playbackPaused = _state.value.playback.isPaused
            if (playbackPaused || pendingPauseCleanups.get() > 0) {
                clock.pause(System.nanoTime())
                if (playbackPaused) refreshRoutingIfNeeded()
                rollSustainNoteState.clear()
                delay(40)
                continue
            }
            val nowNs = System.nanoTime()
            clock.resume(nowNs)
            val elapsedUs = clock.progressUs(nowNs)
            refreshRoutingIfNeeded()
            restoreSustainPedalAfterResumeIfRequested()
            if (nowNs - lastProgressPostNs > PROGRESS_POST_INTERVAL_NS) {
                lastProgressPostNs = nowNs
                updatePlaybackProgressFromPlaybackThread(
                    generation, item.id, elapsedUs, sequence.durationUs, updateNotification = false
                )
            }

            val event = sequence.events.getOrNull(eventIndex)
            // End-of-track silence uses the same clock, pause, seek and cancellation path as notes.
            val targetNs = clock.targetNs(event?.timeUs ?: sequence.durationUs)
            val scheduleAheadNs = event?.let { scheduleAheadNsForEvent(it.data) } ?: 0L
            val sleepNs = clock.remainingNs(event?.timeUs, System.nanoTime(), scheduleAheadNs)
            if (sleepNs > 0L) {
                delay(min(20L, (sleepNs / 1_000_000L).coerceAtLeast(1L)))
                continue
            }
            if (event == null) break
            if (_state.value.playback.isPaused || pendingPauseCleanups.get() > 0) continue
            trackSourceChannelState(item.id, event.data)
            if (!sentInitialProgramSetup && event.data.firstStatusIsChannelMessage()) {
                sendCurrentProgramSetupForSong(item.id)
                if (restoreControllersAfterReset) {
                    sendCurrentControllerState()
                    restoreControllersAfterReset = false
                }
                sentInitialProgramSetup = true
            }
            var sendInterrupted = false
            for (message in playbackMessagesForEvent(event.data, rollSustainNoteState, pedalFanInState)) {
                val sendTimestampNs = if (scheduleAheadNsForEvent(message.data) == 0L) System.nanoTime() else targetNs
                if (!sendSourceAwarePlaybackMessage(message, sendTimestampNs)) {
                    sendInterrupted = true
                    break
                }
            }
            if (!sendInterrupted) {
                if (MidiSystemReset.fromMessage(event.data) != null) {
                    // Reapply the user's routing and instrument setup after the device reset.
                    sentInitialProgramSetup = false
                    // Restore app volume too, preserving any reset-to-channel delay in the file.
                    restoreControllersAfterReset = true
                }
                eventIndex++
            }
        }
    }

    private fun updatePlaybackProgressFromPlaybackThread(
        generation: Long,
        itemId: String,
        progressUs: Long,
        durationUs: Long,
        updateNotification: Boolean
    ) {
        if (!isCurrentPlayback(generation)) return
        val displayItemId = displayPlaybackItemId(itemId)
        _state.update { state ->
            if (!isCurrentPlayback(generation)) {
                state
            } else {
                val playback = state.playback.copy(
                    progressUs = progressUs.coerceIn(0L, durationUs.coerceAtLeast(0L)),
                    durationUs = durationUs,
                    currentItemId = displayItemId
                )
                state.copy(
                    playback = playback,
                    lastPlayback = playback.toLastPlaybackSnapshot(state.playbackChannels)
                )
            }
        }
        postPlaybackSurfaceUpdate(updateNotification)
    }

    private fun PlaybackUiState.toLastPlaybackSnapshot(channels: List<PlaybackChannelInfo>): LastPlaybackSnapshot =
        LastPlaybackSnapshot(
            mode = mode,
            title = currentTitle,
            itemId = currentItemId,
            playlistName = playlistName,
            playlistId = playlistId,
            currentTrackNumber = currentTrackNumber,
            totalTracks = totalTracks,
            progressUs = progressUs,
            durationUs = durationUs,
            sustainPedalPressed = sustainPedalPressed,
            channels = channels
        )

    private fun postPlaybackSurfaceUpdate(updateNotification: Boolean) {
        if (updateNotification) {
            mainHandler.post { updatePlaybackSurfaces(updateNotification = true) }
            return
        }
        if (!playbackSurfaceUpdatePending.compareAndSet(false, true)) return
        mainHandler.post {
            playbackSurfaceUpdatePending.set(false)
            updatePlaybackSurfaces(updateNotification = false)
        }
    }

    private fun stopPlaybackIfUsing(itemId: String) {
        if (_state.value.playback.currentItemId == itemId && _state.value.playback.isActive) stopPlayback(userRequested = true)
    }

    private data class KuhmannSearchNetworkKey(
        val source: ExternalMidiSource,
        val query: String,
        val format: Int?,
        val channel: Int?,
        val requestLimit: Int
    )

    private data class KuhmannRawSearchResponse(val count: Int, val results: List<KuhmannMidiResult>)

    private data class KuhmannSearchResponse(val count: Int, val results: List<KuhmannMidiResult>)

    private fun fetchKuhmannSearchResults(source: ExternalMidiSource, query: String, format: Int?, pianoOnly: Boolean, channel: Int?, limit: Int): KuhmannSearchResponse {
        val requestLimit = KUHMANN_SEARCH_MAX_LIMIT
        val cacheKey = KuhmannSearchNetworkKey(
            source = source,
            query = query.trim(),
            format = format,
            channel = channel,
            requestLimit = requestLimit
        )
        val raw = synchronized(kuhmannSearchCacheLock) { kuhmannSearchCache[cacheKey] }
            ?: fetchKuhmannRawSearchResults(cacheKey).also { response ->
                synchronized(kuhmannSearchCacheLock) {
                    kuhmannSearchCache[cacheKey] = response
                }
            }
        return filterKuhmannSearchResults(raw, pianoOnly, limit)
    }

    private fun fetchKuhmannRawSearchResults(cacheKey: KuhmannSearchNetworkKey): KuhmannRawSearchResponse {
        val params = buildList {
            if (cacheKey.query.isNotBlank()) add("q=${cacheKey.query.urlEncoded()}")
            if (cacheKey.source.supportsFormatFilter && cacheKey.format != null) add("format=${cacheKey.format}")
            if (cacheKey.source.supportsChannelFilter && cacheKey.channel != null) add("channel=${cacheKey.channel}")
            add("limit=${cacheKey.requestLimit}")
        }
        val response = httpGetText(URL(cacheKey.source.searchUrl.withQueryParams(params)))
        val root = JSONObject(response)
        if (!root.optBoolean("ok", false)) {
            throw IOException(root.optString("error", "Search request was not accepted."))
        }
        val resultsArray = root.optJSONArray("results")
        val results = buildList {
            if (resultsArray == null) return@buildList
            for (index in 0 until resultsArray.length()) {
                val obj = resultsArray.optJSONObject(index) ?: continue
                val id = obj.optInt("id", -1)
                val url = obj.optString("url")
                val title = obj.optString("title", obj.optString("filename", "External ${cacheKey.source.displayName} MIDI file"))
                if (id < 0 || url.isBlank()) continue
                val channelsArray = obj.optJSONArray("channels")
                val channels = buildList {
                    if (channelsArray != null) {
                        for (channelIndex in 0 until channelsArray.length()) {
                            val value = channelsArray.optInt(channelIndex, -1)
                            if (value in 1..16) add(value)
                        }
                    }
                }
                val noteChannels = obj.optChannelList(
                    "note_channels",
                    "note_event_channels",
                    "note_channels_by_event",
                    "note_event_counts_by_channel"
                )
                val pedalOnlyChannels = obj.optChannelList(
                    "pedal_only_channels",
                    "pedal_controller_only_channels",
                    "controller_only_pedal_channels"
                )
                add(
                    KuhmannMidiResult(
                        source = cacheKey.source,
                        id = id,
                        title = title,
                        folder = obj.optString("folder"),
                        filename = obj.optString("filename", "$title.mid"),
                        url = url,
                        midiType = obj.optString("midi_type"),
                        midiFormat = if (obj.has("midi_format") && !obj.isNull("midi_format")) obj.optInt("midi_format") else null,
                        channelCount = obj.optInt("channel_count", channels.size),
                        channels = channels,
                        noteChannels = noteChannels,
                        pedalOnlyChannels = pedalOnlyChannels,
                        fileSize = obj.optLong("file_size", 0L),
                        sha256 = obj.optString("sha256"),
                        sourceName = obj.optString("source", cacheKey.source.displayName),
                        composer = obj.optString("composer"),
                        instrument = obj.optString("instrument"),
                        style = obj.optString("style"),
                        opus = obj.optString("opus"),
                        license = obj.optString("license"),
                        licenseUrl = obj.optString("license_url"),
                        maintainer = obj.optString("maintainer"),
                        sourceUrl = obj.optString("source_url"),
                        ftpUrl = obj.optString("ftp_url")
                    )
                )
            }
        }
        return KuhmannRawSearchResponse(
            count = root.optInt("count", results.size),
            results = results.map { result -> result.withDownloadedChannelAnalysisIfNeeded() }
        )
    }

    private fun JSONObject.optChannelList(vararg names: String): List<Int> {
        names.forEach { name ->
            optJSONArray(name)?.let { array ->
                return buildList {
                    for (index in 0 until array.length()) {
                        val value = array.optInt(index, -1)
                        if (value in 1..16) add(value)
                    }
                }.distinct().sorted()
            }
            optJSONObject(name)?.let { obj ->
                return buildList {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val channel = key.toIntOrNull()
                        val count = obj.optInt(key, 0)
                        if (channel != null && channel in 1..16 && count > 0) add(channel)
                    }
                }.distinct().sorted()
            }
        }
        return emptyList()
    }

    private fun KuhmannMidiResult.withDownloadedChannelAnalysisIfNeeded(): KuhmannMidiResult {
        if (!needsDownloadedChannelAnalysis()) return this
        return runCatching {
            val parsed = MidiFileParser.parse(downloadExternalMidiBytes(this), filename)
            copy(
                noteChannels = parsed.pedalAnalysis.noteEventCountsByChannel.keys.sorted(),
                pedalOnlyChannels = parsed.pedalAnalysis.pedalOnlyChannels.sorted()
            )
        }.getOrElse {
            this
        }
    }

    private fun KuhmannMidiResult.needsDownloadedChannelAnalysis(): Boolean {
        if (noteChannels.isNotEmpty() || pedalOnlyChannels.isNotEmpty()) return false
        if (hasKnownNonPianoInstrumentation()) return false
        val cleanChannels = channels.cleanMidiChannels()
        if (cleanChannels.isEmpty() || 3 !in cleanChannels) return false
        if (cleanChannels.any { it !in 1..3 }) return false
        return channelCount <= 3 || channelCount == cleanChannels.size
    }

    private fun cachedKuhmannSearchResults(source: ExternalMidiSource, query: String, format: Int?, pianoOnly: Boolean, channel: Int?, limit: Int): KuhmannSearchResponse? {
        val cacheKey = KuhmannSearchNetworkKey(
            source = source,
            query = query.trim(),
            format = format,
            channel = channel,
            requestLimit = KUHMANN_SEARCH_MAX_LIMIT
        )
        val raw = synchronized(kuhmannSearchCacheLock) { kuhmannSearchCache[cacheKey] } ?: return null
        return filterKuhmannSearchResults(raw, pianoOnly, limit)
    }

    private fun filterKuhmannSearchResults(raw: KuhmannRawSearchResponse, pianoOnly: Boolean, limit: Int): KuhmannSearchResponse {
        val filteredResults = if (pianoOnly) {
            raw.results.filter { it.isPianoOnlyCandidate() }
        } else {
            raw.results.filter { it.isEnsembleCandidate() }
        }
        return KuhmannSearchResponse(
            count = filteredResults.size,
            results = filteredResults.take(limit.coerceIn(1, KUHMANN_SEARCH_MAX_LIMIT))
        )
    }

    private fun KuhmannSearchResponse.kuhmannSearchMessage(source: ExternalMidiSource): String {
        val suffix = source.localizedFoundMessageSuffix()
            .takeIf { it.isNotBlank() }
            ?.let { " $it" }
            .orEmpty()
        val resultLabel = source.localizedResultLabel()
        return if (results.isEmpty()) {
            text(R.string.external_no_results, resultLabel)
        } else {
            text(R.string.external_results_found, results.size, count, resultLabel, suffix)
        }
    }

    private fun KuhmannMidiResult.isPianoOnlyCandidate(): Boolean {
        if (hasKnownNonPianoInstrumentation()) return false
        val cleanChannels = channels.cleanMidiChannels()
        val cleanNoteChannels = noteChannels.cleanMidiChannels()
        val cleanPedalOnlyChannels = pedalOnlyChannels.cleanMidiChannels()
        if (cleanNoteChannels.isNotEmpty()) {
            if (cleanNoteChannels.any { it !in 1..2 }) return false
            val nonNoteChannels = cleanChannels.filterNot { it in cleanNoteChannels }
            return nonNoteChannels.all { channel ->
                channel in 1..2 || (channel == 3 && channel in cleanPedalOnlyChannels)
            }
        }
        if (cleanChannels.isEmpty()) return false
        if (cleanPedalOnlyChannels.any { it !in 1..3 }) return false
        val musicalChannels = cleanChannels.filterNot { it in cleanPedalOnlyChannels }
        return musicalChannels.isNotEmpty() && musicalChannels.all { it in 1..2 }
    }

    private fun KuhmannMidiResult.isEnsembleCandidate(): Boolean {
        return !isPianoOnlyCandidate()
    }

    private fun KuhmannMidiResult.hasKnownNonPianoInstrumentation(): Boolean {
        if (!source.useInstrumentPianoFilter || instrument.isBlank()) return false
        return instrument
            .split(',', '/', ';', '&')
            .flatMap { segment -> segment.split(Regex("\\band\\b", RegexOption.IGNORE_CASE)) }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .any { segment -> !segment.isLikelyKeyboardPianoLabel() }
    }

    private fun String.isLikelyKeyboardPianoLabel(): Boolean {
        val clean = lowercase()
        return "piano" in clean || "harpsichord" in clean || "clavier" in clean
    }

    private fun List<Int>.cleanMidiChannels(): List<Int> =
        filter { it in 1..16 }.distinct().sorted()

    private fun KuhmannMidiResult.externalImportNote(): String {
        val details = if (source.isKuhmann) {
            listOf(folder)
        } else {
            listOfNotNull(
                folder.takeIf { it.isNotBlank() },
                composer.takeIf { it.isNotBlank() }?.let { "Composer: $it" },
                instrument.takeIf { it.isNotBlank() }?.let { "Instrument: $it" },
                style.takeIf { it.isNotBlank() }?.let { "Style: $it" },
                opus.takeIf { it.isNotBlank() }?.let { "Opus: $it" },
                license.takeIf { it.isNotBlank() }?.let { "License: $it" },
                sourceUrl.takeIf { it.isNotBlank() }?.let { "Source: $it" }
            )
        }.filter { it.isNotBlank() }
        return buildString {
            append("External ${source.displayName} MIDI")
            if (details.isNotEmpty()) append(": ").append(details.joinToString(" | "))
        }
    }

    private fun downloadExternalMidiBytes(result: KuhmannMidiResult): ByteArray {
        val url = URL(result.url)
        if (url.protocol != "https" || !result.source.allowsDownloadHost(url.host)) {
            throw IOException("Unexpected download host.")
        }
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "audio/midi, audio/x-midi, application/octet-stream")
            setRequestProperty("User-Agent", "APS NoteCast/${result.source.key}/${_state.value.kuhmann.query.ifBlank { result.source.key }}")
        }
        return try {
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("HTTP $status")
            val contentLength = connection.contentLengthLong
            if (contentLength > KUHMANN_MAX_DOWNLOAD_BYTES) throw IOException("File is too large.")
            val bytes = connection.inputStream.use { it.readLimitedBytes(KUHMANN_MAX_DOWNLOAD_BYTES) }
            if (bytes.size < 4 || bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) != "MThd") {
                throw IOException("Downloaded file is not a MIDI file.")
            }
            val expectedSha = result.sha256.trim().lowercase()
            if (expectedSha.isNotBlank() && bytes.sha256Hex() != expectedSha) {
                throw IOException("Checksum did not match.")
            }
            bytes
        } finally {
            connection.disconnect()
        }
    }

    private fun httpGetText(url: URL): String {
        val connection = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "APS NoteCast")
        }
        return try {
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("HTTP $status")
            connection.inputStream.use { input ->
                input.readLimitedBytes(KUHMANN_MAX_DOWNLOAD_BYTES).toString(Charsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun InputStream.readLimitedBytes(maxBytes: Int): ByteArray {
        val buffer = ByteArray(8 * 1024)
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            if (out.size() + read > maxBytes) throw IOException("Response is too large.")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun ByteArray.sha256Hex(): String =
        MessageDigest.getInstance("SHA-256")
            .digest(this)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun ExternalMidiSource.allowsDownloadHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase(Locale.US)
        val allowedHosts = allowedDownloadHosts.ifEmpty {
            listOfNotNull(runCatching { URL(searchUrl).host.lowercase(Locale.US) }.getOrNull())
        }
        return allowedHosts.any { allowed ->
            val normalized = allowed.trim().removePrefix("*.").lowercase(Locale.US)
            normalized.isNotBlank() && (host == normalized || host.endsWith(".$normalized"))
        }
    }

    private fun String.withQueryParams(params: List<String>): String {
        if (params.isEmpty()) return this
        val separator = when {
            endsWith("?") || endsWith("&") -> ""
            contains("?") -> "&"
            else -> "?"
        }
        return "$this$separator${params.joinToString("&")}"
    }

    private fun String.urlEncoded(): String = URLEncoder.encode(this, Charsets.UTF_8.name())

    private fun prepareLibrarySnapshot(snapshot: LibrarySnapshot): PreparedLibrarySnapshot {
        if (preparedFilesSource !== snapshot.files || preparedLinkedFilesSource !== snapshot.linkedFiles) {
            if (preparedFilesSource !== snapshot.files) {
                preparedFiles = snapshot.files.sortedByDescending { file -> file.importedAtMs }
            }
            preparedFilesSource = snapshot.files
            preparedLinkedFilesSource = snapshot.linkedFiles
            preparedFilesById = (snapshot.files + snapshot.linkedFiles).associateBy { file -> file.id }
        }
        if (preparedPlaylistsSource !== snapshot.playlists) {
            preparedPlaylistsSource = snapshot.playlists
            preparedPlaylists = snapshot.playlists.sortedBy { playlist -> playlist.createdAtMs }
            preparedPlaylistsById = snapshot.playlists.associateBy { playlist -> playlist.id }
        }
        val readableUris = contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }.mapTo(HashSet()) { it.uri.toString() }
        val unavailableLinkedIds = snapshot.linkedFiles.filter { it.sourceUri !in readableUris }
            .mapTo(HashSet()) { it.id }
        return PreparedLibrarySnapshot(
            publicationId = ++nextLibraryPublicationId,
            files = preparedFiles,
            linkedFiles = snapshot.linkedFiles,
            unavailableLinkedFileIds = unavailableLinkedIds,
            playlists = preparedPlaylists,
            filesById = preparedFilesById,
            playlistsById = preparedPlaylistsById
        )
    }

    private fun publishLibrary(prepared: PreparedLibrarySnapshot, message: String) {
        if (prepared.publicationId < publishedLibraryPublicationId) return
        publishedLibraryPublicationId = prepared.publicationId
        AppEventLog.append(message)
        libraryFilesById = prepared.filesById
        libraryPlaylistsById = prepared.playlistsById
        _state.update {
            it.copy(
                files = prepared.files,
                linkedFiles = prepared.linkedFiles,
                unavailableLinkedFileIds = prepared.unavailableLinkedFileIds +
                    it.unavailableLinkedFileIds.filter { id -> prepared.filesById[id]?.sourceUri != null },
                playlists = prepared.playlists,
                libraryError = null,
                lastMessage = message
            )
        }
        refreshPlaybackTitles()
    }

    fun retryLibraryLoad() {
        reloadLibrary(text(R.string.service_ready), ensureDemos = true)
    }

    private fun reloadLibrary(
        message: String = _state.value.lastMessage,
        ensureDemos: Boolean = false
    ) {
        serviceScope.launch(libraryDispatcher) {
            try {
                if (ensureDemos) repository.cleanupStagedMidiImports()
                val snapshot = if (ensureDemos) repository.ensureDemoMidi() else repository.load()
                val prepared = prepareLibrarySnapshot(snapshot)
                withContext(Dispatchers.Main) { publishLibrary(prepared, message) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                logEvent("Library load failed: ${unknownError(t)}")
                withContext(Dispatchers.Main) {
                    _state.update { it.copy(libraryError = unknownError(t)) }
                    postMessage(unknownError(t))
                }
            }
        }
    }

    private fun launchLibraryMutation(
        message: String,
        mutation: () -> LibrarySnapshot
    ) {
        // The single-thread dispatcher preserves user action order, including rapid move/remove taps.
        serviceScope.launch(libraryDispatcher) {
            try {
                val prepared = prepareLibrarySnapshot(mutation())
                withContext(Dispatchers.Main) { publishLibrary(prepared, message) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                logEvent("Library update failed: ${unknownError(t)}")
                withContext(Dispatchers.Main) { postMessage(unknownError(t)) }
            }
        }
    }

    private fun postMessage(message: String) {
        AppEventLog.append(message)
        _state.update { it.copy(lastMessage = message) }
    }

    private fun updateConnectionMessage(message: String) {
        AppEventLog.append(message)
        _state.update {
            it.copy(
                connection = it.connection.copy(
                    message = message,
                    rememberedDeviceName = rememberedDeviceName(),
                    rememberedDeviceAddress = rememberedDeviceAddress(),
                    autoReconnectSuppressed = manualDisconnectSuppressed()
                ),
                lastMessage = message
            )
        }
    }

    private fun logEvent(message: String) {
        AppEventLog.append(message)
        Log.i(LOG_TAG, message)
    }

    private fun registerBluetoothStateReceiver() {
        if (bluetoothStateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_PAIRING_REQUEST)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(bluetoothStateReceiver, filter)
        }
        bluetoothStateReceiverRegistered = true
    }

    private fun unregisterBluetoothStateReceiver() {
        if (!bluetoothStateReceiverRegistered) return
        runCatching { unregisterReceiver(bluetoothStateReceiver) }
        bluetoothStateReceiverRegistered = false
    }

    @SuppressLint("MissingPermission")
    private fun refreshBondedBluetoothDevices() {
        if (!hasConnectPermission()) return
        val adapter = bluetoothManager.adapter ?: return
        runCatching {
            adapter.bondedDevices
                .filter { device -> deviceHasBleMidiUuid(device) || nameLooksLikeMidi(safeDeviceName(device)) }
                .forEach { device ->
                    val address = runCatching { device.address }.getOrNull() ?: return@forEach
                    if (isDeviceHidden(address)) return@forEach
                    devicesByAddress[address] = device
                    if (!bleScanItemsByAddress.containsKey(address)) {
                        val rawName = safeDeviceName(device)
                        val standardBleMidi = deviceHasBleMidiUuid(device)
                        val recentlySeen = isRecentlyScannedBleDevice(address)
                        val connectable = isDirectBluetoothMidiConnectionAvailable(address)
                        bleScanItemsByAddress[address] = BleMidiDeviceItem(
                            name = displayNameForAddress(address, rawName, isMidi = true),
                            address = address,
                            rssi = null,
                            likelyMidi = true,
                            standardBleMidi = standardBleMidi,
                            connectable = connectable,
                            added = isKnownDeviceAddress(address),
                            source = "Paired Bluetooth",
                            detail = if (recentlySeen) "$address - seen in latest scan" else "$address - paired"
                        )
                    }
                }
        }
        _state.update { it.copy(bleDevices = mergedDeviceList()) }
    }

    private fun refreshAndroidMidiDevices() {
        val devices = midiManager.devices
            .filter { info ->
                info.ports.any { it.type == MidiDeviceInfo.PortInfo.TYPE_INPUT } &&
                    isDisplayableAndroidMidiDevice(info) &&
                    !isDeviceHidden(midiConnectionId(info))
            }
        midiDevicesByConnectionId.clear()
        devices.forEach { info -> midiDevicesByConnectionId[midiConnectionId(info)] = info }
        _state.update { it.copy(bleDevices = mergedDeviceList()) }
    }

    private fun isDisplayableAndroidMidiDevice(info: MidiDeviceInfo): Boolean =
        when (info.type) {
            MidiDeviceInfo.TYPE_BLUETOOTH,
            MidiDeviceInfo.TYPE_USB -> true
            MidiDeviceInfo.TYPE_VIRTUAL -> nameLooksLikeMidi(midiDeviceName(info))
            else -> nameLooksLikeMidi(midiDeviceName(info))
        }

    private fun midiConnectionId(info: MidiDeviceInfo): String {
        val bluetoothAddress = midiBluetoothDevice(info)?.let { device ->
            runCatching { device.address }.getOrNull()
        }
        return if (info.type == MidiDeviceInfo.TYPE_BLUETOOTH && !bluetoothAddress.isNullOrBlank()) {
            androidBluetoothMidiConnectionId(bluetoothAddress)
        } else {
            "midi:${info.id}"
        }
    }

    private fun androidBluetoothMidiConnectionId(bluetoothAddress: String): String = "midi-bt:$bluetoothAddress"

    private fun isAndroidMidiConnectionId(address: String?): Boolean =
        address?.startsWith("midi:") == true || address?.startsWith("midi-bt:") == true

    private fun bluetoothAddressFromConnectionId(address: String?): String? =
        address?.takeIf { it.startsWith("midi-bt:") }?.removePrefix("midi-bt:")?.takeIf { it.isNotBlank() }

    private fun sameConnectionTarget(left: String?, right: String?): Boolean {
        if (left.isNullOrBlank() || right.isNullOrBlank()) return false
        if (left == right) return true
        val leftBluetoothAddress = bluetoothAddressFromConnectionId(left) ?: left.takeUnless { isAndroidMidiConnectionId(it) }
        val rightBluetoothAddress = bluetoothAddressFromConnectionId(right) ?: right.takeUnless { isAndroidMidiConnectionId(it) }
        return !leftBluetoothAddress.isNullOrBlank() && leftBluetoothAddress == rightBluetoothAddress
    }

    private fun connectionTargetKey(address: String): String =
        bluetoothAddressFromConnectionId(address) ?: address

    private fun connectionTargetAliases(address: String): Set<String> {
        val bluetoothAddress = bluetoothAddressFromConnectionId(address)
        return when {
            bluetoothAddress != null -> setOf(address, bluetoothAddress)
            isAndroidMidiConnectionId(address) -> setOf(address)
            else -> setOf(address, androidBluetoothMidiConnectionId(address))
        }
    }

    private fun availableConnectionAddress(address: String): String? {
        bluetoothAddressFromConnectionId(address)?.let { bluetoothAddress ->
            if (isDirectBluetoothMidiConnectionAvailable(bluetoothAddress)) return bluetoothAddress
        }
        if (!isAndroidMidiConnectionId(address) && isDirectBluetoothMidiConnectionAvailable(address)) {
            return address
        }
        if (midiDevicesByConnectionId.containsKey(address) && isAvailableAndroidMidiConnection(address)) return address
        if (!isAndroidMidiConnectionId(address)) {
            val androidMidiAddress = androidBluetoothMidiConnectionId(address)
            if (midiDevicesByConnectionId.containsKey(androidMidiAddress) && isAvailableAndroidMidiConnection(androidMidiAddress)) {
                return androidMidiAddress
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun isDirectBluetoothMidiConnectionAvailable(address: String): Boolean {
        val device = devicesByAddress[address] ?: return false
        return isRecentlyScannedBleDevice(address) || isBondedBluetoothDevice(device)
    }

    @SuppressLint("MissingPermission")
    private fun isBondedBluetoothDevice(device: BluetoothDevice?): Boolean {
        if (device == null || !hasConnectPermission()) return false
        return runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
    }

    private fun availableAutoReconnectAddress(address: String): String? {
        bluetoothAddressFromConnectionId(address)?.let { bluetoothAddress ->
            if (isDirectBluetoothMidiConnectionAvailable(bluetoothAddress)) return bluetoothAddress
        }
        if (!isAndroidMidiConnectionId(address) && isDirectBluetoothMidiConnectionAvailable(address)) {
            return address
        }
        if (midiDevicesByConnectionId.containsKey(address) && isAvailableAndroidMidiConnection(address)) return address
        bluetoothAddressFromConnectionId(address)?.let { bluetoothAddress ->
            val androidMidiAddress = androidBluetoothMidiConnectionId(bluetoothAddress)
            if (midiDevicesByConnectionId.containsKey(androidMidiAddress) && isAvailableAndroidMidiConnection(androidMidiAddress)) {
                return androidMidiAddress
            }
        }
        if (!isAndroidMidiConnectionId(address)) {
            val androidMidiAddress = androidBluetoothMidiConnectionId(address)
            if (midiDevicesByConnectionId.containsKey(androidMidiAddress) && isAvailableAndroidMidiConnection(androidMidiAddress)) {
                return androidMidiAddress
            }
        }
        return null
    }

    private fun isAvailableAndroidMidiConnection(connectionId: String): Boolean {
        val info = midiDevicesByConnectionId[connectionId] ?: return false
        return midiBluetoothDevice(info) == null ||
            isBluetoothMidiConnectionAttached(connectionId, info) ||
            isRecentlyScannedMidiDevice(info)
    }

    private fun midiDeviceName(info: MidiDeviceInfo): String {
        return midiProperty(info, MidiDeviceInfo.PROPERTY_NAME)
            ?: midiProperty(info, MidiDeviceInfo.PROPERTY_PRODUCT)
            ?: text(R.string.service_android_midi_device_id, info.id)
    }

    private fun midiDeviceDetail(info: MidiDeviceInfo): String {
        val type = when (info.type) {
            MidiDeviceInfo.TYPE_BLUETOOTH -> "Bluetooth MIDI"
            MidiDeviceInfo.TYPE_USB -> "USB MIDI"
            MidiDeviceInfo.TYPE_VIRTUAL -> "Virtual MIDI"
            else -> "Android MIDI"
        }
        return listOfNotNull(
            type,
            midiProperty(info, MidiDeviceInfo.PROPERTY_MANUFACTURER),
            midiProperty(info, MidiDeviceInfo.PROPERTY_PRODUCT)
        ).distinct().joinToString(" - ")
    }

    private fun midiDeviceDebugSummary(info: MidiDeviceInfo): String {
        val type = when (info.type) {
            MidiDeviceInfo.TYPE_BLUETOOTH -> "bluetooth"
            MidiDeviceInfo.TYPE_USB -> "usb"
            MidiDeviceInfo.TYPE_VIRTUAL -> "virtual"
            else -> "type-${info.type}"
        }
        val ports = info.ports.joinToString(",", limit = 8, truncated = "...") { port ->
            val portType = when (port.type) {
                MidiDeviceInfo.PortInfo.TYPE_INPUT -> "input"
                MidiDeviceInfo.PortInfo.TYPE_OUTPUT -> "output"
                else -> "type-${port.type}"
            }
            "$portType#${port.portNumber}:${port.name ?: "-"}"
        }.ifBlank { "none" }
        val bluetoothAddress = midiBluetoothDevice(info)?.let { device ->
            runCatching { device.address }.getOrNull()
        } ?: "none"
        val properties = info.properties.keySet()
            .sorted()
            .joinToString(",", limit = 8, truncated = "...")
            .ifBlank { "none" }
        return "id=${info.id} type=$type bluetooth=$bluetoothAddress ports=$ports properties=$properties"
    }

    private fun midiProperty(info: MidiDeviceInfo, key: String): String? {
        return info.properties.get(key)?.toString()?.cleanDeviceName()?.takeIf { it.isNotBlank() }
    }

    @Suppress("DEPRECATION")
    private fun midiBluetoothDevice(info: MidiDeviceInfo): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            info.properties.getParcelable(MidiDeviceInfo.PROPERTY_BLUETOOTH_DEVICE, BluetoothDevice::class.java)
        } else {
            info.properties.getParcelable(MidiDeviceInfo.PROPERTY_BLUETOOTH_DEVICE)
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.bluetoothDeviceExtra(): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun mergedDeviceList(): List<BleMidiDeviceItem> {
        val directBluetoothConnectionAddresses = devicesByAddress.keys
            .filter { address -> isDirectBluetoothMidiConnectionAvailable(address) }
            .toSet()
        val displayableMidiDevices = midiDevicesByConnectionId.values.filter { info ->
            val connectionId = midiConnectionId(info)
            val bluetoothAddress = midiBluetoothDevice(info)?.let { device -> runCatching { device.address }.getOrNull() }
            bluetoothAddress == null ||
                bluetoothAddress !in directBluetoothConnectionAddresses ||
                isBluetoothMidiConnectionAttached(connectionId, info)
        }
        val androidMidiBluetoothAddresses = displayableMidiDevices
            .mapNotNull { info -> midiBluetoothDevice(info)?.let { runCatching { it.address }.getOrNull() } }
            .toSet()
        val midiItems = displayableMidiDevices.map { info ->
            val connectionId = midiConnectionId(info)
            val name = displayNameForMidiDevice(info)
            BleMidiDeviceItem(
                name = name,
                address = connectionId,
                rssi = null,
                likelyMidi = true,
                standardBleMidi = info.type == MidiDeviceInfo.TYPE_BLUETOOTH,
                connectable = isAvailableAndroidMidiConnection(connectionId),
                added = isKnownDeviceAddress(connectionId),
                source = when (info.type) {
                    MidiDeviceInfo.TYPE_BLUETOOTH -> "Android Bluetooth MIDI"
                    MidiDeviceInfo.TYPE_USB -> "USB MIDI"
                    MidiDeviceInfo.TYPE_VIRTUAL -> "Virtual MIDI"
                    else -> "Android MIDI"
                },
                detail = midiDeviceDetail(info)
            )
        }
        val bleItems = devicesByAddress.values.map { device ->
            val address = runCatching { device.address }.getOrNull() ?: ""
            if (address in androidMidiBluetoothAddresses) return@map null
            if (!isFreshScanTimestamp(bleScanSeenAtMsByAddress[address]) && !isDirectBluetoothMidiConnectionAvailable(address)) return@map null
            val existing = bleScanItemsByAddress[address]
            val added = isKnownDeviceAddress(address)
            existing?.copy(
                added = added,
                connectable = isDirectBluetoothMidiConnectionAvailable(address)
            ) ?: BleMidiDeviceItem(
                name = displayNameForBluetoothDevice(address, device, null),
                address = address,
                connectable = isDirectBluetoothMidiConnectionAvailable(address),
                added = added,
                source = if (isBondedBluetoothDevice(device)) "Paired Bluetooth" else "BLE scan",
                detail = address
            )
        }.filterNotNull()
        val representedTargets = (midiItems + bleItems)
            .map { connectionTargetKey(it.address) }
            .toSet()
        val knownItems = knownDevices()
            .filterNot { connectionTargetKey(it.address) in representedTargets }
            .map { known ->
                val availableAddress = availableConnectionAddress(known.address)
                BleMidiDeviceItem(
                    name = displayNameForAddress(known.address, known.name, isMidi = true),
                    address = availableAddress ?: known.address,
                    rssi = null,
                    likelyMidi = true,
                    standardBleMidi = bluetoothAddressFromConnectionId(known.address) != null || !isAndroidMidiConnectionId(known.address),
                    connectable = availableAddress != null,
                    added = true,
                    source = "Saved",
                    detail = if (availableAddress != null) "Ready" else "not seen in latest scan"
                )
            }
        return (midiItems + bleItems + knownItems)
            .filterNot { isDeviceHidden(it.address) }
            .distinctBy { connectionTargetKey(it.address) }
            .sortedWith(
                compareByDescending<BleMidiDeviceItem> { isAttachedUsbMidiDevice(it) }
                    .thenByDescending { it.added }
                    .thenByDescending { it.standardBleMidi }
                    .thenByDescending { it.likelyMidi }
                    .thenByDescending { it.rssi ?: -999 }
                    .thenBy { it.name }
            )
    }

    private fun isAttachedUsbMidiDevice(device: BleMidiDeviceItem): Boolean =
        device.connectable && (device.source == "USB MIDI" || device.detail.startsWith("USB MIDI"))

    @SuppressLint("MissingPermission")
    private fun addScanResult(result: ScanResult) {
        val device = result.device ?: return
        val address = runCatching { device.address }.getOrNull() ?: return
        if (isDeviceHidden(address)) return
        val previousCount = scanResultCountsByAddress[address] ?: 0
        scanResultCountsByAddress[address] = previousCount + 1
        devicesByAddress[address] = device
        val rawName = safeDeviceName(device, result)
        rememberBleScanSighting(address, rawName)
        val standardBleMidi = advertisesBleMidi(result)
        val likelyMidi = standardBleMidi || nameLooksLikeMidi(rawName)
        val known = isKnownDeviceAddress(address)
        val hasAlias = deviceAlias(address) != null
        val name = displayNameForAddress(address, rawName, isMidi = likelyMidi || standardBleMidi || hasAlias || known)
        if (name != rawName) rememberBleScanSightingName(name)
        val detail = when {
            rawName.isBlank() || rawName == "Nearby BLE Device" || rawName == name -> address
            else -> "$rawName - $address"
        }
        val current = _state.value.bleDevices.associateBy { it.address }.toMutableMap()
        val connectableBleAdvert = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            result.isConnectable
        } else {
            true
        }
        val previous = bleScanItemsByAddress[address]
        if (previousCount == 0) {
            logEvent(scanResultDebugSummary(result, address, rawName, name, standardBleMidi, likelyMidi))
        } else if (previous != null && previous.name != name) {
            logEvent("BLE scan[$scanSessionId] name changed address=$address from='${previous.name}' to='$name' raw='$rawName' ${scanNameSources(device, result)}")
        }
        val item = BleMidiDeviceItem(
            name = name,
            address = address,
            rssi = result.rssi,
            likelyMidi = likelyMidi,
            standardBleMidi = standardBleMidi,
            connectable = previous?.connectable == true ||
                likelyMidi ||
                standardBleMidi ||
                hasAlias ||
                known ||
                connectableBleAdvert,
            added = known,
            source = "BLE scan",
            detail = detail
        )
        current[address] = item
        bleScanItemsByAddress[address] = item
        _state.update {
            it.copy(
                bleDevices = mergedDeviceList(),
                lastMessage = text(R.string.service_found_nearby_ble_devices, current.size)
            )
        }
        considerReconnectScanCandidate(address)
    }

    private fun isRecentlyScannedBleDevice(address: String): Boolean {
        return isFreshScanTimestamp(bleScanSeenAtMsByAddress[address]).also { fresh ->
            if (!fresh) bleScanSeenAtMsByAddress.remove(address)
        }
    }

    private fun isRecentlyScannedMidiDevice(info: MidiDeviceInfo): Boolean {
        val bluetoothAddress = midiBluetoothDevice(info)?.let { device ->
            runCatching { device.address }.getOrNull()
        }
        if (!bluetoothAddress.isNullOrBlank() && isRecentlyScannedBleDevice(bluetoothAddress)) return true
        val nameKey = normalizedDeviceName(midiDeviceName(info))
        return isFreshScanTimestamp(bleScanSeenAtMsByName[nameKey]).also { fresh ->
            if (!fresh) bleScanSeenAtMsByName.remove(nameKey)
        }
    }

    private fun rememberBleScanSighting(address: String, name: String) {
        val now = SystemClock.elapsedRealtime()
        bleScanSeenAtMsByAddress[address] = now
        rememberBleScanSightingName(name, now)
    }

    private fun rememberBleScanSightingName(name: String, now: Long = SystemClock.elapsedRealtime()) {
        val nameKey = normalizedDeviceName(name)
        if (nameKey.isNotBlank()) bleScanSeenAtMsByName[nameKey] = now
    }

    private fun isFreshScanTimestamp(seenAt: Long?): Boolean {
        return seenAt != null && SystemClock.elapsedRealtime() - seenAt <= RECENT_BLE_SCAN_TTL_MS
    }

    private fun considerReconnectScanCandidate(address: String) {
        if (!scanAutoConnectKnownDevices) return
        if (_state.value.connection.connected || _state.value.connection.connecting) return
        val candidates = knownReconnectCandidates()
        val preferredAddress = scanPreferredReconnectAddress ?: candidates.firstOrNull()?.address
        if (preferredAddress != null && sameConnectionTarget(address, preferredAddress)) {
            val preferred = candidates.firstOrNull { sameConnectionTarget(it.address, address) }
            postMessage(text(R.string.service_reconnecting_to, preferred?.name ?: text(R.string.service_preferred_midi_device)))
            mainHandler.post { connect(availableConnectionAddress(preferredAddress) ?: address) }
            return
        }
        if (!scanReconnectFallbackEnabled) return
        val index = candidates.indexOfFirst { sameConnectionTarget(it.address, address) }
        if (index < 0) return
        val currentIndex = scanFallbackReconnectAddress?.let { current ->
            candidates.indexOfFirst { sameConnectionTarget(it.address, current) }
        } ?: Int.MAX_VALUE
        if (index < currentIndex) scanFallbackReconnectAddress = address
    }

    @SuppressLint("MissingPermission")
    private fun scanResultDebugSummary(
        result: ScanResult,
        address: String,
        rawName: String,
        displayName: String,
        standardBleMidi: Boolean,
        likelyMidi: Boolean
    ): String {
        val device = result.device
        val bond = runCatching { bondStateName(device.bondState) }.getOrDefault("unknown")
        return "BLE scan[$scanSessionId] saw address=$address display='$displayName' raw='$rawName' rssi=${result.rssi} " +
            "connectable=${scanResultConnectable(result)} bond=$bond standardBleMidi=$standardBleMidi likelyMidi=$likelyMidi " +
            "${scanNameSources(device, result)} services=${scanServiceUuidSummary(result)}"
    }

    @SuppressLint("MissingPermission")
    private fun scanNameSources(device: BluetoothDevice, result: ScanResult? = null): String {
        val fromScan = result?.scanRecord?.deviceName?.cleanDeviceName()?.takeIf { it.isNotBlank() }
        val fromAlias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { device.alias?.cleanDeviceName()?.takeIf { it.isNotBlank() } }.getOrNull()
        } else {
            null
        }
        val fromDevice = runCatching { device.name?.cleanDeviceName()?.takeIf { it.isNotBlank() } }.getOrNull()
        return "names(scan=${fromScan ?: "-"}, alias=${fromAlias ?: "-"}, device=${fromDevice ?: "-"})"
    }

    private fun scanResultConnectable(result: ScanResult): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            result.isConnectable.toString()
        } else {
            "unknown"
        }
    }

    private fun scanServiceUuidSummary(result: ScanResult): String {
        return result.scanRecord
            ?.serviceUuids
            ?.joinToString(",", limit = 4, truncated = "...") { it.uuid.toString() }
            ?.ifBlank { "none" }
            ?: "none"
    }

    private fun bondStateName(state: Int): String {
        return when (state) {
            BluetoothDevice.BOND_BONDED -> "bonded"
            BluetoothDevice.BOND_BONDING -> "bonding"
            BluetoothDevice.BOND_NONE -> "none"
            else -> "unknown($state)"
        }
    }

    private fun pairingVariantName(variant: Int): String {
        return when (variant) {
            BluetoothDevice.PAIRING_VARIANT_PIN -> "pin"
            BluetoothDevice.PAIRING_VARIANT_PASSKEY_CONFIRMATION -> "passkey-confirmation"
            BluetoothDevice.ERROR -> "none"
            else -> "variant-$variant"
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(device: BluetoothDevice, result: ScanResult? = null): String {
        val fromScan = result?.scanRecord?.deviceName
        val fromAlias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { device.alias }.getOrNull()
        } else {
            null
        }
        val fromDevice = runCatching { device.name }.getOrNull()
        return fromScan?.cleanDeviceName()?.takeIf { it.isNotBlank() }
            ?: fromAlias?.cleanDeviceName()?.takeIf { it.isNotBlank() }
            ?: fromDevice?.cleanDeviceName()?.takeIf { it.isNotBlank() }
            ?: "Nearby BLE Device"
    }

    private fun displayNameForBluetoothDevice(address: String, device: BluetoothDevice, result: ScanResult?): String {
        val rawName = safeDeviceName(device, result)
        val isMidi = deviceHasBleMidiUuid(device) ||
            nameLooksLikeMidi(rawName) ||
            isKnownDeviceAddress(address) ||
            deviceAlias(address) != null
        return displayNameForAddress(address, rawName, isMidi = isMidi)
    }

    private fun displayNameForMidiDevice(info: MidiDeviceInfo): String {
        return displayNameForAddress(
            address = midiConnectionId(info),
            rawName = midiDeviceName(info),
            isMidi = true
        )
    }

    private fun displayNameForAddress(address: String, rawName: String, isMidi: Boolean): String {
        deviceAlias(address)
            ?.takeUnless { isGeneratedDeviceName(it) }
            ?.let { return it }
        knownDevices()
            .firstOrNull { sameConnectionTarget(it.address, address) }
            ?.name
            ?.takeIf { it.isNotBlank() }
            ?.takeUnless { isGeneratedDeviceName(it) }
            ?.let { return it }
        val cleanName = rawName.cleanDeviceName()
        val shortId = shortBluetoothIdentifier(address)
        canonicalMidiDeviceName(cleanName, shortId)?.let { return it }
        return when {
            isMidi && isGeneratedDeviceName(cleanName) -> text(R.string.service_ble_midi_adapter_id, shortId)
            isMidi && isOpaqueDeviceName(cleanName) -> text(R.string.service_ble_midi_adapter_id, shortId)
            !isMidi && isOpaqueDeviceName(cleanName) -> text(R.string.service_nearby_ble_device_id, shortId)
            cleanName.isBlank() -> if (isMidi) text(R.string.service_ble_midi_adapter_id, shortId) else text(R.string.service_nearby_ble_device_id, shortId)
            else -> cleanName
        }
    }

    private fun canonicalMidiDeviceName(cleanName: String, shortId: String): String? {
        val normalized = normalizedDeviceName(cleanName)
        return when {
            normalized == "widi thru6" || normalized.startsWith("widi thru6 ") -> "WIDI Thru6"
            normalized == "widi master" || normalized.startsWith("widi master ") -> "WIDI Master"
            normalized == "widi jack" || normalized.startsWith("widi jack ") -> "WIDI Jack"
            normalized == "widi uhost" || normalized.startsWith("widi uhost ") -> "WIDI Uhost"
            normalized.startsWith("elk-ble") -> text(R.string.service_ble_midi_adapter_id, shortId)
            else -> null
        }
    }

    private fun isOpaqueDeviceName(name: String): Boolean {
        val normalized = normalizedDeviceName(name)
        return normalized.isBlank() ||
            normalized.startsWith("nearby ble device") ||
            OPAQUE_BLE_NAME_REGEX.matches(name.trim()) ||
            GENERIC_BLE_NAME_PREFIXES.any { normalized.startsWith(it) }
    }

    private fun isGeneratedNearbyBleName(name: String): Boolean =
        normalizedDeviceName(name).startsWith("nearby ble device")

    private fun isGeneratedMidiAdapterName(name: String): Boolean {
        val normalized = normalizedDeviceName(name)
        return normalized.startsWith("bluetooth midi adapter") ||
            normalized.startsWith("ble midi adapter") ||
            normalized.startsWith("nearby midi adapter")
    }

    private fun isGeneratedDeviceName(name: String): Boolean =
        isGeneratedNearbyBleName(name) || isGeneratedMidiAdapterName(name)

    private fun shortBluetoothIdentifier(address: String): String {
        val bluetoothAddress = bluetoothAddressFromConnectionId(address) ?: address
        val parts = bluetoothAddress.split(':').filter { it.isNotBlank() }
        return if (parts.size >= 2) parts.takeLast(2).joinToString(":") else bluetoothAddress.takeLast(5)
    }

    private fun advertisesBleMidi(result: ScanResult): Boolean {
        return result.scanRecord
            ?.serviceUuids
            ?.any { it.uuid == MIDI_SERVICE_UUID }
            ?: false
    }

    @SuppressLint("MissingPermission")
    private fun deviceHasBleMidiUuid(device: BluetoothDevice): Boolean {
        return runCatching {
            device.uuids?.any { it.uuid == MIDI_SERVICE_UUID } == true
        }.getOrDefault(false)
    }

    private fun nameLooksLikeMidi(name: String): Boolean {
        val normalized = normalizedDeviceName(name)
        return MIDI_NAME_HINTS.any { normalized.contains(it) }
    }

    private fun normalizedDeviceName(name: String): String = name.trim().lowercase()

    private fun String.cleanDeviceName(): String =
        replace('\t', ' ')
            .replace('\n', ' ')
            .trim()
            .replace(Regex("\\s+"), " ")

    private fun restoreRememberedDevice() {
        _state.update { it.copy(connection = rememberedConnection(message = it.connection.message)) }
    }

    private fun isCurrentConnectionAttempt(generation: Long, address: String): Boolean {
        val connection = _state.value.connection
        return connectionGeneration.get() == generation &&
            connection.connecting &&
            connection.address == address
    }

    private fun rememberedDeviceName(): String? {
        val storedName = prefs.getString(PREF_LAST_DEVICE_NAME, null)?.cleanDeviceName()
        val storedAddress = rememberedDeviceAddress()
        return when {
            storedAddress.isNullOrBlank() -> storedName?.takeIf { it.isNotBlank() }
            else -> displayNameForAddress(
                address = storedAddress,
                rawName = storedName.orEmpty(),
                isMidi = true
            )
        }
    }

    private fun rememberedDeviceAddress(): String? =
        prefs.getString(PREF_LAST_DEVICE_ADDRESS, null)

    private data class KnownMidiDevice(val address: String, val name: String)

    private fun knownReconnectCandidates(): List<KnownMidiDevice> {
        val candidates = mutableListOf<KnownMidiDevice>()
        val lastAddress = rememberedDeviceAddress()
        val lastName = rememberedDeviceName()
        if (!lastAddress.isNullOrBlank()) {
            candidates += KnownMidiDevice(lastAddress, lastName?.takeIf { it.isNotBlank() } ?: "Preferred MIDI device")
        }
        candidates += knownDevices()
        return candidates
            .filter { it.address.isNotBlank() }
            .filterNot { isDeviceHidden(it.address) }
            .distinctBy { it.address }
    }

    private fun knownDevices(): List<KnownMidiDevice> {
        return prefs.getString(PREF_KNOWN_DEVICES, null)
            .orEmpty()
            .lineSequence()
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 2)
                val address = parts.getOrNull(0).orEmpty().trim()
                val name = parts.getOrNull(1).orEmpty().cleanDeviceName()
                if (address.isBlank()) null else KnownMidiDevice(address, name.ifBlank { "Known MIDI device" })
            }
            .toList()
    }

    private fun isKnownDeviceAddress(address: String?): Boolean {
        if (address.isNullOrBlank()) return false
        val rememberedAddress = rememberedDeviceAddress()
        if (!rememberedAddress.isNullOrBlank() && sameConnectionTarget(rememberedAddress, address)) return true
        return knownDevices().any { sameConnectionTarget(it.address, address) }
    }

    private fun deviceAliases(): Map<String, String> =
        prefs.getString(PREF_DEVICE_ALIASES, null)
            .orEmpty()
            .lineSequence()
            .mapNotNull { line ->
                val parts = line.split('\t', limit = 2)
                val address = parts.getOrNull(0).orEmpty().trim()
                val name = parts.getOrNull(1).orEmpty().cleanDeviceName()
                if (address.isBlank() || name.isBlank()) null else address to name
            }
            .toMap()

    private fun deviceAlias(address: String?): String? {
        if (address.isNullOrBlank()) return null
        val aliases = deviceAliases()
        aliases[address]?.let { return it }
        return aliases.entries.firstOrNull { (aliasAddress, _) ->
            sameConnectionTarget(aliasAddress, address)
        }?.value
    }

    private fun hiddenDevices(): Set<String> =
        prefs.getString(PREF_HIDDEN_DEVICES, null)
            .orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toSet()

    private fun isDeviceHidden(address: String): Boolean =
        address.isNotBlank() && connectionTargetAliases(address).any { it in hiddenDevices() }

    private fun hideDevice(address: String) {
        if (address.isBlank()) return
        val updated = (hiddenDevices() + connectionTargetAliases(address)).sorted()
        prefs.edit()
            .putString(PREF_HIDDEN_DEVICES, updated.joinToString("\n"))
            .apply()
    }

    private fun clearHiddenDevices() {
        if (hiddenDevices().isEmpty()) return
        prefs.edit().remove(PREF_HIDDEN_DEVICES).apply()
    }

    private fun rememberConnectedDevice(address: String, name: String) {
        val cleanName = cleanStoredDeviceName(name).ifBlank { "MIDI device" }
        val updated = (listOf(KnownMidiDevice(address, cleanName)) + knownDevices().filterNot { sameConnectionTarget(it.address, address) })
            .take(8)
        val hidden = hiddenDevices() - connectionTargetAliases(address)
        prefs.edit()
            .putString(PREF_LAST_DEVICE_ADDRESS, address)
            .putString(PREF_LAST_DEVICE_NAME, cleanName)
            .putString(PREF_KNOWN_DEVICES, updated.joinToString("\n") { "${it.address}\t${it.name}" })
            .putString(PREF_HIDDEN_DEVICES, hidden.sorted().joinToString("\n"))
            .putBoolean(PREF_MANUAL_DISCONNECT, false)
            .apply()
    }

    private fun cleanStoredDeviceName(name: String): String = name.cleanDeviceName()

    private fun clearReconnectScanState() {
        scanAutoConnectKnownDevices = false
        scanPreferredReconnectAddress = null
        scanFallbackReconnectAddress = null
        scanReconnectFallbackEnabled = false
    }

    private fun manualDisconnectSuppressed(): Boolean =
        prefs.getBoolean(PREF_MANUAL_DISCONNECT, false)

    private fun suppressAutoReconnectAfterManualDisconnect() {
        prefs.edit().putBoolean(PREF_MANUAL_DISCONNECT, true).apply()
        _state.update { it.copy(connection = it.connection.copy(autoReconnectSuppressed = true)) }
    }

    private fun clearManualDisconnectSuppression() {
        prefs.edit().putBoolean(PREF_MANUAL_DISCONNECT, false).apply()
        _state.update { it.copy(connection = it.connection.copy(autoReconnectSuppressed = false)) }
    }

    private fun rememberedConnection(message: String): ConnectionUiState =
        ConnectionUiState(
            bluetoothAvailable = _state.value.connection.bluetoothAvailable,
            bluetoothEnabled = _state.value.connection.bluetoothEnabled,
            rememberedDeviceName = rememberedDeviceName(),
            rememberedDeviceAddress = rememberedDeviceAddress(),
            autoReconnectSuppressed = manualDisconnectSuppressed(),
            message = message
        )

    private fun ConnectionUiState.scanStopped(): ConnectionUiState {
        val stoppedMessage = if (connected) {
            deviceName?.let { "Connected to $it" } ?: "Connected"
        } else {
            "Scan stopped."
        }
        return copy(scanning = false, message = stoppedMessage)
    }

    private fun consumeSkipRequest(): Int? {
        val request = skipRequest
        if (request == 0) return null
        skipRequest = 0
        return request
    }

    private fun consumeSeekRequest(durationUs: Long): Long? {
        val request = seekRequestUs
        if (request < 0L) return null
        seekRequestUs = -1L
        return request.coerceIn(0L, durationUs.coerceAtLeast(0L))
    }

    private fun stopRecordingReceiver() {
        val receiver = synchronized(recordingLock) {
            if (_state.value.recording.isRecording && recordingStoppedNs == 0L) {
                recordingStoppedNs = System.nanoTime()
            }
            recordingParser = null
            recordingReceiver.also { recordingReceiver = null }
        } ?: return
        runCatching { midiOutputPort?.disconnect(receiver) }
    }

    private fun recordIncomingMidi(
        parser: MidiStreamParser,
        msg: ByteArray,
        offset: Int,
        count: Int,
        timestamp: Long
    ) {
        val nowNs = if (timestamp > 0L) timestamp else System.nanoTime()
        synchronized(recordingLock) {
            // A callback already in flight when disconnecting must not revive a stopped recording.
            if (recordingParser !== parser) return
            val messages = parser.parse(msg, offset, count, nowNs).filter { message ->
                val status = message.data[0].toInt() and 0xFF
                // The SMF writer records channel messages and complete SysEx. Clock, active sensing,
                // and system common messages are framed separately but are not performance events.
                status in 0x80..0xEF || status == 0xF0
            }
            if (messages.isEmpty()) return
            if (recordingStartedNs == 0L) recordingStartedNs = messages.minOf { it.timestampNs }
            messages.forEach { message ->
                val elapsedUs = ((message.timestampNs - recordingStartedNs) / 1_000L).coerceAtLeast(0L)
                recordingEvents += MidiFileWriter.RecordedEvent(elapsedUs, message.data)
            }
            val elapsedUs = ((nowNs - recordingStartedNs) / 1_000L).coerceAtLeast(0L)
            _state.update {
                it.copy(
                    recording = it.recording.copy(
                        isRecording = true,
                        eventCount = recordingEvents.size,
                        durationUs = elapsedUs,
                        message = recordingCheckpointError ?: text(R.string.service_recording_input)
                    )
                )
            }
        }
    }

    private fun isBluetoothEnabled(): Boolean {
        return runCatching { bluetoothManager.adapter?.isEnabled == true }.getOrDefault(false)
    }

    private fun hasScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else true
    }

    private fun closeMidiConnection() {
        preserveRecordingOnDisconnect()
        clearSustainPedalState()
        val inputPort = midiInputPort
        val outputPort = midiOutputPort
        val device = midiDevice
        midiInputPort = null
        midiOutputPort = null
        midiDevice = null
        connectedMidiDeviceInfo = null
        runCatching { inputPort?.close() }
        runCatching { outputPort?.close() }
        runCatching { device?.close() }
    }

    private fun sendPanicMessages(clearTrackedNotesAfterSend: Boolean = true) {
        val connection = _state.value.connection
        if (!connection.connected) return
        if (!isAndroidMidiConnectionId(connection.address) && !isBluetoothEnabled()) return
        val port = midiInputPort ?: return
        synchronized(midiSendLock) {
            val activeNotes = activePlaybackNotesSnapshot()
            val now = System.nanoTime()
            val firstSentNotes = sendExplicitNoteOffMessages(port, activeNotes, now)
            sendPedalReleaseMessages(port, now)
            val secondSentNotes = sendExplicitNoteOffMessages(port, activeNotes, now)
            val sentAllPanicControllers = sendPanicControllerMessages(port, now)
            if (clearTrackedNotesAfterSend) {
                sourceNoteLedger.markAllEmittedVoicesReleased()
                if (sentAllPanicControllers) {
                    clearActivePlaybackNotes()
                } else {
                    clearActivePlaybackNotes(mergedSentNoteOffCounts(firstSentNotes, secondSentNotes))
                }
            }
        }
    }

    private fun sendActiveNoteOffMessages(releasePedals: Boolean = true) {
        val connection = _state.value.connection
        if (!connection.connected) return
        if (!isAndroidMidiConnectionId(connection.address) && !isBluetoothEnabled()) return
        val port = midiInputPort ?: return
        synchronized(midiSendLock) {
            val activeNotes = activePlaybackNotesSnapshot()
            if (activeNotes.isNotEmpty() || releasePedals) {
                val now = System.nanoTime()
                val firstSentNotes = sendExplicitNoteOffMessages(port, activeNotes, now)
                if (releasePedals) sendPedalReleaseMessages(port, now)
                val secondSentNotes = sendExplicitNoteOffMessages(port, activeNotes, now)
                sourceNoteLedger.markAllEmittedVoicesReleased()
                clearActivePlaybackNotes(mergedSentNoteOffCounts(firstSentNotes, secondSentNotes))
            }
        }
    }

    private fun sendMidiMessage(port: MidiInputPort, data: ByteArray, timestampNs: Long): Boolean =
        try {
            sendToMidiPort(port, data, timestampNs)
            true
        } catch (_: Throwable) {
            false
        }

    private fun sendToMidiPort(port: MidiInputPort, data: ByteArray, timestampNs: Long) {
        try {
            port.send(data, 0, data.size, timestampNs)
        } catch (error: Throwable) {
            HardwareTestHooks.recordSend(data, timestampNs, error.toString())
            throw error
        }
        HardwareTestHooks.recordSend(data, timestampNs)
    }

    private fun sendPedalReleaseMessages(port: MidiInputPort, timestampNs: Long): Boolean {
        var allSent = true
        for (channel in 0..15) {
            val status = (0xB0 or channel).toByte()
            allSent = sendMidiMessage(port, byteArrayOf(status, 64, 0), timestampNs) && allSent
            allSent = sendMidiMessage(port, byteArrayOf(status, 66, 0), timestampNs) && allSent
            allSent = sendMidiMessage(port, byteArrayOf(status, 67, 0), timestampNs) && allSent
            allSent = sendMidiMessage(port, byteArrayOf(status, 69, 0), timestampNs) && allSent
            allSent = sendMidiMessage(
                port,
                byteArrayOf((0x80 or channel).toByte(), ROLL_SUSTAIN_NOTE.toByte(), 0),
                timestampNs
            ) && allSent
        }
        clearSustainPedalState()
        return allSent
    }

    private fun sendExplicitNoteOffMessages(
        port: MidiInputPort,
        activeNotes: List<ActiveMidiNote>,
        timestampNs: Long
    ): List<ActiveMidiNote> =
        activeNotes.mapNotNull { active ->
            val status = (0x80 or active.channel).toByte()
            var sentCount = 0
            repeat(active.count.coerceIn(1, MAX_TRACKED_NOTE_STACK)) {
                if (sendMidiMessage(port, byteArrayOf(status, active.note.toByte(), 0), timestampNs)) {
                    sentCount++
                }
            }
            if (sentCount > 0) active.copy(count = sentCount) else null
        }

    private fun mergedSentNoteOffCounts(vararg sentNotes: List<ActiveMidiNote>): List<ActiveMidiNote> {
        if (sentNotes.all { it.isEmpty() }) return emptyList()
        val counts = mutableMapOf<Pair<Int, Int>, Int>()
        sentNotes.forEach { batch ->
            batch.forEach { active ->
                val key = active.channel to active.note
                counts[key] = maxOf(counts[key] ?: 0, active.count)
            }
        }
        return counts.map { (key, count) ->
            ActiveMidiNote(channel = key.first, note = key.second, count = count)
        }
    }

    private fun sendPanicControllerMessages(port: MidiInputPort, timestampNs: Long): Boolean {
        var allSent = true
        for (channel in 0..15) {
            val status = (0xB0 or channel).toByte()
            val messages = arrayOf(
                byteArrayOf(status, 64, 0),   // sustain pedal off
                byteArrayOf(status, 66, 0),   // sostenuto off
                byteArrayOf(status, 67, 0),   // soft pedal off
                byteArrayOf(status, 69, 0),   // hold 2 off
                byteArrayOf(status, 120.toByte(), 0), // all sound off
                byteArrayOf(status, 121.toByte(), 0), // reset all controllers
                byteArrayOf(status, 123.toByte(), 0), // all notes off
                byteArrayOf((0x80 or channel).toByte(), ROLL_SUSTAIN_NOTE.toByte(), 0)
            )
            messages.forEach { msg ->
                allSent = sendMidiMessage(port, msg, timestampNs) && allSent
            }
        }
        return allSent
    }

    private fun sendChannelQuietMessages(port: MidiInputPort, channel: Int, timestampNs: Long) {
        if (channel !in 1..16) return
        val status = (0xB0 or (channel - 1)).toByte()
        val messages = arrayOf(
            byteArrayOf(status, 64, 0),  // sustain pedal off
            byteArrayOf(status, 66, 0),  // sostenuto off
            byteArrayOf(status, 67, 0),  // soft pedal off
            byteArrayOf(status, 69, 0),  // hold 2 off
            byteArrayOf(status, 123.toByte(), 0), // all notes off
            byteArrayOf((0x80 or (channel - 1)).toByte(), ROLL_SUSTAIN_NOTE.toByte(), 0)
        )
        messages.forEach { msg -> sendMidiMessage(port, msg, timestampNs) }
    }

    private fun sendSustainPedalMessages(pressed: Boolean): Boolean {
        val connection = _state.value.connection
        if (!connection.connected) return false
        if (!isAndroidMidiConnectionId(connection.address) && !isBluetoothEnabled()) return false
        val port = midiInputPort ?: return false
        val value = if (pressed) 127.toByte() else 0.toByte()
        val now = System.nanoTime()
        var allSent = true
        synchronized(midiSendLock) {
            val channelIndex = appSettings.acousticPianoInputChannel.coerceIn(1, 16) - 1
            val status = (0xB0 or channelIndex).toByte()
            allSent = sendMidiMessage(port, byteArrayOf(status, 64, value), now) && allSent
            if (appSettings.pedalOutputMode == PedalOutputMode.StandardControllersAndRollNote18) {
                val noteStatus = ((if (pressed) 0x90 else 0x80) or channelIndex).toByte()
                allSent = sendMidiMessage(port, byteArrayOf(noteStatus, ROLL_SUSTAIN_NOTE.toByte(), value), now) && allSent
            }
        }
        return allSent
    }

    private fun sendRoutingTransitionSetup(
        previousSettings: AppSettings,
        currentSettings: AppSettings,
        songId: String
    ) {
        val port = midiInputPort ?: return
        val sourceChannels = (
            _state.value.playbackChannels.map { it.channel } +
                previousSettings.instrumentOverridesForSong(songId).keys +
                currentSettings.instrumentOverridesForSong(songId).keys +
                previousSettings.channelAssignmentsForSong(songId).keys +
                currentSettings.channelAssignmentsForSong(songId).keys
            )
            .filter { it in 1..16 }
            .distinct()
            .sorted()
        val sourceStates = sourceChannelStateSnapshot(songId)
        val now = System.nanoTime()
        try {
            synchronized(midiSendLock) {
                sourceChannels
                    .flatMap { sourceChannel ->
                        listOf(
                            outputChannelForCurrentPlayback(sourceChannel, previousSettings, songId),
                            outputChannelForCurrentPlayback(sourceChannel, currentSettings, songId)
                        )
                    }
                    .filter { it in 1..16 }
                    .distinct()
                    .forEach { outputChannel -> sendChannelQuietMessages(port, outputChannel, now) }

                sendProgramSetupLocked(
                    port = port,
                    settings = currentSettings,
                    songId = songId,
                    sourceChannels = sourceChannels,
                    sourceStates = sourceStates,
                    timestampNs = now
                )
            }
            if (currentSettings.volumeControlMode == VolumeControlMode.StandardMidiVolume) {
                sendVolumeMessages(_state.value.volumePercent)
            }
        } catch (_: Throwable) {
        }
    }

    private fun sendCurrentProgramSetupForSong(songId: String) {
        val port = midiInputPort ?: return
        val sourceChannels = (
            _state.value.playbackChannels.map { it.channel } +
                appSettings.instrumentOverridesForSong(songId).keys +
                appSettings.channelAssignmentsForSong(songId).keys
            )
            .filter { it in 1..16 }
            .distinct()
            .sorted()
        if (sourceChannels.isEmpty() && !appSettings.mergeAllInstrumentsToPianoChannel) return
        val now = System.nanoTime()
        val sourceStates = sourceChannelStateSnapshot(songId)
        synchronized(midiSendLock) {
            sendProgramSetupLocked(
                port = port,
                settings = appSettings,
                songId = songId,
                sourceChannels = sourceChannels,
                sourceStates = sourceStates,
                timestampNs = now
            )
        }
    }

    private fun sendProgramSetupLocked(
        port: MidiInputPort,
        settings: AppSettings,
        songId: String,
        sourceChannels: List<Int>,
        sourceStates: Map<Int, MidiPlaybackState.Channel>,
        timestampNs: Long
    ) {
        if (settings.mergeAllInstrumentsToPianoChannel) {
            val target = settings.acousticPianoInputChannel.coerceIn(1, 16)
            sendBankSelect(port, target, msb = 0, lsb = 0, timestampNs = timestampNs)
            sendProgramChange(port, target, program = 0, timestampNs = timestampNs)
            if (settings.volumeControlMode == VolumeControlMode.LegacyVolumeScaling) {
                sendControlChange(port, target, controller = 7, value = 100, timestampNs = timestampNs)
            }
            return
        }

        sourceChannels.forEach { sourceChannel ->
            val outputChannel = outputChannelForCurrentPlayback(sourceChannel, settings, songId)
            val sourceState = sourceStates[sourceChannel] ?: MidiPlaybackState.Channel()
            val overrideProgram = settings.effectiveInstrumentOverrideForSong(songId, sourceChannel)
            sourceState.programMessages(outputChannel, overrideProgram).forEach { data ->
                sendMidiMessage(port, data, timestampNs)
            }
            if (settings.volumeControlMode == VolumeControlMode.LegacyVolumeScaling) {
                sendControlChange(
                    port,
                    outputChannel,
                    controller = 7,
                    value = sourceState.controllers[7],
                    timestampNs = timestampNs
                )
            }
        }
    }

    private fun sendBankSelect(
        port: MidiInputPort,
        channel: Int,
        msb: Int,
        lsb: Int,
        timestampNs: Long
    ): Boolean {
        if (channel !in 1..16 || msb !in 0..127 || lsb !in 0..127) return false
        val status = (0xB0 or (channel - 1)).toByte()
        return sendMidiMessage(port, byteArrayOf(status, 0, msb.toByte()), timestampNs) &&
            sendMidiMessage(port, byteArrayOf(status, 32, lsb.toByte()), timestampNs)
    }

    private fun sendControlChange(
        port: MidiInputPort,
        channel: Int,
        controller: Int,
        value: Int,
        timestampNs: Long
    ): Boolean =
        channel in 1..16 && controller in 0..127 && value in 0..127 &&
            sendMidiMessage(
                port,
                byteArrayOf((0xB0 or (channel - 1)).toByte(), controller.toByte(), value.toByte()),
                timestampNs
            )

    private fun sendProgramChange(port: MidiInputPort, channel: Int, program: Int, timestampNs: Long): Boolean =
        channel in 1..16 &&
            program in 0..127 &&
            sendMidiMessage(
                port,
                byteArrayOf((0xC0 or (channel - 1)).toByte(), program.toByte()),
                timestampNs
            )

    private fun sendVolumeMessages(percent: Int) {
        if (appSettings.volumeControlMode != VolumeControlMode.StandardMidiVolume) return
        val connection = _state.value.connection
        if (!connection.connected) return
        if (!isAndroidMidiConnectionId(connection.address) && !isBluetoothEnabled()) return
        val port = midiInputPort ?: return
        val controls = appSettings.channelControlsForSong(_state.value.playback.currentItemId).normalizedControls()
        val soloActive = controls.values.any { it.solo }
        val now = System.nanoTime()
        try {
            synchronized(midiSendLock) {
                val activeSourceChannels = _state.value.playbackChannels
                    .map { channelInfo -> channelInfo.channel }
                    .filter { sourceChannel -> sourceChannel in 1..16 }
                    .distinct()
                    .sorted()
                    .ifEmpty { (1..16).toList() }
                val valuesByOutput = activeSourceChannels
                    .groupBy { sourceChannel -> outputChannelForCurrentPlayback(sourceChannel) }
                    .filterKeys { outputChannel -> outputChannel in 1..16 }
                    .mapValues { (_, sourceChannels) ->
                        val audibleControls = sourceChannels
                            .map { sourceChannel -> controls[sourceChannel] ?: MidiChannelControl(channel = sourceChannel) }
                            .filter { control -> !control.muted && (!soloActive || control.solo) }
                        if (audibleControls.isEmpty()) {
                            0
                        } else if (appSettings.mergeAllInstrumentsToPianoChannel) {
                            // A merged MIDI channel has one CC7 value. Keep it deterministic and
                            // let Main Volume own that shared value; source mute/solo still filters notes.
                            scaledMidiVolume(127, percent, channelPercent = 100)
                        } else {
                            audibleControls.maxOf { control ->
                                controlChangeVolumeValue(control, soloActive, percent)
                            }
                        }
                    }
                valuesByOutput.forEach { (outputChannel, value) ->
                    val status = (0xB0 or (outputChannel - 1)).toByte()
                    sendMidiMessage(port, byteArrayOf(status, 7, value.toByte()), now)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun MidiFileParser.MidiSequence.playbackChannelInfos(): List<PlaybackChannelInfo> {
        val noteChannels = events.mapNotNull { event ->
            val data = event.data
            if (data.size < 3) return@mapNotNull null
            val status = data[0].toInt() and 0xFF
            val messageType = status and 0xF0
            val velocity = data[2].toInt() and 0xFF
            if (messageType == 0x90 && velocity > 0) (status and 0x0F) + 1 else null
        }.distinct().sorted()
        val channels = noteChannels.ifEmpty {
            events.mapNotNull { event ->
                val status = event.data.firstOrNull()?.toInt()?.and(0xFF) ?: return@mapNotNull null
                if (status in 0x80..0xEF) (status and 0x0F) + 1 else null
            }.distinct().sorted()
        }
        return channels.map { channel ->
            val metadata = channelMetadata[channel]
            val programNumbers = metadata?.programNumbers.orEmpty()
            val metaInstrumentNames = metadata?.metaInstrumentNames.orEmpty()
            val instrumentName = when {
                programNumbers.isNotEmpty() -> programNumbers
                    .map { GeneralMidi.sourceProgramNameForChannel(channel, it) }
                    .distinct()
                    .joinToString(" / ")
                metaInstrumentNames.isNotEmpty() -> metaInstrumentNames.distinct().joinToString(" / ")
                else -> null
            }
            PlaybackChannelInfo(
                channel = channel,
                label = channelLabels[channel],
                instrumentName = instrumentName,
                programNumbers = programNumbers,
                trackTitles = metadata?.trackNames.orEmpty(),
                metaInstrumentNames = metaInstrumentNames
            )
        }
    }

    private fun List<MidiChannelControl>.normalizedControls(): Map<Int, MidiChannelControl> =
        (1..16).associateWith { channel ->
            firstOrNull { it.channel == channel }?.copy(
                channel = channel,
                volumePercent = firstOrNull { it.channel == channel }?.volumePercent?.coerceIn(0, 100) ?: 100
            ) ?: MidiChannelControl(channel = channel)
        }

    private fun List<MidiChannelControl>.channelControl(channel: Int): MidiChannelControl =
        firstOrNull { it.channel == channel }?.let { control ->
            control.copy(
                channel = channel,
                volumePercent = control.volumePercent.coerceIn(0, 100)
            )
        } ?: MidiChannelControl(channel = channel)

    private fun List<MidiChannelControl>.cacheSignature(): String =
        normalizedControls().values.joinToString("|") {
            "${it.channel}:${it.muted}:${it.solo}:${it.volumePercent.coerceIn(0, 100)}"
        }

    private fun List<MidiChannelControl>.volumeSignature(): String =
        normalizedControls().values.joinToString("|") {
            "${it.channel}:${it.volumePercent.coerceIn(0, 100)}"
        }

    private fun List<MidiChannelControl>.muteSoloSignature(): String =
        normalizedControls().values.joinToString("|") {
            "${it.channel}:${it.muted}:${it.solo}"
        }

    private fun controlChangeVolumeValue(control: MidiChannelControl, soloActive: Boolean, masterPercent: Int): Int =
        if (control.muted || (soloActive && !control.solo)) {
            0
        } else {
            scaledMidiVolume(127, masterPercent, control.volumePercent)
        }

    private fun scaledMidiVolume(rawValue: Int, masterPercent: Int, channelPercent: Int): Int {
        val scaled = rawValue.coerceIn(0, 127) *
            masterPercent.coerceIn(0, 100) *
            channelPercent.coerceIn(0, 100)
        return (scaled / 10_000).coerceIn(0, 127)
    }

    private fun scaledMidiVelocity(rawValue: Int, masterPercent: Int, channelPercent: Int): Int {
        val raw = rawValue.coerceIn(1, 127)
        if (masterPercent <= 0 || channelPercent <= 0) return 0
        val scaled = scaledMidiVolume(raw, masterPercent, channelPercent)
        return scaled.coerceIn(1, 127)
    }

    private fun scaledMidiVelocityMinimum(rawValue: Int): Int {
        val raw = rawValue.coerceIn(1, 127)
        if (!appSettings.velocityScalingEnabled) return raw
        val minimum = appSettings.minimumNoteVelocity.coerceIn(1, 127)
        if (minimum <= 1) return raw
        return minimum + (((raw - 1) * (127 - minimum)) + 63) / 126
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        val existing = wakeLock
        if (existing?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "APSNoteCast:MidiPlayback").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        if (!destroying && _state.value.recording.needsService) return
        val lock = wakeLock
        if (lock?.isHeld == true) runCatching { lock.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                text(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = text(R.string.notification_channel_description)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun createMediaSession() {
        mediaSessionVolumeProvider = object : VolumeProvider(
            VOLUME_CONTROL_ABSOLUTE,
            APP_VOLUME_MAX_PERCENT,
            _state.value.volumePercent
        ) {
            override fun onAdjustVolume(direction: Int) {
                when (direction) {
                    AudioManager.ADJUST_RAISE -> adjustVolume(1)
                    AudioManager.ADJUST_LOWER -> adjustVolume(-1)
                }
            }

            override fun onSetVolumeTo(volume: Int) {
                setVolume(volume)
            }
        }
        mediaSession = MediaSession(this, "APS NoteCast").apply {
            setPlaybackToRemote(mediaSessionVolumeProvider)
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        resumePlayback()
                    }

                    override fun onPause() {
                        pausePlayback()
                    }

                    override fun onStop() {
                        stopPlaybackOrQuietOutputs()
                    }

                    override fun onSkipToNext() {
                        skipToNext()
                    }

                    override fun onSkipToPrevious() {
                        skipToPrevious()
                    }

                    override fun onSeekTo(pos: Long) {
                        seekPlayback(pos * 1_000L)
                    }
                },
                mainHandler
            )
            setPlaybackState(buildPlaybackState(_state.value.playback))
        }
    }

    private fun startForegroundForPlayback(title: String) {
        val notification = buildNotification(title)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val recordingType = if (_state.value.recording.needsService) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or recordingType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foreground = true
    }

    private fun startForegroundForRecording() {
        val notification = buildNotification(_state.value.recording.title)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val playbackType = if (_state.value.playback.isActive) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or playbackType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foreground = true
    }

    @SuppressLint("MissingPermission")
    private fun updateNotification(title: String) {
        if (!foreground) return
        if (!hasPostNotificationsPermission()) return
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(title))
        }
    }

    private fun stopForegroundIfNeeded() {
        if (!foreground) return
        if (_state.value.recording.needsService) {
            updateNotification(_state.value.playback.currentTitle ?: _state.value.recording.title)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        foreground = false
    }

    private fun updatePlaybackSurfaces(updateNotification: Boolean) {
        val playback = _state.value.playback
        updateMediaSession(playback)
        if (updateNotification && foreground) {
            updateNotification(playback.currentTitle ?: text(R.string.app_name))
        }
    }

    private fun updateMediaSession(playback: PlaybackUiState = _state.value.playback) {
        if (!::mediaSession.isInitialized) return
        val durationMs = playback.durationUs.usToMs()
        val title = playback.currentTitle ?: text(R.string.app_name)
        val subtitle = playback.playlistName ?: when (playback.mode) {
            PlaybackMode.Preparing -> text(R.string.notification_preparing)
            PlaybackMode.Playing -> text(R.string.notification_playing)
            PlaybackMode.Paused -> text(R.string.notification_paused)
            PlaybackMode.Error -> text(R.string.playback_error)
            PlaybackMode.Idle -> text(R.string.service_ready)
        }
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            .build()
        mediaSession.setMetadata(metadata)
        mediaSession.setPlaybackState(buildPlaybackState(playback))
        mediaSession.isActive = playback.isActive || playback.mode == PlaybackMode.Error
    }

    private fun buildPlaybackState(playback: PlaybackUiState): PlaybackState {
        val state = when (playback.mode) {
            PlaybackMode.Preparing -> PlaybackState.STATE_BUFFERING
            PlaybackMode.Playing -> PlaybackState.STATE_PLAYING
            PlaybackMode.Paused -> PlaybackState.STATE_PAUSED
            PlaybackMode.Error -> PlaybackState.STATE_ERROR
            PlaybackMode.Idle -> PlaybackState.STATE_STOPPED
        }
        val speed = if (playback.isPlaying) 1f else 0f
        val builder = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SEEK_TO
            )
            .setState(state, playback.progressUs.usToMs(), speed)
        if (playback.mode == PlaybackMode.Error) {
            builder.setErrorMessage(playback.error ?: text(R.string.playback_error))
        }
        return builder.build()
    }

    private fun buildNotification(title: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)
        val openIntent = PendingIntent.getActivity(
            this,
            3,
            launchIntent,
            flags
        )
        val playback = _state.value.playback
        val recording = _state.value.recording
        if (recording.needsService) {
            return Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_piano_notification)
                .setContentTitle(recording.title)
                .setContentText(when {
                    recording.isSaving -> text(R.string.record_saving)
                    recording.isCountingDown -> recording.message
                    else -> text(R.string.service_recording_input)
                })
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build()
        }
        val displayTitle = playback.currentTitle ?: title
        val displayText = playback.playlistName ?: when (playback.mode) {
            PlaybackMode.Preparing -> text(R.string.notification_preparing_dots)
            PlaybackMode.Playing -> text(R.string.notification_playing_time, playback.progressUs.formatClockTime(), playback.durationUs.formatClockTime())
            PlaybackMode.Paused -> text(R.string.notification_paused_time, playback.progressUs.formatClockTime(), playback.durationUs.formatClockTime())
            PlaybackMode.Error -> playback.error ?: text(R.string.playback_error)
            PlaybackMode.Idle -> text(R.string.service_ready)
        }
        val playPauseAction = if (playback.isPlaying) {
            notificationAction(R.drawable.ic_notification_pause, text(R.string.notification_action_pause), ACTION_PLAY_PAUSE, 12)
        } else {
            notificationAction(R.drawable.ic_notification_play, text(R.string.notification_action_play), ACTION_PLAY_PAUSE, 12)
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_piano_notification)
            .setContentTitle(displayTitle)
            .setContentText(displayText)
            .setContentIntent(openIntent)
            .setOngoing(playback.isActive)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setProgress(
                playback.durationUs.usToMs().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                playback.progressUs.usToMs().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                playback.durationUs <= 0L
            )
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(mediaSession.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
            .addAction(notificationAction(R.drawable.ic_notification_previous, text(R.string.action_previous), ACTION_PREVIOUS, 11))
            .addAction(playPauseAction)
            .addAction(notificationAction(R.drawable.ic_notification_next, text(R.string.action_next), ACTION_NEXT, 13))
            .addAction(notificationAction(R.drawable.ic_notification_stop, text(R.string.action_stop), ACTION_STOP, 14))
            .build()
    }

    private fun notificationAction(
        iconResId: Int,
        title: String,
        action: String,
        requestCode: Int
    ): Notification.Action {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val intent = PendingIntent.getService(
            this,
            requestCode,
            Intent(this, NoteCastService::class.java).setAction(action),
            flags
        )
        return Notification.Action.Builder(
            Icon.createWithResource(this, iconResId),
            title,
            intent
        ).build()
    }

    private fun Long.usToMs(): Long = (this / 1_000L).coerceAtLeast(0L)

    private fun hasPostNotificationsPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
}
