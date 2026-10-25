/*
 * Copyright (C) 2026 RideFlux project contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.app.recording

import com.rideflux.core.location.TripLocation
import com.rideflux.core.location.TripLocationSource
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.ride.Trip
import com.rideflux.domain.ride.TripEndReason
import com.rideflux.domain.ride.TripRepository
import com.rideflux.domain.ride.TripSample
import com.rideflux.domain.ride.TripVehicleCategory
import com.rideflux.domain.ride.toTripVehicleCategory
import com.rideflux.domain.wheel.WheelFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Owns every resource from connection acquisition through database finalization. */
internal class RecordingSession(
    private val wheels: WheelRepository,
    private val trips: TripRepository,
    private val locations: TripLocationSource,
    private val state: MutableStateFlow<RecordingUiState>,
    private val onError: (Throwable) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onEvent: (String) -> Unit = {},
    /**
     * Why the current stop was requested, when the caller asked for something
     * more specific than "the rider stopped". Read once, at finalization, so a
     * request that arrives while the session is already ending cannot rewrite a
     * trip that is already closed. See `RecordingService.stopForSwitch`.
     */
    private val requestedEndReason: () -> TripEndReason? = { null },
) {
    suspend fun record(
        address: String,
        family: WheelFamily?,
        category: PlevCategory = PlevCategory.WHEEL,
    ) = supervisorScope {
        // A battery management system reports its cells, not a ride. Refuse it
        // before a handle is opened or a row exists: "a BMS never starts a trip"
        // is enforced here, at the only place trips are created.
        val vehicleCategory = category.toTripVehicleCategory()
        if (vehicleCategory == null) {
            event(Event.BLOCKED_BMS)
            return@supervisorScope
        }
        var connection: WheelConnection? = null
        var locationJob: Job? = null
        var trip: Trip? = null
        val statistics = TripStatisticsAccumulator()
        val latestLocation = MutableStateFlow<TripLocation?>(null)
        var locationGranted = false
        var stopReason = StopReason.CANCELLED
        // Why the in-progress telemetry pause started, which is what a silence
        // timeout has to be attributed to. Cleared on every resumption.
        var pauseEndReason: TripEndReason? = null
        try {
            connection = wheels.connect(address, family)
            locationGranted = locations.hasPermission()
            if (locationGranted) {
                locationJob = launch {
                    try {
                        locations.locations().collect { latestLocation.value = it }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        latestLocation.value = null
                        onError(error)
                    }
                }
            }
            val initial = Trip(
                wheelAddress = address,
                wheelModel = connection.identity.value?.modelName,
                startedAtMillis = clock(),
                startBatteryPercent = connection.telemetry.value.batteryPercent,
                vehicleCategory = vehicleCategory,
            )
            trip = initial.copy(id = trips.createTrip(initial))
            state.value = RecordingUiState(true, trip.id, locationPermissionGranted = locationGranted)
            event(Event.STARTED)
            var idleSeconds = 0
            var missingSince: Long? = null
            while (true) {
                val connectionState = connection.state.value
                // Failed handles cannot recover without a new connection coordinator.
                if (connectionState is ConnectionState.Failed) {
                    stopReason = "${StopReason.CONNECTION_FAILED_PREFIX}${connectionState.reason}"
                    break
                }
                val now = clock()
                val telemetry = connection.telemetry.value
                val fresh = connectionState == ConnectionState.Ready && telemetry.timestampMillis > 0L &&
                    now - telemetry.timestampMillis in 0L..TELEMETRY_MAX_AGE_MILLIS
                if (!fresh) {
                    val elapsed = elapsedClock()
                    val since = missingSince ?: elapsed.also {
                        missingSince = it
                        pauseEndReason = if (connectionState == ConnectionState.Ready) {
                            TripEndReason.STALE
                        } else {
                            TripEndReason.DISCONNECT
                        }
                        event("paused_${if (connectionState == ConnectionState.Ready) "stale_telemetry" else "connection_not_ready"}")
                    }
                    statistics.breakInterval()
                    idleSeconds = 0
                    if (elapsed - since >= SILENCE_GRACE_MILLIS) {
                        stopReason = StopReason.SILENCE_TIMEOUT
                        break
                    }
                    delay(SAMPLE_INTERVAL_MILLIS)
                    continue
                }
                if (missingSince != null) event(Event.RESUMED)
                missingSince = null
                // The dropout recovered: the next pause is a new one, with its
                // own cause, and no resumption can become an end reason.
                pauseEndReason = null
                val location = latestLocation.value?.takeIf {
                    now - it.timestampMillis in 0L..LOCATION_MAX_AGE_MILLIS
                }
                val sample = TripSample(
                    tripId = trip.id,
                    timestampMillis = now,
                    speedKmh = telemetry.speedKmh?.let(::abs),
                    voltageV = telemetry.voltageV,
                    currentA = telemetry.currentA,
                    batteryPercent = telemetry.batteryPercent,
                    pwmPercent = telemetry.pwmPercent?.let(::abs),
                    mosTemperatureC = telemetry.mosTemperatureC,
                    latitudeDeg = location?.latitudeDeg,
                    longitudeDeg = location?.longitudeDeg,
                    altitudeM = location?.altitudeM,
                )
                trips.appendSample(sample)
                state.value = state.value.copy(
                    statistics = statistics.add(telemetry, now),
                    samples = (state.value.samples + sample).takeLast(LIVE_SAMPLE_LIMIT),
                )
                val speed = telemetry.speedKmh?.takeIf(Float::isFinite)?.let(::abs)
                idleSeconds = if (speed != null && speed < 1f) idleSeconds + 1 else 0
                if (idleSeconds >= IDLE_STOP_SECONDS) {
                    stopReason = StopReason.IDLE_TIMEOUT
                    break
                }
                delay(SAMPLE_INTERVAL_MILLIS)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            stopReason = StopReason.SESSION_ERROR
            onError(error)
        } finally {
            // Read before awaiting anything: the request describes *this* stop.
            val endReason = endReasonFor(stopReason, pauseEndReason)
            event("ending_$stopReason")
            withContext(NonCancellable) {
                try {
                    locationJob?.cancelAndJoin()
                    trip?.let { persisted ->
                        val stats = statistics.snapshot()
                        trips.finishTrip(
                            persisted.copy(
                                // Identification can finish after the row was
                                // created; the model belongs to the trip either
                                // way, so take the late one rather than leaving a
                                // stored trip without a vehicle name.
                                wheelModel = persisted.wheelModel
                                    ?: connection?.identity?.value?.modelName,
                                endedAtMillis = clock(),
                                distanceMetres = stats.distanceMetres,
                                durationSeconds = stats.durationSeconds,
                                maxSpeedKmh = stats.maxSpeedKmh,
                                avgSpeedKmh = stats.avgSpeedKmh,
                                startBatteryPercent = stats.startBatteryPercent ?: persisted.startBatteryPercent,
                                endBatteryPercent = stats.endBatteryPercent,
                                maxPwmPercent = stats.maxPwmPercent,
                                maxMosTemperatureC = stats.maxMosTemperatureC,
                                endReason = endReason,
                            ),
                        )
                    }
                } catch (error: Exception) {
                    onError(error)
                } finally {
                    try {
                        connection?.close()
                    } catch (error: Exception) {
                        onError(error)
                    } finally {
                        state.value = RecordingUiState(locationPermissionGranted = locationGranted)
                    }
                }
            }
        }
    }

    /**
     * Map the recorder's internal stop states onto the rider-facing reasons.
     *
     * Every path that can end a trip passes through here, so this `when` is the
     * single place a new internal state has to be classified. `null` is returned
     * only for an unexpected internal failure, which belongs to none of the six
     * reasons and is shown as a placeholder rather than mislabelled.
     */
    private fun endReasonFor(stopReason: String, pauseEndReason: TripEndReason?): TripEndReason? =
        when {
            stopReason == StopReason.CANCELLED -> requestedEndReason() ?: TripEndReason.USER
            stopReason == StopReason.IDLE_TIMEOUT -> TripEndReason.IDLE
            // A silence timeout is the telemetry pause that outlived the grace
            // window; the pause already knows whether the link was up.
            stopReason == StopReason.SILENCE_TIMEOUT -> pauseEndReason
            stopReason.startsWith(StopReason.CONNECTION_FAILED_PREFIX) -> TripEndReason.DISCONNECT
            else -> null
        }

    private fun event(message: String) {
        // Diagnostics must never prevent trip finalization or resource release.
        runCatching { onEvent(message) }
    }

    private object StopReason {
        const val CANCELLED = "cancelled"
        const val IDLE_TIMEOUT = "idle_timeout"
        const val SILENCE_TIMEOUT = "silence_timeout"
        const val CONNECTION_FAILED_PREFIX = "connection_failed_"
        const val SESSION_ERROR = "session_error"
    }

    private object Event {
        const val STARTED = "started"
        const val RESUMED = "resumed"
        const val BLOCKED_BMS = "blocked_bms"
    }

    private companion object {
        const val SAMPLE_INTERVAL_MILLIS = 1_000L
        const val TELEMETRY_MAX_AGE_MILLIS = 3_000L
        const val SILENCE_GRACE_MILLIS = 30_000L
        const val LOCATION_MAX_AGE_MILLIS = 10_000L
        const val IDLE_STOP_SECONDS = 120
        const val LIVE_SAMPLE_LIMIT = 10_800
    }
}
