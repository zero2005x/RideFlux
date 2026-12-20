/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.protocol.familyv

import com.rideflux.domain.codec.DecodeEvent
import com.rideflux.domain.codec.WheelCodec
import com.rideflux.domain.command.WheelCommand
import com.rideflux.domain.codec.WheelRxDiagnostics
import com.rideflux.domain.telemetry.ChargingState
import com.rideflux.domain.telemetry.WheelAlert
import com.rideflux.domain.telemetry.WheelTelemetry
import com.rideflux.domain.wheel.WheelCapabilities
import com.rideflux.domain.wheel.WheelControlContract
import com.rideflux.domain.wheel.WheelFamily
import com.rideflux.domain.wheel.WheelIdentity
import com.rideflux.domain.wheel.WheelIdentityEvidence
import com.rideflux.domain.wheel.WheelSupport
import com.rideflux.domain.wheel.WheelTelemetryCoverage

/**
 * [WheelCodec] adapter for Family V (Veteran — Sherman, Abrams, …).
 *
 * Family V auto-advertises telemetry frames with no handshake, so
 * [handshakeFrames] is empty. The Veteran spec does not define any
 * host-to-device commands, so every [WheelCommand] returns an empty
 * list.
 *
 * [profile] determines the initial wire layout (legacy vs modern Nosfet).
 * When constructed with the default [VeteranProtocolProfile.LEGACY], the codec
 * safely auto-latches to [VeteranProtocolProfile.MODERN_NOSFET] once wire bytes
 * evaluate to verified Nosfet hardware codes ("5010" for Apex, "5020" for Aero).
 * For unverified or legacy hardware codes, the codec remains in its safe initial
 * profile to prevent misinterpreting wire fields. Callers can also supply
 * [VeteranProtocolProfile.MODERN_NOSFET] explicitly.
 *
 * ### The support statement
 * A `Ready` connection is not a claim that a model is supported, so
 * [DecodeEvent.Identified] carries a [WheelSupport]:
 *
 *  * a recognised hardware code publishes [WheelIdentityEvidence.MODEL_AND_FIRMWARE]
 *    with the model layout implemented;
 *  * an uncatalogued code publishes [WheelIdentityEvidence.FAMILY_ONLY] with
 *    `reason = "model-unknown"` and the raw code in [WheelSupport.detail], so the
 *    rider sees a translated "model not recognised" notice instead of empty tabs
 *    and controls that silently do nothing;
 *  * the control contract is **always** [WheelControlContract.NONE], because no
 *    Veteran command has ever been confirmed accepted by a wheel. That keeps
 *    [WheelSupport.isLimited] true for every Veteran session, which is the
 *    honest state and is what makes the UI label the controls unsupported
 *    instead of offering them.
 *
 * ### Diagnostics
 * [diagnostics] counts notifications, accepted frames and rejections by reason
 * (length / CRC / magic), plus how many accepted frames carried an uncatalogued
 * code, plus a one-line description of the last identification result. It is the
 * evidence a rider can export from Settings when a wheel connects but shows no
 * data, and it carries no address, token or key.
 */
