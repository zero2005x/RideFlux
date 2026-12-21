package com.rideflux.domain.safety

import com.rideflux.domain.command.BlockedReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MotionInterlockTest {
    @Test fun `three fresh zero frames are required`() {
        val gate = MotionInterlock()
        assertEquals(BlockedReason.NotStationaryConfirmed, gate.blockReason(DangerTier.CRITICAL, 0))
        assertThrows(SecurityException::class.java) { gate.requireAllowed(DangerTier.CRITICAL, 0) }
        gate.observe(0f, 100)
        gate.observe(0f, 200)
        assertEquals(BlockedReason.NotStationaryConfirmed, gate.blockReason(DangerTier.CRITICAL, 200))
        assertThrows(SecurityException::class.java) { gate.requireAllowed(DangerTier.CRITICAL, 200) }
        gate.observe(0f, 300)
        assertEquals(MotionState.STATIONARY_CONFIRMED, gate.state(300))
        assertNull(gate.blockReason(DangerTier.CRITICAL, 300))
        gate.requireAllowed(DangerTier.CRITICAL, 300)
        gate.observe(1f, 400)
        assertEquals(MotionState.MOVING, gate.state(400))
        assertEquals(BlockedReason.Moving, gate.blockReason(DangerTier.CRITICAL, 400))
        assertThrows(SecurityException::class.java) { gate.requireAllowed(DangerTier.CRITICAL, 400) }
    }

    @Test fun `unknown malformed and stale speed fail closed with distinct reasons`() {
        val gate = MotionInterlock(maxSampleAgeMillis = 500)
        repeat(3) { gate.observe(0f, it * 100L) }
        assertEquals(MotionState.UNKNOWN, gate.state(701))
        assertEquals(BlockedReason.TelemetryStale, gate.blockReason(DangerTier.CRITICAL, 701))
        assertEquals(BlockedReason.TelemetryStale, gate.blockReason(DangerTier.CRITICAL, 199))

        gate.observe(Float.NaN, 702)
        assertEquals(MotionState.UNKNOWN, gate.state(702))
        assertEquals(BlockedReason.NotStationaryConfirmed, gate.blockReason(DangerTier.CRITICAL, 702))

        repeat(3) { gate.observe(0f, 800 + it * 100L) }
        assertNull(gate.blockReason(DangerTier.CRITICAL, 1_000))
        assertEquals(BlockedReason.Forbidden, gate.blockReason(DangerTier.FORBIDDEN, 1_000))
        assertNull(gate.blockReason(DangerTier.BENIGN, 1_000))
        assertNull(gate.blockReason(DangerTier.LISTEN, 1_000))

        gate.observe(null, 1_100)
        assertEquals(BlockedReason.NotStationaryConfirmed, gate.blockReason(DangerTier.CRITICAL, 1_100))
        assertNull(gate.blockReason(DangerTier.BENIGN, 1_100))
        assertThrows(SecurityException::class.java) { gate.requireAllowed(DangerTier.CRITICAL, 1_100) }
        assertThrows(SecurityException::class.java) { gate.requireAllowed(DangerTier.FORBIDDEN, 1_100) }
    }
}
