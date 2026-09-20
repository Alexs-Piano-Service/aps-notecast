package com.alexanderpeppe.pianobeam.testing

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class HardwareSendTraceTest {
    @Test fun captureIsOptInAndSnapshotsTheActualUnsignedBytes() {
        val trace = HardwareSendTrace(nowNs = { 123L })
        trace.record(byteArrayOf(0x90.toByte(), 60, 80), 99, null)
        assertEquals(0, trace.page(0, 500).getJSONArray("records").length())
        trace.begin()
        val bytes = byteArrayOf(0x90.toByte(), 60, 80)
        trace.record(bytes, 99, null)
        bytes[1] = 65
        val record = trace.page(0, 500).getJSONArray("records").getJSONObject(0)
        assertEquals("[144,60,80]", record.getJSONArray("data").toString())
        assertEquals(123L, record.getLong("timeNs"))
        assertEquals(99L, record.getLong("timestampNs"))
        assertTrue(record.isNull("error"))
    }

    @Test fun paginationCursorDoesNotSkipUnreadRecords() {
        val trace = HardwareSendTrace()
        trace.begin()
        repeat(5) { trace.record(byteArrayOf(it.toByte()), 0, null) }
        val first = trace.page(0, 2)
        assertEquals(3L, first.getLong("nextSequence"))
        assertEquals(6L, first.getLong("globalNextSequence"))
        val second = trace.page(first.getLong("nextSequence"), 2)
        assertEquals(3L, second.getJSONArray("records").getJSONObject(0).getLong("sequence"))
        val final = trace.page(second.getLong("nextSequence"), 2)
        assertEquals(1, final.getJSONArray("records").length())
        assertEquals(6L, final.getLong("nextSequence"))
        assertEquals(0, trace.page(6, 2).getJSONArray("records").length())
    }

    @Test fun boundedRingReportsEvictionWithoutReusingSequenceNumbers() {
        val trace = HardwareSendTrace(maxRecords = 2)
        trace.begin()
        repeat(4) { trace.record(byteArrayOf(it.toByte()), 0, null) }
        val page = trace.page(0, 500)
        assertEquals(2L, page.getLong("dropped"))
        assertEquals(3L, page.getLong("oldestSequence"))
        assertEquals(5L, page.getLong("nextSequence"))
        assertEquals(2, page.getJSONArray("records").length())
    }

    @Test fun byteLimitAndOversizedMessagesReportLossExplicitly() {
        val trace = HardwareSendTrace(maxBytes = 4)
        trace.begin()
        trace.record(byteArrayOf(1, 2, 3), 0, null)
        trace.record(byteArrayOf(4, 5, 6), 0, null)
        trace.record(byteArrayOf(1, 2, 3, 4, 5), 0, null)
        val page = trace.page(0, 500)
        assertEquals(2L, page.getLong("dropped"))
        assertEquals(4L, page.getLong("globalNextSequence"))
        assertEquals(1, page.getJSONArray("records").length())
    }

    @Test fun failuresAreRecordedAndEndStopsCaptureUntilNextSession() {
        val trace = HardwareSendTrace()
        trace.begin()
        trace.record(byteArrayOf(1), 0, "Port closed")
        trace.end()
        trace.record(byteArrayOf(2), 0, null)
        val page = trace.page(0, 500)
        assertEquals(1, page.getJSONArray("records").length())
        assertEquals("Port closed", page.getJSONArray("records").getJSONObject(0).getString("error"))
        trace.begin()
        assertEquals(1L to 0L, trace.metadata())
        assertEquals(0, trace.page(0, 500).getJSONArray("records").length())
    }

    @Test fun invalidPagingParametersFail() {
        val trace = HardwareSendTrace()
        assertThrows(IllegalArgumentException::class.java) { trace.page(-1, 1) }
        assertThrows(IllegalArgumentException::class.java) { trace.page(0, 0) }
        assertThrows(IllegalArgumentException::class.java) { trace.page(0, 501) }
    }
}
