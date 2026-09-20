package com.alexanderpeppe.pianobeam.testing

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/** Records at the real MIDI port boundary, after send succeeds or throws. */
object HardwareTestHooks {
    internal val trace = HardwareSendTrace()
    internal val files = ConcurrentHashMap<String, File>()
    @Volatile internal var serviceDestroyed: (() -> Unit)? = null

    fun recordSend(data: ByteArray, timestampNs: Long, error: String? = null) {
        trace.record(data, timestampNs, error)
    }

    fun playbackFile(itemId: String): File? = files[itemId]

    fun onServiceDestroyed() {
        serviceDestroyed?.invoke()
    }
}

internal class HardwareSendTrace(
    private val maxRecords: Int = 50_000,
    private val maxBytes: Int = 4 * 1024 * 1024,
    private val nowNs: () -> Long = System::nanoTime
) {
    private data class Record(
        val sequence: Long,
        val timeNs: Long,
        val timestampNs: Long,
        val data: ByteArray,
        val error: String?
    ) {
        fun json(): JSONObject = JSONObject()
            .put("sequence", sequence).put("timeNs", timeNs).put("timestampNs", timestampNs)
            .put("data", JSONArray(data.map { it.toInt() and 0xff }))
            .put("error", error ?: JSONObject.NULL)
    }

    private val records = ArrayDeque<Record>()
    private var bytes = 0
    private var nextSequence = 1L
    private var dropped = 0L
    private var active = false

    @Synchronized fun begin() {
        records.clear()
        bytes = 0
        nextSequence = 1L
        dropped = 0L
        active = true
    }

    @Synchronized fun end() { active = false }

    @Synchronized fun record(data: ByteArray, timestampNs: Long, error: String?) {
        if (!active) return
        val sequence = nextSequence++
        if (data.size > maxBytes) {
            dropped++
            return
        }
        while (records.isNotEmpty() && (records.size >= maxRecords || bytes + data.size > maxBytes)) {
            bytes -= records.removeFirst().data.size
            dropped++
        }
        records.addLast(Record(sequence, nowNs(), timestampNs, data.copyOf(), error?.take(512)))
        bytes += data.size
    }

    @Synchronized fun metadata(): Pair<Long, Long> = nextSequence to dropped

    /** since is inclusive; nextSequence is a paging cursor, not the global high-water mark. */
    @Synchronized fun page(since: Long, limit: Int): JSONObject {
        require(since >= 0) { "since must be nonnegative" }
        require(limit in 1..500) { "limit must be between 1 and 500" }
        val page = records.asSequence().filter { it.sequence >= since }.take(limit).toList()
        val cursor = page.lastOrNull()?.let { it.sequence + 1 } ?: maxOf(since, nextSequence)
        return JSONObject().put("records", JSONArray(page.map { it.json() }))
            .put("nextSequence", cursor).put("dropped", dropped)
            .put("oldestSequence", records.firstOrNull()?.sequence ?: nextSequence)
            .put("globalNextSequence", nextSequence)
    }
}

internal class HardwareTestLease(
    val token: String,
    private val nowNs: () -> Long = System::nanoTime,
    private val durationNs: Long = 30_000_000_000L
) {
    private var lastCommandNs = nowNs()
    fun expired(): Boolean = nowNs() - lastCommandNs >= durationNs
    fun authorize(candidate: String) {
        require(candidate == token) { "Invalid session token" }
        require(!expired()) { "Hardware test lease expired" }
        lastCommandNs = nowNs()
    }
}
