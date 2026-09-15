package com.alexanderpeppe.pianobeam.midi

/**
 * Reset families whose channel defaults NoteCast can reconstruct without replaying earlier SysEx.
 *
 * These describe the source file's intended mode. A receiving device still decides whether its
 * device ID and supported modes make a reset applicable; manufacturer-specific synthesis/effect
 * settings are outside this channel-state model. Unknown messages and GM mode-off are left alone.
 */
enum class MidiSystemReset {
    Gm1,
    Gm2,
    Gs,
    Xg;

    /** Bank selectors for the default piano and channel-10 standard drum kit in each mode. */
    fun defaultBankMsb(channel: Int): Int = when (this) {
        Gm2 -> if (channel == 10) 120 else 121
        Xg -> if (channel == 10) 127 else 0
        Gm1, Gs -> 0
    }

    companion object {
        /** Accept only complete, exact reset commands, including Roland's DT1 checksum. */
        fun fromMessage(data: ByteArray): MidiSystemReset? {
            if (data.size != 6 && data.size != 9 && data.size != 11) return null
            fun value(index: Int) = data[index].toInt() and 0xFF
            if (value(0) != 0xF0 || value(data.lastIndex) != 0xF7) return null
            if ((1 until data.lastIndex).any { value(it) > 0x7F }) return null
            return when {
                data.size == 6 && value(1) == 0x7E && value(3) == 0x09 -> when (value(4)) {
                    0x01 -> Gm1
                    0x03 -> Gm2
                    else -> null
                }
                data.size == 11 && value(1) == 0x41 && value(3) == 0x42 && value(4) == 0x12 &&
                    value(5) == 0x40 && value(6) == 0x00 && value(7) == 0x7F && value(8) == 0x00 &&
                    (5..9).sumOf(::value) % 128 == 0 -> Gs
                data.size == 9 && value(1) == 0x43 && value(2) in 0x10..0x1F && value(3) == 0x4C &&
                    value(4) == 0x00 && value(5) == 0x00 && value(6) == 0x7E && value(7) == 0x00 -> Xg
                else -> null
            }
        }
    }
}
