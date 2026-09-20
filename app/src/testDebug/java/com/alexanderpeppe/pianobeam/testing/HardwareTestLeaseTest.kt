package com.alexanderpeppe.pianobeam.testing

import org.junit.Assert.*
import org.junit.Test

class HardwareTestLeaseTest {
    @Test fun expiresExactlyAtTheLeaseBoundary() {
        var now = 0L
        val lease = HardwareTestLease("owner", nowNs = { now }, durationNs = 30)
        now = 29
        assertFalse(lease.expired())
        now = 30
        assertTrue(lease.expired())
    }

    @Test fun authenticatedCommandRenewsLease() {
        var now = 0L
        val lease = HardwareTestLease("owner", nowNs = { now }, durationNs = 30)
        now = 20
        lease.authorize("owner")
        now = 49
        assertFalse(lease.expired())
        now = 50
        assertTrue(lease.expired())
    }

    @Test fun incorrectTokenCannotKeepAbandonedPlaybackAlive() {
        var now = 0L
        val lease = HardwareTestLease("owner", nowNs = { now }, durationNs = 30)
        now = 20
        assertThrows(IllegalArgumentException::class.java) { lease.authorize("stranger") }
        now = 30
        assertTrue(lease.expired())
    }

    @Test fun expiredLeaseCannotBeResurrectedBeforeWatchdogTick() {
        var now = 0L
        val lease = HardwareTestLease("owner", nowNs = { now }, durationNs = 30)
        now = 30
        assertThrows(IllegalArgumentException::class.java) { lease.authorize("owner") }
        assertTrue(lease.expired())
    }
}
