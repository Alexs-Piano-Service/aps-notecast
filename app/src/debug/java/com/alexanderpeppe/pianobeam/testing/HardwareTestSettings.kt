package com.alexanderpeppe.pianobeam.testing

import com.alexanderpeppe.pianobeam.data.*
import org.json.JSONArray
import org.json.JSONObject

/** Strict patch decoding: a misspelled setting must fail a hardware test, never silently default. */
internal object HardwareTestSettings {
    val fields = setOf(
        "playbackAdvanceMode", "repeatMode", "shufflePlaylistsByDefault", "volumeControlMode",
        "pedalOutputMode", "pedalValueMode", "foldChannel2IntoPianoChannel", "foldPedalsIntoPianoChannel",
        "acousticPianoInputChannel", "mergeAllInstrumentsToPianoChannel", "lockedInstrumentProgram", "velocityScalingEnabled",
        "minimumNoteVelocity", "tempoPercent", "transposeSemitones", "excludeDrumChannelFromTranspose",
        "channelControls", "songChannelControls", "songInstrumentOverrides", "songChannelAssignments"
    )

    fun patch(current: AppSettings, patch: JSONObject, fixtureIds: Set<String>): AppSettings {
        patch.requireKeys(fields)
        var result = current
        for (key in patch.keys()) {
            result = when (key) {
                "playbackAdvanceMode" -> result.copy(playbackAdvanceMode = PlaybackAdvanceMode.entries.firstOrNull {
                    it.preferenceValue == patch.string(key)
                } ?: invalid("Invalid playbackAdvanceMode"))
                "repeatMode" -> result.copy(repeatMode = RepeatMode.entries.firstOrNull {
                    it.preferenceValue == patch.string(key)
                } ?: invalid("Invalid repeatMode"))
                "volumeControlMode" -> result.copy(volumeControlMode = VolumeControlMode.entries.firstOrNull {
                    it.preferenceValue == patch.string(key)
                } ?: invalid("Invalid volumeControlMode"))
                "pedalOutputMode" -> result.copy(pedalOutputMode = PedalOutputMode.entries.firstOrNull {
                    it.preferenceValue == patch.string(key)
                } ?: invalid("Invalid pedalOutputMode"))
                "pedalValueMode" -> result.copy(pedalValueMode = PedalValueMode.entries.firstOrNull {
                    it.preferenceValue == patch.string(key)
                } ?: invalid("Invalid pedalValueMode"))
                "shufflePlaylistsByDefault" -> result.copy(shufflePlaylistsByDefault = patch.boolean(key))
                "foldChannel2IntoPianoChannel" -> result.copy(foldChannel2IntoPianoChannel = patch.boolean(key))
                "foldPedalsIntoPianoChannel" -> result.copy(foldPedalsIntoPianoChannel = patch.boolean(key))
                "acousticPianoInputChannel" -> result.copy(acousticPianoInputChannel = patch.int(key, 1..16))
                "mergeAllInstrumentsToPianoChannel" -> result.copy(mergeAllInstrumentsToPianoChannel = patch.boolean(key))
                "lockedInstrumentProgram" -> result.copy(lockedInstrumentProgram =
                    if (patch.isNull(key)) null else patch.int(key, 0..127))
                "velocityScalingEnabled" -> result.copy(velocityScalingEnabled = patch.boolean(key))
                "minimumNoteVelocity" -> result.copy(minimumNoteVelocity = patch.int(key, 1..127))
                "tempoPercent" -> result.copy(tempoPercent = patch.int(key, 50..150))
                "transposeSemitones" -> result.copy(transposeSemitones = patch.int(key, -12..12))
                "excludeDrumChannelFromTranspose" -> result.copy(excludeDrumChannelFromTranspose = patch.boolean(key))
                "channelControls" -> result.copy(channelControls = controls(patch.array(key)))
                "songChannelControls" -> result.copy(songChannelControls =
                    current.songChannelControls.filterNot { it.songId in fixtureIds } +
                        songControls(patch.array(key), fixtureIds))
                "songInstrumentOverrides" -> result.copy(songInstrumentOverrides =
                    current.songInstrumentOverrides.filterNot { it.songId in fixtureIds } +
                        songMaps(patch.array(key), "channelPrograms", fixtureIds, 0..127)
                            .map { (id, values) -> SongInstrumentOverrides(id, values) })
                "songChannelAssignments" -> result.copy(songChannelAssignments =
                    current.songChannelAssignments.filterNot { it.songId in fixtureIds } +
                        songMaps(patch.array(key), "outputChannels", fixtureIds, 1..16)
                            .map { (id, values) -> SongChannelAssignments(id, values) })
                else -> invalid("Unsupported setting $key")
            }
        }
        return result
    }

