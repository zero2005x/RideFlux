package com.rideflux.domain.safety

import com.rideflux.domain.command.BlockedReason

enum class DangerTier(val wireName: String) {
    LISTEN("T-LISTEN"), BENIGN("T-BENIGN"), CRITICAL("T-CRITICAL"), FORBIDDEN("T-FORBIDDEN")
}

enum class MotionState { UNKNOWN, MOVING, STATIONARY_CONFIRMED }

/** Per-connection filter. Call only with decoded, model-scaled speed samples. */
class MotionInterlock(private val maxSampleAgeMillis: Long = 1_500L) {
    init { require(maxSampleAgeMillis > 0L) }

    private var zeroFrames = 0
    private var lastSampleAt: Long? = null
    private var moving = false

    @Synchronized fun reset() {
        zeroFrames = 0
        lastSampleAt = null
        moving = false
    }

    @Synchronized fun observe(speedKmh: Float?, nowMillis: Long) {
        if (speedKmh == null || !speedKmh.isFinite() || speedKmh < 0f ||
            lastSampleAt?.let { nowMillis < it || nowMillis - it > maxSampleAgeMillis } == true
        ) {
            reset()
            if (speedKmh == null || !speedKmh.isFinite() || speedKmh < 0f) return
        }
        lastSampleAt = nowMillis
        moving = speedKmh > 0f
        zeroFrames = if (moving) 0 else (zeroFrames + 1).coerceAtMost(3)
    }

    @Synchronized fun state(nowMillis: Long): MotionState {
        val last = lastSampleAt ?: return MotionState.UNKNOWN
        if (nowMillis < last || nowMillis - last > maxSampleAgeMillis) return MotionState.UNKNOWN
        return if (moving) MotionState.MOVING else if (zeroFrames >= 3) MotionState.STATIONARY_CONFIRMED else MotionState.UNKNOWN
    }

    /**
     * Returns `null` when a command of [tier] is permitted at [nowMillis], or
     * the exact [BlockedReason] derived from the interlock state when refused.
     */
    @Synchronized fun blockReason(tier: DangerTier, nowMillis: Long): BlockedReason? {
        if (tier == DangerTier.FORBIDDEN) return BlockedReason.Forbidden
        if (tier != DangerTier.CRITICAL) return null
        val last = lastSampleAt ?: return BlockedReason.NotStationaryConfirmed
        if (nowMillis < last || nowMillis - last > maxSampleAgeMillis) {
            return BlockedReason.TelemetryStale
        }
        if (moving) return BlockedReason.Moving
        return if (zeroFrames >= 3) null else BlockedReason.NotStationaryConfirmed
    }

    @Synchronized fun requireAllowed(tier: DangerTier, nowMillis: Long) {
        when (blockReason(tier, nowMillis)) {
            null -> return
            BlockedReason.Forbidden -> throw SecurityException("Forbidden vehicle command")
            BlockedReason.Moving,
            BlockedReason.TelemetryStale,
            BlockedReason.NotStationaryConfirmed,
            BlockedReason.RegistrationRequired,
            -> throw SecurityException("Three fresh stationary speed frames are required")
        }
    }
}