class VeteranWheelCodec(
    private val deviceAddress: String = "",
    private val profile: VeteranProtocolProfile = VeteranProtocolProfile.UNKNOWN,
    private val seriesCells: () -> Int? = { null },
) : WheelCodec {

    override val family: WheelFamily = WheelFamily.V

    class VeteranState internal constructor(
        internal var effectiveProfile: VeteranProtocolProfile = VeteranProtocolProfile.UNKNOWN,
    ) : WheelCodec.State {
        internal val buffer: ArrayList<Byte> = ArrayList(64)
        internal var last: WheelTelemetry = WheelTelemetry.EMPTY
        internal var identified: Boolean = false
        /** Latches once a CRC frame has been observed (§3.3). */
        internal var expectCrcAlways: Boolean = false
        internal var previousSpeedAlertActive: Boolean = false
        internal var hasSpeedAlertBaseline: Boolean = false

        // ---- receive-path counters (see VeteranWheelCodec.diagnostics) ----
        internal var notifications: Long = 0
        internal var decodedFrames: Long = 0
        internal var rejectedByLength: Long = 0
        internal var rejectedByCrc: Long = 0
        internal var rejectedByMagic: Long = 0
        internal var incomplete: Long = 0
        internal var unknownModelFrames: Long = 0
        internal var lastIdentification: String? = null
    }

    override fun newState(): WheelCodec.State = VeteranState(effectiveProfile = profile)

    override fun handshakeFrames(state: WheelCodec.State): List<ByteArray> = emptyList()

    override fun diagnostics(state: WheelCodec.State): WheelRxDiagnostics? {
        val s = state as? VeteranState ?: return null
        return WheelRxDiagnostics(
            notifications = s.notifications,
            decodedFrames = s.decodedFrames,
            rejectedByLength = s.rejectedByLength,
            rejectedByCrc = s.rejectedByCrc,
            rejectedByMagic = s.rejectedByMagic,
            incomplete = s.incomplete,
            unknownModelFrames = s.unknownModelFrames,
            lastIdentification = s.lastIdentification,
        )
    }

    override fun decode(state: WheelCodec.State, bytes: ByteArray): List<DecodeEvent> {
        val s = state as? VeteranState
            ?: error("VeteranWheelCodec requires VeteranState, got ${state::class.simpleName}")
        val events = ArrayList<DecodeEvent>()
        // One BLE notification, whether or not it completes a frame. A session
        // whose notifications stay at zero never received bytes at all, which is
        // a different failure from "the bytes were rejected".
        s.notifications++
        for (b in bytes) {
            if (s.buffer.size >= MAX_FRAME_BUFFER_SIZE) {
                s.buffer.clear()
                events.add(
                    DecodeEvent.Malformed(
                        reason = "Veteran: frame buffer overflow; resynchronising",
                        offendingBytes = null,
                    ),
                )
            }
            s.buffer.add(b)
        }
        var progress = true
        while (progress && s.buffer.isNotEmpty()) {
            progress = false
            val wire = ByteArray(s.buffer.size) { s.buffer[it] }

            when (val r = VeteranDecoder.decode(wire, offset = 0, expectCrcAlways = s.expectCrcAlways, profile = s.effectiveProfile)) {
                is VeteranDecoder.DecodeResult.Ok -> {
                    var frame = r.frame

                    // Frame is now fully validated (framing, declared length, and CRC32 all verified).
                    // Only on a verified frame may we resolve an initial UNKNOWN profile.
                    // TooShort, BadCrc, length mismatches or resyncs NEVER alter the profile.
                    if (s.effectiveProfile == VeteranProtocolProfile.UNKNOWN || s.effectiveProfile == VeteranProtocolProfile.LEGACY) {
                        val modernKey = frame.modernHardwareKeyCandidate
                        val legacyKey = frame.legacyHardwareKeyCandidate
                        if (modernKey == "5010" || modernKey == "5020") {
                            s.effectiveProfile = VeteranProtocolProfile.MODERN_NOSFET
                            val redecoded = VeteranDecoder.decode(wire, offset = 0, expectCrcAlways = s.expectCrcAlways, profile = VeteranProtocolProfile.MODERN_NOSFET)
                            if (redecoded is VeteranDecoder.DecodeResult.Ok) {
                                frame = redecoded.frame
                            }
                        } else {
                            val legacyModel = VeteranModelRegistry.lookup(legacyKey)
                            if (legacyModel != null && !legacyModel.isFirmwareSentinel) {
                                s.effectiveProfile = VeteranProtocolProfile.LEGACY
                                val redecoded = VeteranDecoder.decode(wire, offset = 0, expectCrcAlways = s.expectCrcAlways, profile = VeteranProtocolProfile.LEGACY)
                                if (redecoded is VeteranDecoder.DecodeResult.Ok) {
                                    frame = redecoded.frame
                                }
                            }
                        }
                    }

                    repeat(r.consumedBytes) { s.buffer.removeAt(0) }
                    if (frame.crc32Present) s.expectCrcAlways = true

                    val model = frame.hardwareKey?.let { VeteranModelRegistry.lookup(it) }
                    // The code the wheel actually sent, whether or not it is in the
                    // table. Under an unresolved profile `hardwareKey` is null by
                    // design, so fall back to the always-readable legacy candidate:
                    // without it an uncatalogued wheel leaves no trace of its code in
                    // a bug report.
                    val rawCode = frame.hardwareKey
                        ?: frame.legacyHardwareKeyCandidate.takeIf { it != UNKNOWN_CODE }
                    if (model == null) s.unknownModelFrames++
                    s.decodedFrames++
                    s.lastIdentification = identificationLine(frame, model, rawCode, s.effectiveProfile)

                    val modelName = when (s.effectiveProfile) {
                        VeteranProtocolProfile.MODERN_NOSFET -> {
                            when {
                                model != null -> "Nosfet ${model.name}"
                                !frame.hardwareKey.isNullOrBlank() -> "Nosfet (${frame.hardwareKey})"
                                else -> "Nosfet"
                            }
                        }
                        VeteranProtocolProfile.LEGACY -> model?.name ?: "Veteran"
                        VeteranProtocolProfile.UNKNOWN -> "Veteran"
                    }

                    if (!s.identified) {
                        s.identified = true
                        events.add(
                            DecodeEvent.Identified(
                                identity = WheelIdentity(
                                    address = deviceAddress,
                                    family = WheelFamily.V,
                                    modelName = modelName,
                                    firmwareVersion = frame.firmwareVersionString,
                                ),
                                capabilities = DEFAULT_CAPABILITIES,
                                support = supportFor(model, rawCode, frame.firmwareVersionString),
                            ),
                        )
                    }

                    val soc = VeteranModelRegistry.stateOfCharge(
                        hardwareCode = frame.hardwareKey,
                        packCentiVolts = frame.voltageHundredthsV,
                        userSeriesCells = seriesCells(),
                    )

                    val now = System.currentTimeMillis()
                    val merged = s.last.copy(
                        timestampMillis = now,
                        voltageV = frame.voltageVolts.toFloat(),
                        speedKmh = frame.speedKmh.toFloat(),
                        tripDistanceMetres = frame.tripMeters.toInt(),
                        totalDistanceMetres = frame.totalMeters,
                        // Power train: offset 16 is motor phase current.
                        // In modern Nosfet: /10. In legacy: /100. In UNKNOWN: null.
                        // Pack current `currentA` remains null (project rule 2, no arbitration).
                        phaseCurrentA = frame.phaseCurrentAmps?.toFloat(),
                        mosTemperatureC = frame.temperatureCelsius.toFloat(),
                        pwmPercent = frame.hardwarePwmPercent?.toFloat(),
                        pitchAngleDegrees = frame.pitchAngleDegrees.toFloat(),
                        batteryPercent = soc?.toFloat(),
                        // Ride modes: pedalsMode is read, but integer-to-mode mapping is unverified
                        // and command dispatch is strictly read-only, so `rideMode` remains null.
                        chargingState = when (frame.chargeStatus) {
                            VeteranFrame.ChargeStatus.IDLE -> ChargingState.NOT_CONNECTED
                            VeteranFrame.ChargeStatus.CHARGING -> ChargingState.CHARGING
                            VeteranFrame.ChargeStatus.FULLY_CHARGED -> ChargingState.FULLY_CHARGED
                            is VeteranFrame.ChargeStatus.RESERVED, null -> null
                        },
                    )
                    s.last = merged
                    events.add(DecodeEvent.TelemetryUpdate(merged, freshSpeed = true))

                    // Speed-alert transition → TiltBack.
                    val alertActive = frame.speedAlertTenthsKmh > 0 &&
                        frame.speedTenthsKmh >= frame.speedAlertTenthsKmh
                    if (s.hasSpeedAlertBaseline && alertActive && !s.previousSpeedAlertActive) {
                        events.add(
                            DecodeEvent.Alert(
                                WheelAlert.TiltBack(
                                    timestampMillis = now,
                                    speedKmh = r.frame.speedKmh.toFloat(),
                                    limit = r.frame.speedTiltbackKmh.toFloat(),
                                ),
                            ),
                        )
                    }
                    s.previousSpeedAlertActive = alertActive
                    s.hasSpeedAlertBaseline = true

                    progress = true
                }
                is VeteranDecoder.DecodeResult.Fail -> {
                    val error = r.error
                    if (error is VeteranDecoder.DecodeError.TooShort) {
                        // Need more bytes; stop looping. Not an error, so it is counted
                        // separately from a rejection and emits no event.
                        s.incomplete++
                    } else {
                        when (error) {
                            is VeteranDecoder.DecodeError.BadCrc -> s.rejectedByCrc++
                            is VeteranDecoder.DecodeError.LengthMismatch -> s.rejectedByLength++
                            else -> s.rejectedByMagic++
                        }
                        // Resync one byte at a time.
                        s.buffer.removeAt(0)
                        events.add(
                            DecodeEvent.Malformed(
                                reason = "Veteran: $error",
                                offendingBytes = null,
                            ),
                        )
                        progress = true
                    }
                }
            }
        }
        return events
    }

    override fun encode(state: WheelCodec.State, command: WheelCommand): List<ByteArray> =
        emptyList()

    /**
     * The support statement published with [DecodeEvent.Identified].
     *
     * Never a full-support claim: family V has no confirmed write path, so the control
     * contract stays [WheelControlContract.NONE] and [WheelSupport.isLimited] is always true.
     * What the levels distinguish is how much of the *device* is known — which one-line
     * translation the rider sees, and whether a model-specific SOC curve exists.
     */
    private fun supportFor(
        model: VeteranModelRegistry.VeteranModel?,
        rawCode: String?,
        firmwareVersion: String?,
    ): WheelSupport {
        if (model == null) {
            return WheelSupport(
                identityEvidence = WheelIdentityEvidence.FAMILY_ONLY,
                telemetryCoverage = WheelTelemetryCoverage.CORE_ELECTRICAL,
                controlContract = WheelControlContract.NONE,
                reason = REASON_MODEL_UNKNOWN,
                detail = "Veteran: hardware code " +
                    (rawCode ?: "not readable") +
                    " is not in the model table; no model-specific state of charge and no controls.",
                telemetryComplete = false,
            )
        }
        if (firmwareVersion.isNullOrBlank()) {
            return WheelSupport(
                identityEvidence = WheelIdentityEvidence.MODEL_ONLY,
                telemetryCoverage = WheelTelemetryCoverage.CORE_ELECTRICAL,
                controlContract = WheelControlContract.NONE,
                reason = REASON_FIRMWARE_UNKNOWN,
                detail = "Veteran ${model.name}: firmware version not decoded; telemetry is core-only.",
                telemetryComplete = false,
            )
        }
        return WheelSupport(
            identityEvidence = WheelIdentityEvidence.MODEL_AND_FIRMWARE,
            telemetryCoverage = WheelTelemetryCoverage.MODEL_LAYOUT,
            controlContract = WheelControlContract.NONE,
            reason = REASON_CONTROL_NOT_CLOSED,
            detail = "Veteran ${model.name} $firmwareVersion: read-only, no write contract is " +
                "established for this family.",
            telemetryComplete = true,
        )
    }

    /**
     * One line describing the most recent identification result.
     *
     * Contains only values that were already on the wire in clear text: the hardware code the
     * wheel reported, the table name if any, the firmware string and the parser profile. Never
     * the device address.
     */
    private fun identificationLine(
        frame: VeteranFrame,
        model: VeteranModelRegistry.VeteranModel?,
        rawCode: String?,
        profile: VeteranProtocolProfile,
    ): String = buildString {
        append("code=").append(rawCode ?: "unreadable")
        append(" model=").append(model?.name ?: "unknown")
        append(" fw=").append(frame.firmwareVersionString ?: "unknown")
        append(" profile=").append(profile.name)
        append(" soc=").append(if (model == null || model.isFirmwareSentinel) "none" else "curve")
    }

    companion object {
        /** Four-byte header + the largest length byte (which already counts a CRC trailer). */
        internal const val MAX_FRAME_BUFFER_SIZE: Int = 4 + 255

        /** What an all-zero version field renders as; not a hardware code. */
        internal const val UNKNOWN_CODE = "0000"

        /** Reason codes the dashboard maps to translated copy. */
        internal const val REASON_MODEL_UNKNOWN = "model-unknown"
        internal const val REASON_FIRMWARE_UNKNOWN = "firmware-unknown"
        internal const val REASON_CONTROL_NOT_CLOSED = "control-contract-not-closed"

        val DEFAULT_CAPABILITIES: WheelCapabilities = WheelCapabilities(
            headlight = false,
            horn = false,
            beep = false,
            ledStrip = false,
            decorativeLights = false,
            rideModes = false,
            maxSpeed = false,
            tiltback = false,
            pedalSensitivity = false,
            pedalHorizontal = false,
            calibration = false,
            powerOff = false,
            volume = false,
            playSound = false,
            pinUnlock = false,
            asyncAlerts = true,
        )
    }
}