    fun json(settings: AppSettings): JSONObject = with(settings) {
        JSONObject().put("playbackAdvanceMode", playbackAdvanceMode.preferenceValue)
            .put("repeatMode", repeatMode.preferenceValue)
            .put("shufflePlaylistsByDefault", shufflePlaylistsByDefault)
            .put("volumeControlMode", volumeControlMode.preferenceValue)
            .put("pedalOutputMode", pedalOutputMode.preferenceValue)
            .put("pedalValueMode", pedalValueMode.preferenceValue)
            .put("foldChannel2IntoPianoChannel", foldChannel2IntoPianoChannel)
            .put("foldPedalsIntoPianoChannel", foldPedalsIntoPianoChannel)
            .put("acousticPianoInputChannel", acousticPianoInputChannel)
            .put("mergeAllInstrumentsToPianoChannel", mergeAllInstrumentsToPianoChannel)
            .put("lockedInstrumentProgram", lockedInstrumentProgram ?: JSONObject.NULL)
            .put("velocityScalingEnabled", velocityScalingEnabled)
            .put("minimumNoteVelocity", minimumNoteVelocity)
            .put("tempoPercent", tempoPercent).put("transposeSemitones", transposeSemitones)
            .put("excludeDrumChannelFromTranspose", excludeDrumChannelFromTranspose)
            .put("channelControls", JSONArray(channelControls.map {
                JSONObject().put("channel", it.channel).put("muted", it.muted)
                    .put("solo", it.solo).put("volumePercent", it.volumePercent)
            }))
            .put("songInstrumentOverrides", JSONArray(songInstrumentOverrides.map {
                JSONObject().put("songId", it.songId).put("channelPrograms", intMap(it.channelPrograms))
            }))
            .put("songChannelControls", JSONArray(songChannelControls.map { song ->
                JSONObject().put("songId", song.songId).put("controls", JSONArray(song.controls.map {
                    JSONObject().put("channel", it.channel).put("muted", it.muted)
                        .put("solo", it.solo).put("volumePercent", it.volumePercent)
                }))
            }))
            .put("songChannelAssignments", JSONArray(songChannelAssignments.map {
                JSONObject().put("songId", it.songId).put("outputChannels", intMap(it.outputChannels))
            }))
    }

    private fun intMap(values: Map<Int, Int>): JSONObject =
        JSONObject().also { json -> values.forEach { (key, value) -> json.put(key.toString(), value) } }

    private fun controls(array: JSONArray): List<MidiChannelControl> {
        require(array.length() <= 16) { "At most 16 channelControls entries are allowed" }
        val entries = (0 until array.length()).map { index ->
            val entry = array.get(index) as? JSONObject ?: invalid("channelControls entries must be objects")
            entry.requireKeys(setOf("channel", "muted", "solo", "volumePercent"))
            MidiChannelControl(entry.int("channel", 1..16),
                if (entry.has("muted")) entry.boolean("muted") else false,
                if (entry.has("solo")) entry.boolean("solo") else false,
                if (entry.has("volumePercent")) entry.int("volumePercent", 0..100) else 100)
        }
        require(entries.map { it.channel }.distinct().size == entries.size) { "Duplicate channelControls channel" }
        return defaultChannelControls().map { default -> entries.firstOrNull { it.channel == default.channel } ?: default }
    }

    private fun songMaps(array: JSONArray, mapName: String, ids: Set<String>, range: IntRange): List<Pair<String, Map<Int, Int>>> {
        require(array.length() <= ids.size) { "Too many song entries" }
        val result = (0 until array.length()).map { index ->
            val entry = array.get(index) as? JSONObject ?: invalid("Song entries must be objects")
            entry.requireKeys(setOf("songId", mapName))
            val id = entry.string("songId")
            require(id in ids) { "Song settings may reference only fixtures loaded in this session" }
            val values = entry.get(mapName) as? JSONObject ?: invalid("$mapName must be an object")
            require(values.length() <= 16) { "At most 16 channel entries are allowed" }
            id to values.keys().asSequence().associate { key ->
                val channel = key.toIntOrNull()
                require(channel != null && channel in 1..16 && channel.toString() == key) { "Invalid MIDI channel $key" }
                channel to values.int(key, range)
            }
        }
        require(result.map { it.first }.distinct().size == result.size) { "Duplicate song entry" }
        return result
    }

    private fun songControls(array: JSONArray, ids: Set<String>): List<SongChannelControls> {
        require(array.length() <= ids.size) { "Too many song entries" }
        val result = (0 until array.length()).map { index ->
            val entry = array.get(index) as? JSONObject ?: invalid("Song entries must be objects")
            entry.requireKeys(setOf("songId", "controls"))
            val id = entry.string("songId")
            require(id in ids) { "Song settings may reference only fixtures loaded in this session" }
            SongChannelControls(id, controls(entry.array("controls")))
        }
        require(result.map { it.songId }.distinct().size == result.size) { "Duplicate song entry" }
        return result
    }
}

internal fun JSONObject.requireKeys(allowed: Set<String>) {
    for (key in keys()) require(key in allowed) { "Unknown field: $key" }
}

internal fun JSONObject.string(key: String): String = get(key) as? String ?: invalid("$key must be a string")
internal fun JSONObject.boolean(key: String): Boolean = get(key) as? Boolean ?: invalid("$key must be a boolean")
internal fun JSONObject.array(key: String): JSONArray = get(key) as? JSONArray ?: invalid("$key must be an array")
internal fun JSONObject.long(key: String, range: LongRange): Long {
    val value = get(key)
    require(value is Int || value is Long) { "$key must be an integer" }
    val number = (value as Number).toLong()
    require(number in range) { "$key must be between ${range.first} and ${range.last}" }
    return number
}
internal fun JSONObject.int(key: String, range: IntRange): Int = long(key, range.first.toLong()..range.last.toLong()).toInt()

private fun invalid(message: String): Nothing = throw IllegalArgumentException(message)
