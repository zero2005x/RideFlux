/*
 * Copyright (C) 2026 RideFlux project contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.rideflux.domain.codec

/**
 * Why a codec rejected incoming bytes.
 *
 * The set is deliberately small and closed: a diagnostic a rider can paste into a bug report is
 * only useful if the categories are stable and countable. A codec that needs a new category adds
 * one here rather than inventing a free-text reason.
 */
enum class WheelRejectReason {
    /** The declared length byte is too small to be a frame, so this is a false magic. */
    LENGTH,

    /** A checksum was present and did not match. */
    CRC,

    /** No magic at the read position; the caller resynchronises one byte at a time. */
    MAGIC,

    /** A complete frame is not in the buffer yet; this is not an error, just "wait". */
    INCOMPLETE,
}

/**
 * Receive-path counters and the last identification result, for the on-device diagnostic export.
 *
 * ### Why this exists
 * "No data on any tab" is not something a logcat buffer answers after the fact. The useful facts
 * are: how many BLE notifications arrived at all, how many became frames, how many were dropped
 * and **why**, and what the codec last concluded the device was. A rider can export exactly that
 * from Settings without root, without adb and without a debug build.
 *
 * ### What may never go in here
 * No pairing token, key, credential or full Bluetooth address. [lastIdentification] carries only
 * values that were already on the wire in the clear (a hardware code, a marketing name, a
 * firmware version) plus the parser profile. Consumers that add fields must keep that rule, which
 * is why [toLogLine] is the only rendering path.
 *
 * @property notifications BLE chunks handed to the codec. Zero here means the link carried
 *   nothing at all, which is a different bug from "the bytes were rejected".
 * @property decodedFrames Frames the codec accepted and published.
 * @property rejectedByLength Frames dropped because the length byte could not describe a frame.
 * @property rejectedByCrc Frames dropped because a checksum was expected and did not match.
 * @property rejectedByMagic Byte positions resynchronised past because no magic was there.
 * @property incomplete Decode attempts that stopped to wait for more bytes. Not an error.
 * @property unknownModelFrames Accepted frames whose hardware code is not in the model table. The
 *   codec still publishes the fields it can establish, but no model-specific SOC.
 * @property lastIdentification One-line description of the most recent identification result, or
 *   `null` before the first frame decoded.
 */
data class WheelRxDiagnostics(
    val notifications: Long = 0,
    val decodedFrames: Long = 0,
    val rejectedByLength: Long = 0,
    val rejectedByCrc: Long = 0,
    val rejectedByMagic: Long = 0,
    val incomplete: Long = 0,
    val unknownModelFrames: Long = 0,
    val lastIdentification: String? = null,
) {
    /** Every rejection except [WheelRejectReason.INCOMPLETE], which is only "wait for more". */
    val rejectedFrames: Long get() = rejectedByLength + rejectedByCrc + rejectedByMagic

    /** True when the link delivered bytes but the codec never produced a frame. */
    val receivedButNeverDecoded: Boolean get() = notifications > 0 && decodedFrames == 0L

    fun count(reason: WheelRejectReason): Long = when (reason) {
        WheelRejectReason.LENGTH -> rejectedByLength
        WheelRejectReason.CRC -> rejectedByCrc
        WheelRejectReason.MAGIC -> rejectedByMagic
        WheelRejectReason.INCOMPLETE -> incomplete
    }

    /**
     * The single line the diagnostic export carries.
     *
     * Format is stable and positional so a report reader can diff two exports. It is versioned by
     * [FORMAT_VERSION] because the field list is expected to grow.
     */
    fun toLogLine(): String = buildString {
        append("rx v").append(FORMAT_VERSION)
        append(" notifications=").append(notifications)
        append(" frames=").append(decodedFrames)
        append(" rejected=").append(rejectedFrames)
        append(" (length=").append(rejectedByLength)
        append(" crc=").append(rejectedByCrc)
        append(" magic=").append(rejectedByMagic).append(')')
        append(" incomplete=").append(incomplete)
        append(" unknownModel=").append(unknownModelFrames)
        append(" lastId=").append(lastIdentification ?: "none")
    }

    /** The same fields, for a caller that wants structure rather than a line. */
    fun toFields(): Map<String, String> = linkedMapOf(
        "notifications" to notifications.toString(),
        "frames" to decodedFrames.toString(),
        "rejected" to rejectedFrames.toString(),
        "rejectedLength" to rejectedByLength.toString(),
        "rejectedCrc" to rejectedByCrc.toString(),
        "rejectedMagic" to rejectedByMagic.toString(),
        "incomplete" to incomplete.toString(),
        "unknownModel" to unknownModelFrames.toString(),
        "lastIdentification" to (lastIdentification ?: "none"),
    )

    companion object {
        /** Bumped when the field list or the meaning of a field changes. */
        const val FORMAT_VERSION: Int = 1

        /** Nothing has been received yet; the state a fresh session starts in. */
        val EMPTY: WheelRxDiagnostics = WheelRxDiagnostics()
    }
}
