/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.codec

import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.telemetry.BmsFrame
import com.rideflux.domain.telemetry.TelemetryField
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import com.rideflux.domain.wheel.WheelSupport

/**
 * Discrete output of [WheelCodec.decode], one per logical frame (or
 * per distinct semantic event inside a frame).
 *
 * Codecs are expected to be *pure*: `decode` receives bytes and
 * returns a list of events. Any stateful buffering (e.g. a GATT
 * reassembly window spanning notifications, or Family-V
 * word-swap state) is retained via the `mutable` state instance that
 * the [com.rideflux.domain.connection.WheelConnection] passes into
 * the codec on each call — see [WheelCodec.newState].
 */
sealed class DecodeEvent {

    /**
     * The codec has produced a newer view of the telemetry snapshot.
     * The connection merges this delta into its `StateFlow`.
     *
     * Null fields in [snapshot] are partial updates. [invalidated] names fields
     * whose previous value must be cleared because it is no longer evidence.
     *
     * [freshSpeed] is true only when [snapshot]'s speed was decoded from the
     * frame that produced this event. A speed carried over from an earlier
     * frame for display leaves it false, and the motion interlock ignores it:
     * one measured sample must never count as several, nor stay fresh after
     * the speed frames stop. False is the default so a codec that does not
     * say otherwise cannot unlock a critical command.
     */
    data class TelemetryUpdate(
        val snapshot: WheelTelemetry,
        val invalidated: Set<TelemetryField> = emptySet(),
        val freshSpeed: Boolean = false,
    ) : DecodeEvent()

    /** Uninterpreted BMS bytes; never a fresh speed reading or identification evidence. */
    data class RawBmsFrame(val frame: BmsFrame.Raw) : DecodeEvent()

    /** The codec detected an asynchronous alert record. */
    data class Alert(val alert: WheelAlert) : DecodeEvent()

    /**
     * Identification-handshake frame decoded; [identity] / [capabilities]
     * now describe the device. Emitted exactly once per handshake.
     *
     * [support] is the codec's evidence statement for this session. It is
     * `null` only for codecs that have not adopted the support contract yet;
     * consumers must then fall back to the legacy "capabilities only" view.
     * An Inmotion I2 session whose model/firmware is not established publishes
     * a limited [WheelSupport] together with all-false capabilities, because a
     * `Ready` connection is not a full-support statement.
     */
    data class Identified(
        val identity: WheelIdentity,
        val capabilities: WheelCapabilities,
        val support: WheelSupport? = null,
    ) : DecodeEvent()

    /** Codec-level protocol error (checksum storm, bad LEN, etc.). */
    data class Malformed(val reason: String, val offendingBytes: ByteArray?) : DecodeEvent() {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Malformed) return false
            return reason == other.reason &&
                (offendingBytes?.contentEquals(other.offendingBytes) ?: (other.offendingBytes == null))
        }
        override fun hashCode(): Int = 31 * reason.hashCode() + (offendingBytes?.contentHashCode() ?: 0)
    }
}

/**
 * Per-family encoder / decoder. A concrete codec wraps the
 * `:data:protocol` family module (e.g. `com.rideflux.protocol.familyi2`)
 * and nothing else.
 *
 * Codecs are **stateless objects**; per-connection state (reassembly
 * buffer, XOR keystream, last-seen telemetry snapshot for delta
 * merging) is held by an opaque [State] allocated by
 * [newState] and passed back into every [decode] / [encode] call.
 * This lets a single codec instance serve many concurrent
 * connections and makes testing trivial.
 */
interface WheelCodec {

    /** Family this codec serves. */
    val family: WheelFamily

    /**
     * Opaque per-connection state. Each concrete codec defines a
     * subtype with its own fields; consumers treat it as opaque.
     *
     * NOT thread-safe: the caller must serialize all decode/encode/
     * keepAliveFrames calls on the same [State] (e.g. a single-threaded
     * dispatcher or a Mutex); concurrent calls race on the internal
     * reassembly buffers and can corrupt parsing state.
     */
    interface State

    /** Allocate fresh per-connection state. Pure factory; never I/O. */
    fun newState(): State

    /**
     * Produce the bootstrap byte sequence(s) that
     * [com.rideflux.domain.connection.WheelConnection] must write to
     * the device after GATT link-up to kick off the family's §9
     * identification handshake. May be empty for families that
     * auto-advertise.
     */
    fun handshakeFrames(state: State): List<ByteArray>

