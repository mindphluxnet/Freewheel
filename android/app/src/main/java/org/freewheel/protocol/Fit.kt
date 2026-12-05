package org.freewheel.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Summary of a FIT activity file (from its session message). */
data class FitSummary(
    val crcOk: Boolean,
    val startUnix: Long?,
    val sport: Int?,
    val distanceM: Double?,
    val elapsedS: Double?,
    val movingS: Double?,
    val ascentM: Int?,
    val records: Int,
)

/** Minimal FIT reader: validates CRC and extracts the session summary. */
object Fit {
    private val CRC_TABLE = intArrayOf(
        0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
        0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400,
    )

    fun crc(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
        var crc = 0
        for (i in from until to) {
            val b = data[i].toInt() and 0xFF
            for (nib in intArrayOf(b and 0xF, b ushr 4)) {
                val tmp = CRC_TABLE[crc and 0xF]
                crc = ((crc ushr 4) and 0x0FFF) xor tmp xor CRC_TABLE[nib]
            }
        }
        return crc
    }

    fun isFit(data: ByteArray): Boolean =
        data.size >= 14 && String(data, 8, 4, Charsets.US_ASCII) == ".FIT"

    private class Def(val global: Int, val order: ByteOrder, val fields: List<IntArray>, val devSize: Int)

    fun summarize(data: ByteArray): FitSummary {
        require(isFit(data)) { "not a FIT file" }
        val hsize = data[0].toInt() and 0xFF
        val dsize = ByteBuffer.wrap(data, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val end = hsize + dsize
        val crcOk = end + 2 <= data.size &&
            crc(data, 0, end) == ((data[end].toInt() and 0xFF) or ((data[end + 1].toInt() and 0xFF) shl 8))

        val defs = HashMap<Int, Def>()
        var session: Map<Int, Long>? = null
        var records = 0
        var i = hsize
        while (i < end) {
            val h = data[i++].toInt() and 0xFF
            val compressed = h and 0x80 != 0
            val local = if (compressed) (h ushr 5) and 3 else h and 0xF
            val isDef = !compressed && h and 0x40 != 0
            if (isDef) {
                val hasDev = h and 0x20 != 0
                val order = if (data[i + 1].toInt() == 0) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                val global = ByteBuffer.wrap(data, i + 2, 2).order(order).short.toInt() and 0xFFFF
                val n = data[i + 4].toInt() and 0xFF
                i += 5
                val fields = (0 until n).map { k ->
                    intArrayOf(data[i + 3 * k].toInt() and 0xFF, data[i + 3 * k + 1].toInt() and 0xFF, data[i + 3 * k + 2].toInt() and 0xFF)
                }
                i += 3 * n
                var dev = 0
                if (hasDev) {
                    val nd = data[i++].toInt() and 0xFF
                    for (k in 0 until nd) dev += data[i + 3 * k + 1].toInt() and 0xFF
                    i += 3 * nd
                }
                defs[local] = Def(global, order, fields, dev)
            } else {
                val def = defs[local] ?: error("undefined local message $local")
                val vals = HashMap<Int, Long>()
                for (f in def.fields) {
                    val (num, size, base) = Triple(f[0], f[1], f[2])
                    readValue(data, i, size, base, def.order)?.let { vals[num] = it }
                    i += size
                }
                i += def.devSize
                when (def.global) {
                    18 -> session = vals
                    20 -> records++
                }
            }
        }
        val s = session
        fun valid(field: Int, invalid: Long): Long? = s?.get(field)?.takeIf { it != invalid }
        return FitSummary(
            crcOk = crcOk,
            startUnix = valid(2, 0xFFFFFFFFL)?.plus(FIT_EPOCH_OFFSET),
            sport = valid(5, 0xFFL)?.toInt(),
            distanceM = valid(9, 0xFFFFFFFFL)?.div(100.0),
            elapsedS = valid(7, 0xFFFFFFFFL)?.div(1000.0),
            movingS = valid(8, 0xFFFFFFFFL)?.div(1000.0),
            ascentM = valid(22, 0xFFFFL)?.toInt(),
            records = records,
        )
    }

    /** Unsigned integer fields only (all summary fields we need are unsigned). */
    private fun readValue(d: ByteArray, at: Int, size: Int, base: Int, order: ByteOrder): Long? {
        val bb = ByteBuffer.wrap(d, at, size).order(order)
        return when {
            (base == 0x00 || base == 0x02 || base == 0x0A) && size == 1 -> (d[at].toLong() and 0xFF)
            (base == 0x84 || base == 0x8B) && size == 2 -> (bb.short.toLong() and 0xFFFF)
            (base == 0x86 || base == 0x8C) && size == 4 -> (bb.int.toLong() and 0xFFFFFFFFL)
            else -> null
        }
    }
}
