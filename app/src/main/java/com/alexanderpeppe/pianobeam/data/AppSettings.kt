package com.alexanderpeppe.pianobeam.data

enum class AppThemeMode(val preferenceValue: String) {
    System("system"),
    Light("light"),
    Dark("dark");

    companion object {
        fun fromPreference(value: String?): AppThemeMode =
            values().firstOrNull { it.preferenceValue == value } ?: System
    }
}

enum class SongTitleSource(val preferenceValue: String) {
    MidiTitle("midi_title"),
    FileName("file_name");

    companion object {
        fun fromPreference(value: String?): SongTitleSource =
            values().firstOrNull { it.preferenceValue == value } ?: MidiTitle
    }
}

enum class PlaybackAdvanceMode(val preferenceValue: String) {
    AutoPlayNext("auto_play_next"),
    StopAfterCurrent("stop_after_current"),
    StopAfterPlaylist("stop_after_playlist");

    companion object {
        fun fromPreference(value: String?): PlaybackAdvanceMode =
            values().firstOrNull { it.preferenceValue == value } ?: StopAfterPlaylist
    }
}

enum class RepeatMode(val preferenceValue: String) {
    Off("off"),
    One("one"),
    Playlist("playlist");

    companion object {
        fun fromPreference(value: String?): RepeatMode =
            values().firstOrNull { it.preferenceValue == value } ?: Off
    }
}

enum class VolumeControlMode(val preferenceValue: String) {
    LegacyVolumeScaling("legacy_volume_scaling"),
    StandardMidiVolume("standard_midi_volume");

    companion object {
        fun fromPreference(value: String?): VolumeControlMode? =
            values().firstOrNull { it.preferenceValue == value }

        fun fromLegacyPreference(appControlsVolume: Boolean): VolumeControlMode =
            if (appControlsVolume) LegacyVolumeScaling else StandardMidiVolume
    }
}

enum class PedalOutputMode(val preferenceValue: String) {
    StandardControllers("standard_controllers"),
    StandardControllersAndRollNote18("standard_controllers_and_roll_note_18");

    companion object {
        fun fromPreference(value: String?): PedalOutputMode =
            values().firstOrNull { it.preferenceValue == value } ?: StandardControllers
    }
}

enum class PedalValueMode(val preferenceValue: String) {
    Binary("binary"),
    Continuous("continuous");

    companion object {
        fun fromPreference(value: String?): PedalValueMode =
            values().firstOrNull { it.preferenceValue == value } ?: Binary
    }
}

data class MidiChannelControl(
    val channel: Int,
    val muted: Boolean = false,
    val solo: Boolean = false,
    val volumePercent: Int = 100
)

data class SongInstrumentOverrides(
    val songId: String,
    val channelPrograms: Map<Int, Int> = emptyMap()
)

data class SongChannelAssignments(
    val songId: String,
    val outputChannels: Map<Int, Int> = emptyMap()
)

data class SongChannelControls(
    val songId: String,
    val controls: List<MidiChannelControl> = defaultChannelControls()
)

const val DEFAULT_MIDI_LIBRARY_PAGE_SIZE = 75
const val MIN_MIDI_LIBRARY_PAGE_SIZE = 50
const val MAX_MIDI_LIBRARY_PAGE_SIZE = 500

data class AppSettings(
    val themeMode: AppThemeMode = AppThemeMode.System,
    val fontScalePercent: Int = 100,
    val midiLibraryPageSize: Int = DEFAULT_MIDI_LIBRARY_PAGE_SIZE,
    val songTitleSource: SongTitleSource = SongTitleSource.MidiTitle,
    val autoReconnectEnabled: Boolean = true,
    val scanOnLaunch: Boolean = false,
    val reconnectIntervalSeconds: Int = 8,
    val reconnectTimeoutSeconds: Int = 30,
    val playbackAdvanceMode: PlaybackAdvanceMode = PlaybackAdvanceMode.StopAfterPlaylist,
    val repeatMode: RepeatMode = RepeatMode.Off,
    val shufflePlaylistsByDefault: Boolean = false,
    val volumeControlMode: VolumeControlMode = VolumeControlMode.LegacyVolumeScaling,
    val pedalOutputMode: PedalOutputMode = PedalOutputMode.StandardControllers,
    val pedalValueMode: PedalValueMode = PedalValueMode.Binary,
    val foldChannel2IntoPianoChannel: Boolean = true,
    val foldPedalsIntoPianoChannel: Boolean = true,
    val acousticPianoInputChannel: Int = 1,
    val mergeAllInstrumentsToPianoChannel: Boolean = false,
    val lockedInstrumentProgram: Int? = null,
    val velocityScalingEnabled: Boolean = true,
    val minimumNoteVelocity: Int = 32,
    val tempoPercent: Int = 100,
    val transposeSemitones: Int = 0,
    val excludeDrumChannelFromTranspose: Boolean = true,
    val channelControls: List<MidiChannelControl> = defaultChannelControls(),
    val autoTrimRecordingSilence: Boolean = true,
    val recordingTargetPlaylistId: String? = null,
    val recordingCountdownSeconds: Int = 0,
    val recordingMetronomeEnabled: Boolean = false,
    val confirmDiscardRecording: Boolean = true,
    val songInstrumentOverrides: List<SongInstrumentOverrides> = emptyList(),
    val songChannelAssignments: List<SongChannelAssignments> = emptyList(),
    val songChannelControls: List<SongChannelControls> = emptyList(),
    val batteryRecommendationDismissed: Boolean = false
)

