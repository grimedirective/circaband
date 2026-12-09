/*  Copyright (C) 2026 the Cirqa app authors.
    Ported from Gadgetbridge (GFDIMessage, ChecksumCalculator, CobsCoDec and the message classes),
    Copyright (C) 2023-2026 the Gadgetbridge contributors.

    This program is free software: you can redistribute it and/or modify it under the terms of the
    GNU Affero General Public License as published by the Free Software Foundation, either version 3
    of the License, or (at your option) any later version. See LICENSE. */
package com.cirqa.band

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Garmin's GFDI message layer. A message is: length u16 (whole message, CRC included),
 * type u16, payload, CRC-16 u16, all little-endian. On the wire each message is COBS-framed
 * with a leading and a trailing 0x00.
 */
object Gfdi {
    const val RESPONSE = 5000
    const val DOWNLOAD_REQUEST = 5002
    const val FILE_TRANSFER_DATA = 5004
    const val FILTER = 5007
    const val FILE_AVAILABLE = 5009
    const val WEATHER_REQUEST = 5014
    const val BATTERY_STATUS = 5023
    const val DEVICE_INFORMATION = 5024
    const val DEVICE_SETTINGS = 5026
    const val SYSTEM_EVENT = 5030
    const val SUPPORTED_FILE_TYPES_REQUEST = 5031
    const val SYNCHRONIZATION = 5037
    const val PROTOBUF_REQUEST = 5043
    const val PROTOBUF_RESPONSE = 5044
    const val CONFIGURATION = 5050
    const val CURRENT_TIME_REQUEST = 5052
    const val AUTH_NEGOTIATION = 5101

    const val STATUS_ACK = 0

    // SystemEventMessage.GarminSystemEventType ordinals
    const val EVT_SYNC_COMPLETE = 0
    const val EVT_PAIR_COMPLETE = 4
    const val EVT_SYNC_READY = 8
    const val EVT_SETUP_WIZARD_COMPLETE = 14
    const val EVT_TIME_UPDATED = 16

    /** Seconds from the Unix epoch to Garmin's (1989-12-31 00:00 UTC). */
    const val GARMIN_EPOCH = 631065600L

    private val CRC_TABLE = intArrayOf(
        0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
        0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400,
    )

    fun crc(data: ByteArray, offset: Int = 0, length: Int = data.size, seed: Int = 0): Int {
        var crc = seed
        for (i in offset until offset + length) {
            val b = data[i].toInt()
            crc = ((crc shr 4) and 4095) xor CRC_TABLE[crc and 15] xor CRC_TABLE[b and 15]
            crc = ((crc shr 4) and 4095) xor CRC_TABLE[crc and 15] xor CRC_TABLE[(b shr 4) and 15]
        }
        return crc
    }

    /** Builds one outgoing message; [build] fills in the length and CRC. */
    class Out(type: Int) {
        private val out = ByteArrayOutputStream()

        init {
            u16(0)
            u16(type)
        }

        fun u8(v: Int) = apply { out.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v); u8(v shr 8) }
        fun u32(v: Int) = apply { u16(v); u16(v shr 16) }
        fun bytes(b: ByteArray) = apply { out.write(b) }
        fun str(s: String) = apply {
            val b = s.toByteArray(Charsets.UTF_8)
            require(b.size <= 255) { "String too long" }
            u8(b.size)
            bytes(b)
        }

