package com.alexanderpeppe.pianobeam.data

import android.util.AtomicFile
import com.alexanderpeppe.pianobeam.midi.MidiFileWriter
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class PendingRecording(
    val title: String,
    // The original capture stays intact; midiBytes adds ending events only to the playable export.
    val events: List<MidiFileWriter.RecordedEvent>,
    val id: String = UUID.randomUUID().toString(),
    // Elapsed recording time at completion or the last durable checkpoint, including silent gaps.
    val endTimeUs: Long = events.maxOfOrNull { it.timeUs } ?: 0L
) {
    val durationUs: Long get() = maxOf(endTimeUs, events.maxOfOrNull { it.timeUs } ?: 0L, 0L)
    fun midiBytes(): ByteArray = MidiFileWriter.write(title, events, endTimeUs = durationUs)
}

/** Private, atomic checkpoints, independent of library metadata and MIDI imports. */
internal class RecordingRecoveryStore(private val baseFile: File) {
    private val file = AtomicFile(baseFile)
    private val backupFile = File("${baseFile.path}.bak")

    fun read(): PendingRecording? {
        if (!baseFile.exists() && !backupFile.exists()) return null
        return DataInputStream(file.openRead().buffered()).use { input ->
            val version = input.readInt()
            require(version in 1..2) { "Unsupported recording recovery version" }
            val id = UUID.fromString(input.readUTF()).toString()
            val title = input.readUTF()
            val endTimeUs = if (version >= 2) input.readLong().also {
                require(it >= 0) { "Invalid recording recovery end time" }
            } else null
            val count = input.readInt()
            require(count >= 0 && count <= input.available() / 13) { "Invalid recording recovery event count" }
            val events = List(count) {
                val timeUs = input.readLong()
                val size = input.readInt()
                require(timeUs >= 0 && size > 0 && size <= input.available()) { "Invalid recording recovery event" }
                MidiFileWriter.RecordedEvent(timeUs, ByteArray(size).also { input.readFully(it) })
            }
            require(input.read() == -1) { "Unexpected recording recovery data" }
            PendingRecording(title, events, id, endTimeUs ?: events.maxOfOrNull { it.timeUs } ?: 0L)
        }
    }

    fun write(recording: PendingRecording) {
        val stream = file.startWrite()
        try {
            val output = DataOutputStream(stream.buffered())
            output.writeInt(2)
            output.writeUTF(recording.id)
            output.writeUTF(recording.title)
            output.writeLong(recording.durationUs)
            output.writeInt(recording.events.size)
            recording.events.forEach { event ->
                output.writeLong(event.timeUs)
                output.writeInt(event.data.size)
                output.write(event.data)
            }
            output.flush()
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }

    fun delete() {
        file.delete()
        if (baseFile.exists() || backupFile.exists() || File("${baseFile.path}.new").exists()) {
            throw IOException("Could not remove recording recovery file")
        }
    }
}