    /**
     * Parse [bytes] (one raw BLE chunk) into zero or more
     * [DecodeEvent]s. [state] is mutated in place and retained
     * between calls by the caller.
     *
     * Must NOT throw for malformed input; protocol errors must be
     * reported as [DecodeEvent.Malformed] so the connection can keep
     * running.
     *
     * Callers must invoke [decodeSafely] rather than this method
     * directly: it converts any escaping exception into a
     * [DecodeEvent.Malformed] so that a single bad frame can never tear
     * down the GATT session.
     */
    fun decode(state: State, bytes: ByteArray): List<DecodeEvent>

    /**
     * [decode] with the "must not throw" guarantee made structural
     * rather than documentary.
     *
     * Implementations are still expected to be fail-soft, but wire data
     * is untrusted and a missed bounds check must degrade to a
     * [DecodeEvent.Malformed] event, not an exception on the BLE
     * callback path. [CancellationException] is not caught here because
     * [decode] is non-suspending and must never observe one.
     */
    fun decodeSafely(state: State, bytes: ByteArray): List<DecodeEvent> =
        try {
            decode(state, bytes)
        } catch (e: Exception) {
            listOf(
                DecodeEvent.Malformed(
                    reason = "codec threw ${e.javaClass.simpleName}: ${e.message}",
                    offendingBytes = bytes,
                ),
            )
        }

    /**
     * Receive-path counters and the last identification result for this
     * session, or `null` when the codec does not keep them.
     *
     * This is the evidence a rider exports when a wheel connects but no tab
     * shows data: how many notifications arrived, how many became frames, how
     * many were rejected and for which reason. It is not telemetry and must
     * never carry a pairing token, key or full Bluetooth address — see
     * [WheelRxDiagnostics].
     *
     * Default is `null` so a codec that has not adopted the counters does not
     * have to invent them, and so the connection layer can treat "no counters"
     * as "nothing to report" rather than as zero traffic.
     */
    fun diagnostics(state: State): WheelRxDiagnostics? = null

    /**
     * Serialise [command] into one or more write frames. Returns an
     * empty list iff the command is unsupported by this family —
     * callers translate that into
     * [com.rideflux.domain.command.CommandOutcome.Unsupported].
     */
    fun encode(state: State, command: WheelCommand): List<ByteArray>

    /**
     * Keep-alive frame(s) the connection should emit periodically
     * (e.g. I2 25 ms ping, N2 session-key refresh), together with
     * the cadence. Empty list means "no keep-alive required".
     */
    fun keepAliveFrames(state: State): List<ByteArray> = emptyList()

    /**
     * Desired keep-alive period in milliseconds; ignored if
     * [keepAliveFrames] is empty.
     *
     * A non-empty frame list REQUIRES a strictly positive period —
     * `0L` here means "no keep-alive", never "send as fast as
     * possible". Use [keepAliveSpec] rather than reading this pair
     * directly; it validates the combination so a codec that overrides
     * only one of the two cannot make the connection layer busy-loop.
     */
    val keepAlivePeriodMillis: Long get() = 0L

    /**
     * Validated keep-alive configuration, or `null` when this family
     * needs no keep-alive.
     *
     * Connection layers must use this instead of pairing
     * [keepAliveFrames] with [keepAlivePeriodMillis] themselves.
     */
    fun keepAliveSpec(state: State): KeepAliveSpec? {
        val frames = keepAliveFrames(state)
        if (frames.isEmpty()) return null
        val period = keepAlivePeriodMillis
        require(period > 0L) {
            "${this::class.java.simpleName} returns ${frames.size} keep-alive " +
                "frame(s) but keepAlivePeriodMillis is $period; a non-empty " +
                "frame list requires a positive period"
        }
        return KeepAliveSpec(frames = frames, periodMillis = period)
    }

    /** A non-empty keep-alive frame list paired with a positive cadence. */
    data class KeepAliveSpec(
        val frames: List<ByteArray>,
        val periodMillis: Long,
    ) {
        init {
            require(frames.isNotEmpty()) { "frames must not be empty" }
            require(periodMillis > 0L) { "periodMillis must be > 0" }
        }
    }
}

/**
 * Chooses the right [WheelCodec] for a discovered device.
 *
 * The factory is implemented in `:data:ble` (where GATT UUIDs can be
 * inspected) and in `:data:protocol` it is a simple family→codec map.
 * This split lets the domain layer stay free of BLE types while
 * still owning the selection contract.
 */
interface WheelCodecFactory {
    /** Direct lookup once the family is already known. */
    fun forFamily(family: WheelFamily): WheelCodec

    /**
     * Heuristic lookup from the advertised GATT service UUIDs. The
     * `:data:ble` layer calls this during discovery to decide which
     * family's handshake to run. Returns `null` if no family claims
     * the advertised UUID set.
     */
    fun inferFromGattServiceUuids(uuids: Set<String>): WheelFamily?
}
