package org.freewheel.protocol

import java.io.ByteArrayOutputStream

/** Minimal protobuf writer: only varint and length-delimited fields are needed. */
class PbWriter {
    private val out = ByteArrayOutputStream()

    fun int(field: Int, value: Long): PbWriter {
        varint((field.toLong() shl 3))
        varint(value)
        return this
    }

    fun int(field: Int, value: Int): PbWriter = int(field, value.toLong())

    /** uint32 field: negative values are sent as their 32-bit two's complement (5-byte varint). */
    fun uint32(field: Int, value: Int): PbWriter = int(field, value.toLong() and 0xFFFFFFFFL)

    fun bytes(field: Int, value: ByteArray): PbWriter {
        varint((field.toLong() shl 3) or 2L)
        varint(value.size.toLong())
        out.write(value)
        return this
    }

    fun string(field: Int, value: String): PbWriter = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun message(field: Int, build: PbWriter.() -> Unit): PbWriter =
        bytes(field, PbWriter().apply(build).toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun varint(v: Long) {
        var x = v
        while (true) {
            val b = (x and 0x7F).toInt()
            x = x ushr 7
            if (x == 0L) {
                out.write(b)
                return
            }
            out.write(b or 0x80)
        }
    }
}

fun pb(build: PbWriter.() -> Unit): ByteArray = PbWriter().apply(build).toByteArray()

/** Decoded protobuf message: field number -> list of values (Long for varint/fixed, ByteArray for length-delimited). */
class PbMessage(private val fields: Map<Int, List<Any>>) {
    fun long(field: Int, default: Long = 0): Long = (fields[field]?.firstOrNull() as? Long) ?: default
    fun int(field: Int, default: Int = 0): Int = long(field, default.toLong()).toInt()
    fun bytes(field: Int): ByteArray? = fields[field]?.firstOrNull() as? ByteArray
    fun string(field: Int): String = bytes(field)?.toString(Charsets.UTF_8) ?: ""
    fun message(field: Int): PbMessage = bytes(field)?.let { decode(it) } ?: PbMessage(emptyMap())
    fun messages(field: Int): List<PbMessage> = fields[field].orEmpty().filterIsInstance<ByteArray>().map { decode(it) }
    fun has(field: Int): Boolean = fields.containsKey(field)
    override fun toString(): String = fields.mapValues { (_, v) ->
        v.map { if (it is ByteArray) "bytes[${it.size}]" else it.toString() }
    }.toString()

    companion object {
        fun decode(buf: ByteArray, offset: Int = 0, length: Int = buf.size - offset): PbMessage {
            val out = LinkedHashMap<Int, MutableList<Any>>()
            var i = offset
            val end = offset + length
            fun readVarint(): Long {
                var shift = 0
                var res = 0L
                while (true) {
                    val b = buf[i++].toInt() and 0xFF
                    res = res or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return res
                    shift += 7
                }
            }
            while (i < end) {
                val key = readVarint()
                val field = (key ushr 3).toInt()
                val value: Any = when ((key and 7).toInt()) {
                    0 -> readVarint()
                    1 -> (0 until 8).fold(0L) { acc, k -> acc or ((buf[i + k].toLong() and 0xFF) shl (8 * k)) }.also { i += 8 }
                    2 -> {
                        val len = readVarint().toInt()
                        buf.copyOfRange(i, i + len).also { i += len }
                    }
                    5 -> (0 until 4).fold(0L) { acc, k -> acc or ((buf[i + k].toLong() and 0xFF) shl (8 * k)) }.also { i += 4 }
                    else -> throw IllegalArgumentException("unsupported wire type in field $field")
                }
                out.getOrPut(field) { mutableListOf() }.add(value)
            }
            return PbMessage(out)
        }
    }
}