        fun build(): ByteArray {
            val msg = out.toByteArray().copyOf(out.size() + 2)
            val len = msg.size
            msg[0] = len.toByte()
            msg[1] = (len shr 8).toByte()
            val crc = crc(msg, 0, len - 2)
            msg[len - 2] = crc.toByte()
            msg[len - 1] = (crc shr 8).toByte()
            return msg
        }
    }

    /** An incoming message: its [type] and a little-endian reader over the payload. */
    class In(val type: Int, val body: ByteBuffer) {
        fun u8() = body.get().toInt() and 0xFF
        fun u16() = body.short.toInt() and 0xFFFF
        fun u32() = body.int
        fun str(): String {
            val b = ByteArray(u8())
            body.get(b)
            return String(b, Charsets.UTF_8)
        }
        fun rest(): ByteArray = ByteArray(body.remaining()).also { body.get(it) }
    }

    /** Checks length and CRC; null if either is wrong. */
    fun parse(msg: ByteArray): In? {
        if (msg.size < 6) return null
        val bb = ByteBuffer.wrap(msg).order(ByteOrder.LITTLE_ENDIAN)
        val len = bb.getShort(0).toInt() and 0xFFFF
        if (len != msg.size) return null
        if ((bb.getShort(len - 2).toInt() and 0xFFFF) != crc(msg, 0, len - 2)) return null
        var type = bb.getShort(2).toInt() and 0xFFFF
        // Compact form: bit 15 set, the low byte is the type minus 5000, bits 8-14 a sequence number.
        if (type and 0x8000 != 0) type = (type and 0xFF) + 5000
        val body = ByteBuffer.wrap(msg, 4, len - 6).slice().order(ByteOrder.LITTLE_ENDIAN)
        return In(type, body)
    }

    /** RESPONSE to [type] with a status byte and nothing else. */
    fun ack(type: Int, status: Int = STATUS_ACK): ByteArray = Out(RESPONSE).u16(type).u8(status).build()

    // ------------------------------------------------------------------- COBS

    /** COBS with Garmin's extra leading 0x00; the trailing 0x00 ends the frame. */
    fun cobsEncode(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + data.size / 254 + 3)
        out.write(0)
        var pos = 0
        var lastByteWasZero = false
        while (pos < data.size) {
            var start = pos
            var zeroIndex = pos
            while (pos < data.size) {
                if (data[pos++].toInt() == 0) break
                zeroIndex++
            }
            lastByteWasZero = pos > zeroIndex
            var size = zeroIndex - start
            while (size >= 0xFE) {
                out.write(0xFF)
                out.write(data, start, 0xFE)
                size -= 0xFE
                start += 0xFE
            }
            out.write(size + 1)
            out.write(data, start, size)
        }
        if (lastByteWasZero) out.write(1)
        out.write(0)
        return out.toByteArray()
    }

    /** Collects notification bytes and hands out each complete COBS frame, decoded. */
    class CobsDecoder {
        private val frame = ByteArrayOutputStream()

        /** Calls [onMessage] per decoded frame, [onError] per malformed one. */
        fun feed(bytes: ByteArray, onMessage: (ByteArray) -> Unit, onError: () -> Unit) {
            for (b in bytes) {
                if (b.toInt() != 0) {
                    frame.write(b.toInt())
                } else if (frame.size() > 0) {
                    val decoded = decode(frame.toByteArray())
                    frame.reset()
                    if (decoded != null) onMessage(decoded) else onError()
                }
            }
        }

        fun reset() = frame.reset()

        private fun decode(enc: ByteArray): ByteArray? {
            val out = ByteArrayOutputStream(enc.size)
            var i = 0
            while (i < enc.size) {
                val code = enc[i++].toInt() and 0xFF
                if (i + code - 1 > enc.size) return null
                out.write(enc, i, code - 1)
                i += code - 1
                if (code != 0xFF && i < enc.size) out.write(0)
            }
            return out.toByteArray()
        }
    }

    // ------------------------------------------------------------ capabilities

    /**
     * GarminCapability bits we announce, as Gadgetbridge does: all 129 except GPS ephemeris (28),
     * LiveTrack (22, 23) and capabilities 104-111 and 114-119.
     */
    val OUR_CAPABILITIES: ByteArray = ByteArray(17).also { bits ->
        val excluded = setOf(22, 23, 28) + (104..111) + (114..119)
        for (i in 0 until 129) {
            if (i !in excluded) bits[i / 8] = (bits[i / 8].toInt() or (1 shl (i % 8))).toByte()
        }
    }
}
