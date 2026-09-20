package com.alexanderpeppe.pianobeam.testing

import java.io.File

/** Compile-time no-ops: release builds contain no automation provider or trace buffer. */
object HardwareTestHooks {
    @Suppress("UNUSED_PARAMETER")
    fun recordSend(data: ByteArray, timestampNs: Long, error: String? = null) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun playbackFile(itemId: String): File? = null

    fun onServiceDestroyed() = Unit
}