fun defaultChannelControls(): List<MidiChannelControl> =
    (1..16).map { MidiChannelControl(channel = it) }

/** Songs without a saved mix inherit the existing channel defaults. */
fun AppSettings.channelControlsForSong(songId: String?): List<MidiChannelControl> =
    songId
        ?.takeIf { it.isNotBlank() }
        ?.let { id -> songChannelControls.firstOrNull { it.songId == id }?.controls }
        ?: channelControls

fun AppSettings.withSongChannelControl(songId: String, control: MidiChannelControl): AppSettings {
    val cleanSongId = songId.takeIf { it.isNotBlank() } ?: return this
    if (control.channel !in 1..16) return this
    val existing = channelControlsForSong(cleanSongId).associateBy { it.channel }
    // Capture every channel on the first edit so later changes to defaults cannot
    // alter a saved song, including a mix explicitly returned to neutral values.
    val controls = (1..16).map { channel ->
        val value = if (channel == control.channel) control else existing[channel] ?: MidiChannelControl(channel)
        value.copy(volumePercent = value.volumePercent.coerceIn(0, 100))
    }
    return copy(
        songChannelControls = (songChannelControls.filterNot { it.songId == cleanSongId } +
            SongChannelControls(cleanSongId, controls)).sortedBy { it.songId }
    )
}

fun AppSettings.withClearedSongChannelControls(songId: String): AppSettings {
    val cleanSongId = songId.takeIf { it.isNotBlank() } ?: return this
    return copy(songChannelControls = songChannelControls.filterNot { it.songId == cleanSongId })
}

fun AppSettings.instrumentOverridesForSong(songId: String?): Map<Int, Int> =
    songId
        ?.takeIf { it.isNotBlank() }
        ?.let { id -> songInstrumentOverrides.firstOrNull { it.songId == id }?.channelPrograms }
        .orEmpty()

/** A global melodic voice takes precedence over per-song choices without changing drum kits. */
fun AppSettings.effectiveInstrumentOverrideForSong(songId: String?, channel: Int): Int? {
    if (channel !in 1..16) return null
    if (!mergeAllInstrumentsToPianoChannel && channel != 10) {
        lockedInstrumentProgram?.takeIf { it in 0..127 }?.let { return it }
    }
    return instrumentOverridesForSong(songId)[channel]?.takeIf { it in 0..127 }
}

fun AppSettings.instrumentOverrideSignatureForSong(songId: String?): String =
    instrumentOverridesForSong(songId)
        .toSortedMap()
        .entries
        .joinToString("|") { (channel, program) -> "$channel:$program" }

fun AppSettings.withSongInstrumentOverride(songId: String, channel: Int, program: Int?): AppSettings {
    val cleanSongId = songId.takeIf { it.isNotBlank() } ?: return this
    val cleanChannel = channel.takeIf { it in 1..16 } ?: return this
    val existing = instrumentOverridesForSong(cleanSongId).toMutableMap()
    if (program == null) {
        existing.remove(cleanChannel)
    } else {
        existing[cleanChannel] = program.coerceIn(0, 127)
    }
    val updated = songInstrumentOverrides
        .filterNot { it.songId == cleanSongId }
        .toMutableList()
    if (existing.isNotEmpty()) {
        updated += SongInstrumentOverrides(cleanSongId, existing.toSortedMap())
    }
    return copy(songInstrumentOverrides = updated.sortedBy { it.songId })
}

fun AppSettings.withClearedSongInstrumentOverrides(songId: String): AppSettings {
    val cleanSongId = songId.takeIf { it.isNotBlank() } ?: return this
    return copy(songInstrumentOverrides = songInstrumentOverrides.filterNot { it.songId == cleanSongId })
}

fun AppSettings.channelAssignmentsForSong(songId: String?): Map<Int, Int> =
    songId
        ?.takeIf { it.isNotBlank() }
        ?.let { id -> songChannelAssignments.firstOrNull { it.songId == id }?.outputChannels }
        .orEmpty()

fun AppSettings.channelAssignmentSignatureForSong(songId: String?): String =
    channelAssignmentsForSong(songId)
        .toSortedMap()
        .entries
        .joinToString("|") { (sourceChannel, outputChannel) -> "$sourceChannel:$outputChannel" }

fun AppSettings.withSongChannelAssignment(
    songId: String,
    sourceChannel: Int,
    outputChannel: Int?
): AppSettings {
    val cleanSongId = songId.takeIf { it.isNotBlank() } ?: return this
    val cleanSourceChannel = sourceChannel.takeIf { it in 1..16 } ?: return this
    if (outputChannel != null && outputChannel !in 1..16) return this

    val existing = channelAssignmentsForSong(cleanSongId).toMutableMap()
    if (outputChannel == null) {
        existing.remove(cleanSourceChannel)
    } else {
        // Identity assignments are intentional: they can override automatic piano routing.
        existing[cleanSourceChannel] = outputChannel
    }
    val updated = songChannelAssignments
        .filterNot { it.songId == cleanSongId }
        .toMutableList()
    if (existing.isNotEmpty()) {
        updated += SongChannelAssignments(cleanSongId, existing.toSortedMap())
    }
    return copy(songChannelAssignments = updated.sortedBy { it.songId })
}

fun AppSettings.withClearedSongChannelAssignments(songId: String): AppSettings {
    val cleanSongId = songId.takeIf { it.isNotBlank() } ?: return this
    return copy(songChannelAssignments = songChannelAssignments.filterNot { it.songId == cleanSongId })
}
