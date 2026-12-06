package com.alexanderpeppe.pianobeam.midi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MidiMergePolicyTest {
    @Test
    fun mergeDisabledNeverSuppressesSourceMessages() {
        assertFalse(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xC4.toByte(), 40),
                mergeAllEnabled = false
            )
        )
        assertFalse(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xB4.toByte(), 120.toByte(), 0),
                mergeAllEnabled = false
            )
        )
    }

    @Test
    fun mergeSuppressesSourceProgramAndBankSelection() {
        assertTrue(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xC4.toByte(), 40),
                mergeAllEnabled = true
            )
        )
        assertTrue(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xB4.toByte(), 0, 2),
                mergeAllEnabled = true
            )
        )
        assertTrue(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xB4.toByte(), 32, 3),
                mergeAllEnabled = true
            )
        )
        assertTrue(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xB4.toByte(), 7, 100),
                mergeAllEnabled = true
            )
        )
    }

    @Test
    fun mergeSuppressesSourceChannelModeControllers() {
        for (controller in 120..127) {
            assertTrue(
                "controller $controller",
                MidiMergePolicy.shouldSuppressSourceMessage(
                    byteArrayOf(0xBF.toByte(), controller.toByte(), 0),
                    mergeAllEnabled = true
                )
            )
        }
    }

    @Test
    fun mergePreservesNotesExpressiveMessagesAndOrdinaryControllers() {
        val messages = listOf(
            byteArrayOf(0x90.toByte(), 60, 100),
            byteArrayOf(0x80.toByte(), 60, 0),
            byteArrayOf(0xA0.toByte(), 60, 10),
            byteArrayOf(0xB0.toByte(), 10, 64),
            byteArrayOf(0xB0.toByte(), 64, 127.toByte()),
            byteArrayOf(0xD0.toByte(), 40),
            byteArrayOf(0xE0.toByte(), 0, 64)
        )

        messages.forEach { message ->
            assertFalse(
                "status ${(message[0].toInt() and 0xFF).toString(16)}",
                MidiMergePolicy.shouldSuppressSourceMessage(message, mergeAllEnabled = true)
            )
        }
    }

    @Test
    fun systemAndMalformedMessagesArePreserved() {
        assertFalse(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xF0.toByte(), 0x7E, 0xF7.toByte()),
                mergeAllEnabled = true
            )
        )
        assertFalse(MidiMergePolicy.shouldSuppressSourceMessage(byteArrayOf(), mergeAllEnabled = true))
        assertFalse(
            MidiMergePolicy.shouldSuppressSourceMessage(
                byteArrayOf(0xB0.toByte()),
                mergeAllEnabled = true
            )
        )
    }

    @Test
    fun acousticGrandProgramChangeUsesRequestedWireChannel() {
        assertArrayEquals(
            byteArrayOf(0xC5.toByte(), 0),
            MidiMergePolicy.acousticGrandProgramChange(6)
        )
        assertNull(MidiMergePolicy.acousticGrandProgramChange(0))
        assertNull(MidiMergePolicy.acousticGrandProgramChange(17))
    }

    @Test
    fun foldedPitchBendIsSuppressedBecauseTheChannelHasOnlyOneBendValue() {
        // A source folded onto another part's channel cannot bring its wheel with it: the receiver
        // holds one bend value per channel, so this would bend whatever is actually playing there.
        assertTrue(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0xE0.toByte(), 0x2B, 0x5C)))
        assertTrue(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0xE7.toByte(), 0, 0x40)))
    }

    @Test
    fun rpnSelectionAndDataEntryAreSuppressedForAFoldedSource() {
        // RPN 0 is pitch bend sensitivity. Letting a folded source announce +/-12 re-scales every
        // bend the resident part writes afterwards, which is the same corruption one step earlier.
        val rpnSelectBendRange = byteArrayOf(0xB7.toByte(), 101, 0)
        val rpnSelectLsb = byteArrayOf(0xB7.toByte(), 100, 0)
        val dataEntryMsb = byteArrayOf(0xB7.toByte(), 6, 12)
        val dataEntryLsb = byteArrayOf(0xB7.toByte(), 38, 0)
        val nrpnSelect = byteArrayOf(0xB7.toByte(), 99, 0)
        val increment = byteArrayOf(0xB7.toByte(), 96, 1)
        for (m in listOf(rpnSelectBendRange, rpnSelectLsb, dataEntryMsb, dataEntryLsb, nrpnSelect, increment)) {
            assertTrue("expected suppression for ${'$'}{m.toList()}",
                MidiMergePolicy.shouldSuppressMergedExpression(m))
        }
    }

    @Test
    fun notesAndOrdinaryControllersStillPassThroughAFold() {
        // Merging parts is the point of the routing: notes must still arrive, and expression that is
        // not per-channel state (volume, sustain, bank) is the OTHER policy's business, not this one.
        assertFalse(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0x91.toByte(), 60, 100)))
        assertFalse(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0x81.toByte(), 60, 64)))
        assertFalse(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0xB1.toByte(), 7, 100)))
        assertFalse(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0xB1.toByte(), 64, 127)))
    }

    @Test
    fun systemMessagesAreNotThisPolicysBusiness() {
        assertFalse(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0xF0.toByte(), 0x7E, 0)))
        assertFalse(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf(0xFA.toByte())))
        assertFalse(MidiMergePolicy.shouldSuppressMergedExpression(byteArrayOf()))
    }
}
