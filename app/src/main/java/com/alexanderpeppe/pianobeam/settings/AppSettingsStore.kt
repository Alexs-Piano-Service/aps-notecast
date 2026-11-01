package com.alexanderpeppe.pianobeam.settings

import android.content.Context
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.AppThemeMode
import com.alexanderpeppe.pianobeam.data.DEFAULT_MIDI_LIBRARY_PAGE_SIZE
import com.alexanderpeppe.pianobeam.data.MAX_MIDI_LIBRARY_PAGE_SIZE
import com.alexanderpeppe.pianobeam.data.MidiChannelControl
import com.alexanderpeppe.pianobeam.data.MIN_MIDI_LIBRARY_PAGE_SIZE
import com.alexanderpeppe.pianobeam.data.PedalOutputMode
import com.alexanderpeppe.pianobeam.data.PedalValueMode
import com.alexanderpeppe.pianobeam.data.PlaybackAdvanceMode
import com.alexanderpeppe.pianobeam.data.RepeatMode
import com.alexanderpeppe.pianobeam.data.SongChannelAssignments
import com.alexanderpeppe.pianobeam.data.SongChannelControls
import com.alexanderpeppe.pianobeam.data.SongInstrumentOverrides
import com.alexanderpeppe.pianobeam.data.SongTitleSource
import com.alexanderpeppe.pianobeam.data.VolumeControlMode
import com.alexanderpeppe.pianobeam.data.defaultChannelControls
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class AppSettingsStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(loadSettings())

    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun setThemeMode(themeMode: AppThemeMode) {
        preferences.edit()
            .putString(KEY_THEME_MODE, themeMode.preferenceValue)
            .apply()
        _settings.value = _settings.value.copy(themeMode = themeMode)
    }

    fun setAutoReconnectEnabled(enabled: Boolean) {
        updateSettings(_settings.value.copy(autoReconnectEnabled = enabled))
    }

    fun updateSettings(settings: AppSettings) {
        val cleanSettings = settings.copy(
            fontScalePercent = settings.fontScalePercent.coerceIn(80, 110),
            midiLibraryPageSize = settings.midiLibraryPageSize.coerceIn(
                MIN_MIDI_LIBRARY_PAGE_SIZE,
                MAX_MIDI_LIBRARY_PAGE_SIZE
            ),
            reconnectIntervalSeconds = settings.reconnectIntervalSeconds.coerceIn(3, 60),
            reconnectTimeoutSeconds = settings.reconnectTimeoutSeconds.coerceIn(10, 180),
            minimumNoteVelocity = settings.minimumNoteVelocity.coerceIn(1, 127),
            tempoPercent = settings.tempoPercent.coerceIn(50, 150),
            transposeSemitones = settings.transposeSemitones.coerceIn(-12, 12),
            recordingCountdownSeconds = settings.recordingCountdownSeconds.coerceIn(0, 8),
            acousticPianoInputChannel = settings.acousticPianoInputChannel.coerceIn(1, 16),
            lockedInstrumentProgram = settings.lockedInstrumentProgram?.takeIf { it in 0..127 },
            channelControls = normalizedChannelControls(settings.channelControls),
            songInstrumentOverrides = normalizedSongInstrumentOverrides(settings.songInstrumentOverrides),
            songChannelAssignments = normalizedSongChannelAssignments(settings.songChannelAssignments),
            songChannelControls = normalizedSongChannelControls(settings.songChannelControls)
        )
        preferences.edit()
            .putString(KEY_THEME_MODE, cleanSettings.themeMode.preferenceValue)
            .putInt(KEY_FONT_SCALE_PERCENT, cleanSettings.fontScalePercent)
            .putInt(KEY_MIDI_LIBRARY_PAGE_SIZE, cleanSettings.midiLibraryPageSize)
            .putString(KEY_SONG_TITLE_SOURCE, cleanSettings.songTitleSource.preferenceValue)
            .putBoolean(KEY_AUTO_RECONNECT, cleanSettings.autoReconnectEnabled)
            .putBoolean(KEY_SCAN_ON_LAUNCH, cleanSettings.scanOnLaunch)
            .putInt(KEY_RECONNECT_INTERVAL_SECONDS, cleanSettings.reconnectIntervalSeconds)
            .putInt(KEY_RECONNECT_TIMEOUT_SECONDS, cleanSettings.reconnectTimeoutSeconds)
            .putString(KEY_PLAYBACK_ADVANCE_MODE, cleanSettings.playbackAdvanceMode.preferenceValue)
            .putString(KEY_REPEAT_MODE, cleanSettings.repeatMode.preferenceValue)
            .putBoolean(KEY_SHUFFLE_PLAYLISTS, cleanSettings.shufflePlaylistsByDefault)
            .putString(KEY_VOLUME_CONTROL_MODE, cleanSettings.volumeControlMode.preferenceValue)
            .putString(KEY_PEDAL_OUTPUT_MODE, cleanSettings.pedalOutputMode.preferenceValue)
            .putString(KEY_PEDAL_VALUE_MODE, cleanSettings.pedalValueMode.preferenceValue)
            .putBoolean(KEY_FOLD_CHANNEL_2_INTO_PIANO_CHANNEL, cleanSettings.foldChannel2IntoPianoChannel)
            .putBoolean(KEY_FOLD_PEDALS_INTO_PIANO_CHANNEL, cleanSettings.foldPedalsIntoPianoChannel)
            .putInt(KEY_ACOUSTIC_PIANO_INPUT_CHANNEL, cleanSettings.acousticPianoInputChannel)
            .putBoolean(
                KEY_MERGE_ALL_INSTRUMENTS_TO_PIANO_CHANNEL,
                cleanSettings.mergeAllInstrumentsToPianoChannel
            )
            .putInt(KEY_LOCKED_INSTRUMENT_PROGRAM, cleanSettings.lockedInstrumentProgram ?: -1)
            .putBoolean(KEY_APP_CONTROLS_VOLUME, cleanSettings.volumeControlMode == VolumeControlMode.LegacyVolumeScaling)
            .putBoolean(KEY_VELOCITY_SCALING_ENABLED, cleanSettings.velocityScalingEnabled)
            .putInt(KEY_MINIMUM_NOTE_VELOCITY, cleanSettings.minimumNoteVelocity)
            .putInt(KEY_TEMPO_PERCENT, cleanSettings.tempoPercent)
            .putInt(KEY_TRANSPOSE_SEMITONES, cleanSettings.transposeSemitones)
            .putBoolean(KEY_EXCLUDE_DRUM_CHANNEL, cleanSettings.excludeDrumChannelFromTranspose)
            .putBoolean(KEY_AUTO_TRIM_RECORDING, cleanSettings.autoTrimRecordingSilence)
            .putString(KEY_RECORDING_TARGET_PLAYLIST, cleanSettings.recordingTargetPlaylistId)
            .putInt(KEY_RECORDING_COUNTDOWN_SECONDS, cleanSettings.recordingCountdownSeconds)
            .putBoolean(KEY_RECORDING_METRONOME, cleanSettings.recordingMetronomeEnabled)
            .putBoolean(KEY_CONFIRM_DISCARD_RECORDING, cleanSettings.confirmDiscardRecording)
            .putString(KEY_SONG_INSTRUMENT_OVERRIDES, encodeSongInstrumentOverrides(cleanSettings.songInstrumentOverrides))
            .putString(KEY_SONG_CHANNEL_ASSIGNMENTS, encodeSongChannelAssignments(cleanSettings.songChannelAssignments))
            .putString(KEY_SONG_CHANNEL_CONTROLS, encodeSongChannelControls(cleanSettings.songChannelControls))
            .putBoolean(KEY_BATTERY_RECOMMENDATION_DISMISSED, cleanSettings.batteryRecommendationDismissed)
            .also { editor ->
                cleanSettings.channelControls.forEach { control ->
                    val prefix = channelKeyPrefix(control.channel)
                    editor.putBoolean("${prefix}_muted", control.muted)
                    editor.putBoolean("${prefix}_solo", control.solo)
                    editor.putInt("${prefix}_volume", control.volumePercent.coerceIn(0, 100))
                }
            }
            .apply()
        _settings.value = cleanSettings
    }

    private fun loadSettings(): AppSettings =
        AppSettings(
            themeMode = AppThemeMode.fromPreference(preferences.getString(KEY_THEME_MODE, null)),
            fontScalePercent = preferences.getInt(KEY_FONT_SCALE_PERCENT, 100).coerceIn(80, 110),
            midiLibraryPageSize = preferences
                .getInt(KEY_MIDI_LIBRARY_PAGE_SIZE, DEFAULT_MIDI_LIBRARY_PAGE_SIZE)
                .coerceIn(MIN_MIDI_LIBRARY_PAGE_SIZE, MAX_MIDI_LIBRARY_PAGE_SIZE),
            songTitleSource = SongTitleSource.fromPreference(preferences.getString(KEY_SONG_TITLE_SOURCE, null)),
            autoReconnectEnabled = preferences.getBoolean(KEY_AUTO_RECONNECT, true),
            scanOnLaunch = preferences.getBoolean(KEY_SCAN_ON_LAUNCH, false),
            reconnectIntervalSeconds = preferences.getInt(KEY_RECONNECT_INTERVAL_SECONDS, 8).coerceIn(3, 60),
            reconnectTimeoutSeconds = preferences.getInt(KEY_RECONNECT_TIMEOUT_SECONDS, 30).coerceIn(10, 180),
            playbackAdvanceMode = PlaybackAdvanceMode.fromPreference(preferences.getString(KEY_PLAYBACK_ADVANCE_MODE, null)),
            repeatMode = RepeatMode.fromPreference(preferences.getString(KEY_REPEAT_MODE, null)),
            shufflePlaylistsByDefault = preferences.getBoolean(KEY_SHUFFLE_PLAYLISTS, false),
            volumeControlMode = VolumeControlMode.fromPreference(preferences.getString(KEY_VOLUME_CONTROL_MODE, null))
                ?: VolumeControlMode.fromLegacyPreference(preferences.getBoolean(KEY_APP_CONTROLS_VOLUME, true)),
            pedalOutputMode = PedalOutputMode.fromPreference(preferences.getString(KEY_PEDAL_OUTPUT_MODE, null)),
            pedalValueMode = PedalValueMode.fromPreference(preferences.getString(KEY_PEDAL_VALUE_MODE, null)),
            foldChannel2IntoPianoChannel = preferences.getBoolean(KEY_FOLD_CHANNEL_2_INTO_PIANO_CHANNEL, true),
            foldPedalsIntoPianoChannel = preferences.getBoolean(KEY_FOLD_PEDALS_INTO_PIANO_CHANNEL, true),
            acousticPianoInputChannel = preferences.getInt(KEY_ACOUSTIC_PIANO_INPUT_CHANNEL, 1).coerceIn(1, 16),
            mergeAllInstrumentsToPianoChannel = preferences.getBoolean(
                KEY_MERGE_ALL_INSTRUMENTS_TO_PIANO_CHANNEL,
                false
            ),
            lockedInstrumentProgram = preferences.getInt(KEY_LOCKED_INSTRUMENT_PROGRAM, -1)
                .takeIf { it in 0..127 },
            velocityScalingEnabled = preferences.getBoolean(KEY_VELOCITY_SCALING_ENABLED, true),
            minimumNoteVelocity = preferences.getInt(KEY_MINIMUM_NOTE_VELOCITY, 32).coerceIn(1, 127),
            tempoPercent = preferences.getInt(KEY_TEMPO_PERCENT, 100).coerceIn(50, 150),
            transposeSemitones = preferences.getInt(KEY_TRANSPOSE_SEMITONES, 0).coerceIn(-12, 12),
            excludeDrumChannelFromTranspose = preferences.getBoolean(KEY_EXCLUDE_DRUM_CHANNEL, true),
            channelControls = normalizedChannelControls(defaultChannelControls().map { control ->
                val prefix = channelKeyPrefix(control.channel)
                control.copy(
                    muted = preferences.getBoolean("${prefix}_muted", false),
                    solo = preferences.getBoolean("${prefix}_solo", false),
                    volumePercent = preferences.getInt("${prefix}_volume", 100).coerceIn(0, 100)
                )
            }),
            autoTrimRecordingSilence = preferences.getBoolean(KEY_AUTO_TRIM_RECORDING, true),
            recordingTargetPlaylistId = preferences.getString(KEY_RECORDING_TARGET_PLAYLIST, null),
            recordingCountdownSeconds = preferences.getInt(KEY_RECORDING_COUNTDOWN_SECONDS, 0).coerceIn(0, 8),
            recordingMetronomeEnabled = preferences.getBoolean(KEY_RECORDING_METRONOME, false),
            confirmDiscardRecording = preferences.getBoolean(KEY_CONFIRM_DISCARD_RECORDING, true),
            songInstrumentOverrides = decodeSongInstrumentOverrides(preferences.getString(KEY_SONG_INSTRUMENT_OVERRIDES, null)),
            songChannelAssignments = decodeSongChannelAssignments(preferences.getString(KEY_SONG_CHANNEL_ASSIGNMENTS, null)),
            songChannelControls = decodeSongChannelControls(preferences.getString(KEY_SONG_CHANNEL_CONTROLS, null)),
            batteryRecommendationDismissed = preferences.getBoolean(KEY_BATTERY_RECOMMENDATION_DISMISSED, false)
        )

    private fun normalizedChannelControls(controls: List<MidiChannelControl>): List<MidiChannelControl> {
        val byChannel = controls.associateBy { it.channel }
        return (1..16).map { channel ->
            byChannel[channel]?.copy(
                channel = channel,
                volumePercent = byChannel[channel]?.volumePercent?.coerceIn(0, 100) ?: 100
            ) ?: MidiChannelControl(channel = channel)
        }
    }

    private fun normalizedSongInstrumentOverrides(overrides: List<SongInstrumentOverrides>): List<SongInstrumentOverrides> {
        val bySong = linkedMapOf<String, MutableMap<Int, Int>>()
        overrides.forEach { override ->
            val songId = override.songId.takeIf { it.isNotBlank() } ?: return@forEach
            val channelPrograms = bySong.getOrPut(songId) { linkedMapOf() }
            override.channelPrograms.forEach { (channel, program) ->
                if (channel in 1..16 && program in 0..127) {
                    channelPrograms[channel] = program
                }
            }
        }
        return bySong.mapNotNull { (songId, programs) ->
            programs.takeIf { it.isNotEmpty() }?.let {
                SongInstrumentOverrides(songId = songId, channelPrograms = it.toSortedMap())
            }
        }.sortedBy { it.songId }
    }

    private fun encodeSongInstrumentOverrides(overrides: List<SongInstrumentOverrides>): String {
        val array = JSONArray()
        normalizedSongInstrumentOverrides(overrides).forEach { override ->
            val channels = JSONObject()
            override.channelPrograms.toSortedMap().forEach { (channel, program) ->
                channels.put(channel.toString(), program)
            }
            array.put(
                JSONObject()
                    .put("song_id", override.songId)
                    .put("channels", channels)
            )
        }
        return array.toString()
    }

    private fun decodeSongInstrumentOverrides(rawJson: String?): List<SongInstrumentOverrides> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(rawJson)
            buildList {
                for (index in 0 until array.length()) {
                    val obj = array.optJSONObject(index) ?: continue
                    val songId = obj.optString("song_id").takeIf { it.isNotBlank() } ?: continue
                    val channels = obj.optJSONObject("channels") ?: continue
                    val programs = mutableMapOf<Int, Int>()
                    val keys = channels.keys()
                    while (keys.hasNext()) {
                        val channel = keys.next().toIntOrNull()
                        val program = channel?.let { channels.optInt(it.toString(), -1) }
                        if (channel != null && channel in 1..16 && program != null && program in 0..127) {
                            programs[channel] = program
                        }
                    }
                    if (programs.isNotEmpty()) {
                        add(SongInstrumentOverrides(songId = songId, channelPrograms = programs.toSortedMap()))
                    }
                }
            }
        }.getOrElse { emptyList() }.let(::normalizedSongInstrumentOverrides)
    }

    private fun normalizedSongChannelAssignments(assignments: List<SongChannelAssignments>): List<SongChannelAssignments> {
        val bySong = linkedMapOf<String, MutableMap<Int, Int>>()
        assignments.forEach { assignment ->
            val songId = assignment.songId.takeIf { it.isNotBlank() } ?: return@forEach
            val outputChannels = bySong.getOrPut(songId) { linkedMapOf() }
            assignment.outputChannels.forEach { (sourceChannel, outputChannel) ->
                if (sourceChannel in 1..16 && outputChannel in 1..16) {
                    // Preserve identity assignments because they override automatic piano routing.
                    outputChannels[sourceChannel] = outputChannel
                }
            }
        }
        return bySong.mapNotNull { (songId, outputChannels) ->
            outputChannels.takeIf { it.isNotEmpty() }?.let {
                SongChannelAssignments(songId = songId, outputChannels = it.toSortedMap())
            }
        }.sortedBy { it.songId }
    }

    private fun encodeSongChannelAssignments(assignments: List<SongChannelAssignments>): String {
        val array = JSONArray()
        normalizedSongChannelAssignments(assignments).forEach { assignment ->
            val outputChannels = JSONObject()
            assignment.outputChannels.toSortedMap().forEach { (sourceChannel, outputChannel) ->
                outputChannels.put(sourceChannel.toString(), outputChannel)
            }
            array.put(
                JSONObject()
                    .put("song_id", assignment.songId)
                    .put("output_channels", outputChannels)
            )
        }
        return array.toString()
    }

    private fun decodeSongChannelAssignments(rawJson: String?): List<SongChannelAssignments> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(rawJson)
            buildList {
                for (index in 0 until array.length()) {
                    val obj = array.optJSONObject(index) ?: continue
                    val songId = obj.optString("song_id").takeIf { it.isNotBlank() } ?: continue
                    val outputChannels = obj.optJSONObject("output_channels") ?: continue
                    val assignments = mutableMapOf<Int, Int>()
                    val keys = outputChannels.keys()
                    while (keys.hasNext()) {
                        val sourceChannel = keys.next().toIntOrNull()
                        val outputChannel = sourceChannel?.let { outputChannels.optInt(it.toString(), -1) }
                        if (
                            sourceChannel != null && sourceChannel in 1..16 &&
                            outputChannel != null && outputChannel in 1..16
                        ) {
                            assignments[sourceChannel] = outputChannel
                        }
                    }
                    if (assignments.isNotEmpty()) {
                        add(SongChannelAssignments(songId = songId, outputChannels = assignments.toSortedMap()))
                    }
                }
            }
        }.getOrElse { emptyList() }.let(::normalizedSongChannelAssignments)
    }

    private fun normalizedSongChannelControls(songs: List<SongChannelControls>): List<SongChannelControls> =
        songs.filter { it.songId.isNotBlank() }
            .associateBy { it.songId }
            .values
            .map { it.copy(controls = normalizedChannelControls(it.controls)) }
            .sortedBy { it.songId }

    private fun encodeSongChannelControls(songs: List<SongChannelControls>): String =
        JSONArray().also { array ->
            normalizedSongChannelControls(songs).forEach { song ->
                val controls = JSONArray()
                song.controls.forEach { control ->
                    controls.put(
                        JSONObject()
                            .put("channel", control.channel)
                            .put("muted", control.muted)
                            .put("solo", control.solo)
                            .put("volume_percent", control.volumePercent)
                    )
                }
                array.put(JSONObject().put("song_id", song.songId).put("controls", controls))
            }
        }.toString()

    private fun decodeSongChannelControls(rawJson: String?): List<SongChannelControls> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(rawJson)
            buildList {
                for (index in 0 until array.length()) {
                    val song = array.optJSONObject(index) ?: continue
                    val songId = song.optString("song_id").takeIf { it.isNotBlank() } ?: continue
                    val controls = song.optJSONArray("controls") ?: continue
                    val decodedControls = buildList {
                        for (controlIndex in 0 until controls.length()) {
                            val control = controls.optJSONObject(controlIndex) ?: continue
                            val channel = control.optInt("channel", -1).takeIf { it in 1..16 } ?: continue
                            add(
                                MidiChannelControl(
                                    channel = channel,
                                    muted = control.optBoolean("muted", false),
                                    solo = control.optBoolean("solo", false),
                                    volumePercent = control.optInt("volume_percent", 100).coerceIn(0, 100)
                                )
                            )
                        }
                    }
                    add(SongChannelControls(songId, decodedControls))
                }
            }
        }.getOrElse { emptyList() }.let(::normalizedSongChannelControls)
    }

    private fun channelKeyPrefix(channel: Int): String = "channel_$channel"

    companion object {
        private const val PREFERENCES_NAME = "pianobeam_settings"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_FONT_SCALE_PERCENT = "font_scale_percent"
        private const val KEY_MIDI_LIBRARY_PAGE_SIZE = "midi_library_page_size"
        private const val KEY_SONG_TITLE_SOURCE = "song_title_source"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect"
        private const val KEY_SCAN_ON_LAUNCH = "scan_on_launch"
        private const val KEY_RECONNECT_INTERVAL_SECONDS = "reconnect_interval_seconds"
        private const val KEY_RECONNECT_TIMEOUT_SECONDS = "reconnect_timeout_seconds"
        private const val KEY_PLAYBACK_ADVANCE_MODE = "playback_advance_mode"
        private const val KEY_REPEAT_MODE = "repeat_mode"
        private const val KEY_SHUFFLE_PLAYLISTS = "shuffle_playlists"
        private const val KEY_VOLUME_CONTROL_MODE = "volume_control_mode"
        private const val KEY_PEDAL_OUTPUT_MODE = "pedal_output_mode"
        private const val KEY_PEDAL_VALUE_MODE = "pedal_value_mode"
        private const val KEY_FOLD_CHANNEL_2_INTO_PIANO_CHANNEL = "fold_channel_2_into_piano_channel"
        private const val KEY_FOLD_PEDALS_INTO_PIANO_CHANNEL = "fold_pedals_into_piano_channel"
        private const val KEY_ACOUSTIC_PIANO_INPUT_CHANNEL = "acoustic_piano_input_channel"
        private const val KEY_MERGE_ALL_INSTRUMENTS_TO_PIANO_CHANNEL = "merge_all_instruments_to_piano_channel"
        private const val KEY_LOCKED_INSTRUMENT_PROGRAM = "locked_instrument_program"
        private const val KEY_APP_CONTROLS_VOLUME = "app_controls_volume"
        private const val KEY_VELOCITY_SCALING_ENABLED = "velocity_scaling_enabled"
        private const val KEY_MINIMUM_NOTE_VELOCITY = "minimum_note_velocity"
        private const val KEY_TEMPO_PERCENT = "tempo_percent"
        private const val KEY_TRANSPOSE_SEMITONES = "transpose_semitones"
        private const val KEY_EXCLUDE_DRUM_CHANNEL = "exclude_drum_channel"
        private const val KEY_AUTO_TRIM_RECORDING = "auto_trim_recording"
        private const val KEY_RECORDING_TARGET_PLAYLIST = "recording_target_playlist"
        private const val KEY_RECORDING_COUNTDOWN_SECONDS = "recording_countdown_seconds"
        private const val KEY_RECORDING_METRONOME = "recording_metronome"
        private const val KEY_CONFIRM_DISCARD_RECORDING = "confirm_discard_recording"
        private const val KEY_SONG_INSTRUMENT_OVERRIDES = "song_instrument_overrides"
        private const val KEY_SONG_CHANNEL_ASSIGNMENTS = "song_channel_assignments"
        private const val KEY_SONG_CHANNEL_CONTROLS = "song_channel_controls"
        private const val KEY_BATTERY_RECOMMENDATION_DISMISSED = "battery_recommendation_dismissed"
    }
}
