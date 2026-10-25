package com.rideflux.protocol.familyscooter

import com.rideflux.domain.command.CommandOutcome
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.connection.ConnectionState
import com.rideflux.domain.connection.ScooterConnection
import com.rideflux.domain.connection.ScooterHandshakeState
import com.rideflux.domain.connection.WheelConnection
import com.rideflux.domain.device.PlevCategory
import com.rideflux.domain.device.ScooterDevice
import com.rideflux.domain.device.WheelDevice
import com.rideflux.domain.repository.DiscoveredWheel
import com.rideflux.domain.repository.PlevConnectionHandle
import com.rideflux.domain.repository.PlevRouteConflictException
import com.rideflux.domain.repository.ScooterRepository
import com.rideflux.domain.repository.WheelRepository
import com.rideflux.domain.telemetry.ScooterTelemetry
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.vehicle.VehicleCommand
import com.rideflux.domain.vehicle.VehicleCommandOutcome
import com.rideflux.domain.vehicle.VehicleConnection
import com.rideflux.domain.vehicle.VehicleReadiness
import com.rideflux.domain.vehicle.VehicleTelemetry
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import com.rideflux.protocol.repository.PlevRepositoryImpl
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PlevRepositoryImplTest {
    @Test fun `unified scan and connection route scooter through injected provider`() = runBlocking {
        val scooter = FakeScooter()
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(listOf(DiscoveredWheel("wheel", "EUC", -40, WheelFamily.G)))
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("scooter must not be sent to wheel repository")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(wheels,
            scooters = flowOf(listOf(scooter.device)),
            connectScooter = { if (it == scooter.device.address) scooter else null })
        val found = repository.scan().first()
        assertTrue(found[0] is WheelDevice)
        assertEquals(scooter.device, found[1])
        val handle = repository.connect(scooter.device.address)
        assertTrue(handle is PlevConnectionHandle.Scooter)
        assertEquals(scooter.device.address, handle.address)
        handle.close()
        assertTrue(scooter.closed)
    }

    @Test fun `discovered scooter routes directly and connection failure never falls back to wheel`() = runBlocking {
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("must not open wheel transport for a scooter")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val scooters = object : ScooterRepository {
            override fun scan() = flowOf(emptyList<ScooterDevice>())
            override fun isDiscovered(address: String) = address == "scooter"
            override suspend fun connect(address: String): ScooterConnection =
                throw IllegalStateException("Scooter profile unavailable")
            override fun activeConnections(): Flow<Map<String, ScooterConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(wheels, scooters)
        val failure = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { repository.connect("scooter") }
        }
        assertEquals("Scooter profile unavailable", failure.message)
    }

    @Test fun `a persisted scooter category routes without any process scan`() = runBlocking {
        val scooter = FakeScooter()
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("saved scooter must not call wheel connect")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(
            wheels,
            connectScooter = { if (it == scooter.device.address) scooter else null },
        )

        val handle = repository.connect(scooter.device.address, PlevCategory.SCOOTER)
        assertTrue(handle is PlevConnectionHandle.Scooter)
        handle.close()
    }

    @Test fun `a saved scooter that discovery saw as a wheel fails closed`() = runBlocking {
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(listOf(DiscoveredWheel("address", "EUC", -40, WheelFamily.G)))
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("conflict must not open wheel")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(wheels)
        repository.scan().first()

        val failure = assertThrows(PlevRouteConflictException::class.java) {
            kotlinx.coroutines.runBlocking {
                repository.connect("address", PlevCategory.SCOOTER)
            }
        }
        assertEquals(PlevCategory.SCOOTER, failure.requestedCategory)
    }

    @Test fun `a saved wheel that discovery saw as a scooter fails closed`() = runBlocking {
        val scooter = FakeScooter()
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("conflict must not open wheel")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(
            wheels,
            scooters = flowOf(listOf(scooter.device)),
            connectScooter = { scooter },
        )
        repository.scan().first()

        val failure = assertThrows(PlevRouteConflictException::class.java) {
            kotlinx.coroutines.runBlocking {
                repository.connect(scooter.device.address, PlevCategory.WHEEL)
            }
        }
        assertEquals(PlevCategory.WHEEL, failure.requestedCategory)
    }

    @Test fun `a persisted scooter transport hint is forwarded only to the scooter provider`() = runBlocking {
        val scooter = FakeScooter()
        val hints = mutableListOf<String?>()
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("hinted scooter must not open wheel transport")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(
            wheels,
            scooters = flowOf(listOf(scooter.device)),
            connectScooterWithModel = { _, hint ->
                hints += hint
                scooter
            },
        )
        repository.scan().first()
        val handle = repository.connect(scooter.device.address, PlevCategory.SCOOTER, modelHint = "ES2")
        assertTrue(handle is PlevConnectionHandle.Scooter)
        assertEquals(listOf<String?>("ES2"), hints)
        handle.close()
    }

    @Test fun `a connected wheel handle owns one release and exposes the common surface`() = runBlocking {
        val wheel = FakeWheel()
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection = wheel
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(wheels)

        val handle = repository.connect("wheel-1")

        assertEquals(PlevCategory.WHEEL, handle.connection.category)
        assertEquals("wheel-1", handle.connection.address)
        assertEquals(VehicleReadiness.Ready, handle.connection.readiness.value)
        assertEquals(
            VehicleTelemetry.Unavailable(PlevCategory.WHEEL),
            handle.connection.telemetry.value,
        )
        assertTrue(handle.connection is VehicleConnection.Wheel)

        handle.close()
        handle.close()
        handle.connection.close()
        assertEquals("one handle owns exactly one reference", 1, wheel.closeCount)
    }

    @Test fun `live handles are borrowed so an observer cannot close the owner's session`() = runBlocking {
        val wheel = FakeWheel()
        val scooter = FakeScooter()
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("observers must not reconnect")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(mapOf("wheel-1" to wheel))
        }
        val repository = PlevRepositoryImpl(
            wheels,
            activeScooters = flowOf(mapOf(scooter.device.address to scooter)),
        )

        val live = repository.activeConnections().first()
        val borrowedWheel = requireNotNull(live["wheel-1"])
        val borrowedScooter = requireNotNull(live[scooter.device.address])

        assertEquals(PlevCategory.WHEEL, borrowedWheel.connection.category)
        assertEquals(PlevCategory.SCOOTER, borrowedScooter.connection.category)

        borrowedWheel.close()
        borrowedScooter.close()
        borrowedWheel.connection.close()
        borrowedScooter.connection.close()

        assertEquals("an observer must not release the wheel session", 0, wheel.closeCount)
        assertEquals("an observer must not release the scooter session", 0, scooter.closeCount)
    }

    @Test fun `a scooter handle rejects a wheel command and writes nothing`() = runBlocking {
        val scooter = FakeScooter()
        val wheels = object : WheelRepository {
            override fun scan() = flowOf(emptyList<DiscoveredWheel>())
            override suspend fun connect(address: String, expectedFamily: WheelFamily?): WheelConnection =
                error("a scooter must not open a wheel transport")
            override fun activeConnections(): Flow<Map<String, WheelConnection>> = flowOf(emptyMap())
        }
        val repository = PlevRepositoryImpl(wheels, connectScooter = { scooter })
        val handle = repository.connect(scooter.device.address, PlevCategory.SCOOTER)

        val command = VehicleCommand.Wheel(WheelCommand.Beep)
        val outcome = handle.connection.dispatch(command)

        assertEquals(VehicleCommandOutcome.Unsupported(command), outcome)
        assertEquals(0, scooter.lockCalls)
        assertEquals(0, scooter.unlockCalls)
        assertEquals(VehicleCommandOutcome.Success, handle.connection.dispatch(VehicleCommand.Scooter.Lock))
        assertEquals(1, scooter.lockCalls)
        handle.close()
    }

    private class FakeWheel : WheelConnection {
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
        override val telemetry = MutableStateFlow(WheelTelemetry.EMPTY)
        override val identity = MutableStateFlow<WheelIdentity?>(null)
        override val capabilities = MutableStateFlow<WheelCapabilities?>(null)
        override val alerts = MutableSharedFlow<WheelAlert>()
        override val speedKmh = MutableStateFlow<Float?>(null)
        override val voltageV = MutableStateFlow<Float?>(null)
        override val batteryPercent = MutableStateFlow<Float?>(null)
        override val currentA = MutableStateFlow<Float?>(null)
        override val mosTemperatureC = MutableStateFlow<Float?>(null)
        override val totalDistanceMetres = MutableStateFlow<Long?>(null)
        var closeCount = 0
        override suspend fun dispatch(command: WheelCommand): CommandOutcome =
            CommandOutcome.Success
        override suspend fun close() { closeCount++ }
    }

    private class FakeScooter : ScooterConnection {
        override val device = ScooterDevice("scooter", "ES2")
        override val state = MutableStateFlow<ConnectionState>(ConnectionState.Ready)
        override val telemetry = MutableStateFlow<ScooterTelemetry?>(null)
        override val handshakeState = MutableStateFlow(ScooterHandshakeState.READY_FOR_TELEMETRY)
        var closed = false
        var closeCount = 0
        var lockCalls = 0
        var unlockCalls = 0
        override suspend fun start() = Unit
        override suspend fun close() { closed = true; closeCount++ }
        override suspend fun lock(): CommandOutcome { lockCalls++; return CommandOutcome.Success }
        override suspend fun unlock(): CommandOutcome { unlockCalls++; return CommandOutcome.Success }
        override suspend fun readRegister(register: Int, readLength: Int): ByteArray? = null
    }
}
