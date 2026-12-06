package com.alexanderpeppe.pianobeam.midi

/** Rules that keep source channel state from fighting after every part is merged to one channel. */
object MidiMergePolicy {
    fun shouldSuppressSourceMessage(data: ByteArray, mergeAllEnabled: Boolean): Boolean {
        if (!mergeAllEnabled || data.isEmpty()) return false
        val status = data[0].toInt() and 0xFF
        if (status !in 0x80..0xEF) return false
        return when (status and 0xF0) {
            0xC0 -> true // one Acoustic Grand program is emitted separately
            0xB0 -> {
                val controller = data.getOrNull(1)?.toInt()?.and(0xFF) ?: return false
                controller == 0 || controller == 7 || controller == 32 || controller in 120..127
            }
            else -> false
        }
    }

    /**
     * Per-channel expression that cannot be transplanted when a source part is routed onto another
     * part's channel.
     *
     * A MIDI channel carries ONE live pitch-bend value and ONE bend range, so a source folded onto
     * a channel that already belongs to another part cannot bring its own expression along without
     * overwriting that part's. Notes and note-offs still merge - that is the entire purpose of the
     * routing - but the wheel and the RPN that scales it are state, not events, and there is no
     * place to put two of them.
     *
     * The audible failure when this is not suppressed: a track whose only content is one note plus a
     * pitch slide gets folded onto the channel playing a melody, and the melody then moves by the
     * full width of that slide. The track that authored the slide has nothing sounding on the shared
     * channel, so the expression lands entirely on the part that never asked for it.
     */
    fun shouldSuppressMergedExpression(data: ByteArray): Boolean {
        if (data.isEmpty()) return false
        val status = data[0].toInt() and 0xFF
        if (status !in 0x80..0xEF) return false
        return when (status and 0xF0) {
            0xE0 -> true // pitch bend: one live value per channel
            0xB0 -> {
                val controller = data.getOrNull(1)?.toInt()?.and(0xFF) ?: return false
                controller == 6 || controller == 38 || // data entry MSB / LSB
                    controller == 96 || controller == 97 || // increment / decrement
                    controller in 98..101 // NRPN and RPN selection (100/101 include bend range)
            }
            else -> false
        }
    }

    fun acousticGrandProgramChange(channel: Int): ByteArray? =
        channel.takeIf { it in 1..16 }?.let {
            byteArrayOf((0xC0 or (it - 1)).toByte(), 0)
        }
}
