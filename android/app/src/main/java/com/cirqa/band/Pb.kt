/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import java.io.ByteArrayOutputStream

/**
 * Minimal protobuf wire format, for the few Garmin "Smart" messages the app uses.
 * Field numbers come from Gadgetbridge's gdi_smart_proto.proto and gdi_file_access.proto.
 */
class PbWriter {
    private val out = ByteArrayOutputStream()

    fun varint(field: Int, v: Long) = apply { tag(field, 0); rawVarint(v) }

    fun fixed64(field: Int, v: Long) = apply {
        tag(field, 1)
        for (i in 0 until 8) out.write((v shr (8 * i)).toInt() and 0xFF)
    }

    fun fixed32(field: Int, v: Int) = apply {
        tag(field, 5)
        for (i in 0 until 4) out.write((v shr (8 * i)) and 0xFF)
    }

    fun bytes(field: Int, b: ByteArray) = apply {
        tag(field, 2)
        rawVarint(b.size.toLong())
        out.write(b)
    }

    fun msg(field: Int, w: PbWriter) = bytes(field, w.toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun tag(field: Int, wireType: Int) = rawVarint(((field shl 3) or wireType).toLong())

    private fun rawVarint(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }
}

/** A parsed message: each field number maps to its values (Long for numbers, ByteArray otherwise). */
class PbMessage(val raw: ByteArray) {
    private val fields = HashMap<Int, MutableList<Any>>()
    /** Each field's number, wire type and value, in wire order, for [withField]. */
    private val entries = ArrayList<Triple<Int, Int, Any>>()

    init {
        var i = 0
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = raw[i++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        fun fixed(n: Int): Long {
            var v = 0L
            for (k in 0 until n) v = v or ((raw[i + k].toLong() and 0xFF) shl (8 * k))
            i += n
            return v
        }
        while (i < raw.size) {
            val key = varint()
            val wireType = (key and 7).toInt()
            val value: Any = when (wireType) {
                0 -> varint()
                1 -> fixed(8)
                2 -> {
                    val len = varint().toInt()
                    raw.copyOfRange(i, i + len).also { i += len }
                }
                5 -> fixed(4)
                else -> throw IllegalArgumentException("Unsupported protobuf wire type $wireType")
            }
            val field = (key ushr 3).toInt()
            fields.getOrPut(field) { ArrayList() }.add(value)
            entries.add(Triple(field, wireType, value))
        }
    }

    /** This message re-encoded with [field] replaced by the embedded message [value]. */
    fun withField(field: Int, value: ByteArray): ByteArray {
        val w = PbWriter()
        for ((f, wireType, v) in entries) {
            if (f == field) continue
            when (wireType) {
                0 -> w.varint(f, v as Long)
                1 -> w.fixed64(f, v as Long)
                2 -> w.bytes(f, v as ByteArray)
                5 -> w.fixed32(f, (v as Long).toInt())
            }
        }
        return w.bytes(field, value).toByteArray()
    }

    fun has(field: Int) = fields.containsKey(field)
    fun fieldNumbers(): List<Int> = fields.keys.sorted()
    fun long(field: Int): Long? = fields[field]?.lastOrNull() as? Long
    fun int(field: Int): Int? = long(field)?.toInt()
    fun bytes(field: Int): ByteArray? = fields[field]?.lastOrNull() as? ByteArray
    fun str(field: Int): String? = bytes(field)?.toString(Charsets.UTF_8)
    fun msg(field: Int): PbMessage? = bytes(field)?.let { PbMessage(it) }
    fun msgs(field: Int): List<PbMessage> = fields[field].orEmpty().map { PbMessage(it as ByteArray) }
}
