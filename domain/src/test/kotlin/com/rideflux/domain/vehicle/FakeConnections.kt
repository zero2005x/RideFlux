/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.vehicle

import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.MiRegistrationState
import com.rideflux.domain.connection.ScooterConnection
import com.rideflux.domain.connection.ScooterHandshakeState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.ScooterDevice
import com.rideflux.domain.telemetry.ScooterTelemetry
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** Recording wheel double: every typed call the adapter forwards lands here. */
internal class FakeWheelConnection : WheelConnection {

    override val state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
    override val identity = MutableStateFlow<WheelIdentity?>(null)
    override val capabilities = MutableStateFlow<WheelCapabilities?>(null)
    override val alerts = MutableSharedFlow<WheelAlert>(replay = 1)
    override val speedKmh = MutableStateFlow<Float?>(null)
    override val voltageV = MutableStateFlow<Float?>(null)
    override val batteryPercent = MutableStateFlow<Float?>(null)
    override val currentA = MutableStateFlow<Float?>(null)
    override val mosTemperatureC = MutableStateFlow<Float?>(null)
    override val totalDistanceMetres = MutableStateFlow<Long?>(null)

    val dispatched = mutableListOf<WheelCommand>()
    var outcome: CommandOutcome = CommandOutcome.Success
    var closeCount = 0

    override suspend fun dispatch(command: WheelCommand): CommandOutcome {
        dispatched += command
        return outcome
    }

    override suspend fun close() {
        closeCount++
    }
}

/** Recording scooter double, including the two write paths a wrong-category dispatch must not touch. */
internal class FakeScooterConnection(
    override val device: ScooterDevice = ScooterDevice(ADDRESS, "ES2"),
    override val lockSupported: Boolean = false,
) : ScooterConnection {

    override val state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val telemetry = MutableStateFlow<ScooterTelemetry?>(null)
    override val handshakeState = MutableStateFlow(ScooterHandshakeState.UNBONDED)
    override val registrationState = MutableStateFlow(MiRegistrationState.NOT_REQUIRED)

    var lockCalls = 0
    var unlockCalls = 0
    var closeCount = 0
    var lockOutcome: CommandOutcome = CommandOutcome.Success
    var unlockOutcome: CommandOutcome = CommandOutcome.Success

    override suspend fun start() = Unit

    override suspend fun close() {
        closeCount++
    }

    override suspend fun lock(): CommandOutcome {
        lockCalls++
        return lockOutcome
    }

    override suspend fun unlock(): CommandOutcome {
        unlockCalls++
        return unlockOutcome
    }

    override suspend fun readRegister(register: Int, readLength: Int): ByteArray? = null

    companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:02"
    }
}

internal const val WHEEL_ADDRESS = "AA:BB:CC:DD:EE:01"

internal fun wheelIdentity(address: String = WHEEL_ADDRESS) = WheelIdentity(
    address = address,
    family = WheelFamily.G,
    modelName = "Sherman S",
    serialNumber = "SN-1",
    firmwareVersion = "001.0.58",
)

internal fun allCapabilities() = WheelCapabilities(
    headlight = true,
    horn = true,
    beep = true,
    ledStrip = true,
    decorativeLights = true,
    rideModes = true,
    maxSpeed = true,
    tiltback = true,
    pedalSensitivity = true,
    pedalHorizontal = true,
    calibration = true,
    powerOff = true,
    volume = true,
    playSound = true,
    pinUnlock = true,
    asyncAlerts = true,
)
