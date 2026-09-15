package com.alexanderpeppe.pianobeam.midi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MidiSystemResetTest {
    @Test
    fun recognizesCompleteModeOnMessagesAndDeviceIds() {
        for (device in listOf(0, 16, 31, 127)) {
            assertEquals(MidiSystemReset.Gm1, identify(0xF0, 0x7E, device, 9, 1, 0xF7))
            assertEquals(MidiSystemReset.Gm2, identify(0xF0, 0x7E, device, 9, 3, 0xF7))
            assertEquals(MidiSystemReset.Gs, identify(0xF0, 0x41, device, 0x42, 0x12, 0x40, 0, 0x7F, 0, 0x41, 0xF7))
        }
        for (device in 0x10..0x1F) {
            assertEquals(MidiSystemReset.Xg, identify(0xF0, 0x43, device, 0x4C, 0, 0, 0x7E, 0, 0xF7))
        }
    }

    @Test
    fun malformedUnknownAndNonResetSysExLeaveChannelStateIntact() {
        val messages = listOf(
            bytes(), bytes(0xFF),
            bytes(0xF0, 0x7E, 0x7F, 9, 1), // incomplete
            bytes(0xF0, 0x7E, 0x7F, 9, 1, 0, 0xF7), // extra payload
            bytes(0xF0, 0x7E, 0x7F, 9, 2, 0xF7), // GM off
            bytes(0xF0, 0x7E, 0xFF, 9, 1, 0xF7), // status byte inside payload
            bytes(0xF0, 0x7F, 0x7F, 9, 1, 0xF7), // wrong universal family
            bytes(0xF0, 0x41, 0x10, 0x42, 0x12, 0x40, 0, 0x7F, 0, 0x40, 0xF7), // bad checksum
            bytes(0xF0, 0x41, 0x10, 0x42, 0x12, 0x40, 0, 0x7F, 1, 0x40, 0xF7), // wrong value, valid checksum
            bytes(0xF0, 0x41, 0x10, 0x42, 0x12, 0x40, 0, 0x7E, 0, 0x42, 0xF7), // another address
            bytes(0xF0, 0x43, 0x00, 0x4C, 0, 0, 0x7E, 0, 0xF7), // bulk-dump family
            bytes(0xF0, 0x43, 0x10, 0x4C, 0, 0, 0x7E, 1, 0xF7), // wrong value
            bytes(0xF0, 0x43, 0x10, 0x4C, 0, 0, 0x7F, 0, 0xF7), // other Yamaha reset
            bytes(0xF0, 0x7F, 0x7F, 4, 1, 0, 0x7F, 0xF7) // master volume
        )
        for (message in messages) {
            assertNull(MidiSystemReset.fromMessage(message))
            val state = MidiPlaybackState()
            state.accept(bytes(0xC3, 40))
            state.accept(bytes(0xB3, 64, 127))
            state.accept(bytes(0x93, 60, 100))
            state.accept(message)
            assertEquals(40, state.channels.getValue(4).program)
            assertEquals(127, state.channels.getValue(4).controllers[64])
            assertEquals(1, state.channels.getValue(4).notes[60])
        }
    }

    private fun identify(vararg data: Int) = MidiSystemReset.fromMessage(bytes(*data))
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
