package org.freewheel.protocol

import java.nio.ByteBuffer

/** CRC-8/MAXIM (reflected polynomial 0x8C, init 0), as used in iGPSPORT frame headers. */
fun crc8(data: ByteArray, length: Int = data.size): Int {
    var crc = 0
    for (idx in 0 until length) {
        var b = data[idx].toInt() and 0xFF
        repeat(8) {
            val mix = (crc xor b) and 1
            crc = crc ushr 1
            if (mix != 0) crc = crc xor 0x8C
            b = b ushr 1
        }
    }
    return crc
}

/**
 * iGPSPORT frame: 20-byte header followed by a protobuf payload.
 * See docs/PROTOCOL.md.
 */
object Frame {
    const val HEADER_SIZE = 20

    const val KIND_DATA: Byte = 0x01
    const val KIND_RESULT: Byte = 0x02
    const val KIND_REQUEST: Byte = 0x03

    const val MODE_NORMAL = 0xFF
    const val MODE_FILE_REQUEST = 0x55
    const val MODE_FILE_UPLOAD = 0xAA

    fun build(service: Int, sub: Int, op: Int, payload: ByteArray, mode: Int = MODE_NORMAL): ByteArray {
        val out = ByteArray(HEADER_SIZE + payload.size)
        header(out, service, sub, op, mode)
        out[7] = (payload.size ushr 8).toByte()
        out[8] = payload.size.toByte()
        out[9] = crc8(payload).toByte()
        out[19] = crc8(out, 19).toByte()
        payload.copyInto(out, HEADER_SIZE)
        return out
    }

    /** Upload frame: header (length/CRC 0), uint32 BE protobuf length, protobuf, file bytes. */
    fun buildFileUpload(service: Int, op: Int, meta: ByteArray, file: ByteArray): ByteArray {
        val out = ByteArray(HEADER_SIZE + 4 + meta.size + file.size)
        header(out, service, 0xFF, op, MODE_FILE_UPLOAD)
        out[7] = 0; out[8] = 0; out[9] = 0
        out[19] = crc8(out, 19).toByte()
        ByteBuffer.wrap(out, HEADER_SIZE, 4).putInt(meta.size)
        meta.copyInto(out, HEADER_SIZE + 4)
        file.copyInto(out, HEADER_SIZE + 4 + meta.size)
        return out
    }

    private fun header(out: ByteArray, service: Int, sub: Int, op: Int, mode: Int) {
        out[0] = KIND_DATA
        out[1] = service.toByte()
        out[2] = sub.toByte()
        out[3] = mode.toByte()
        out[4] = op.toByte()
        out[5] = 0xFF.toByte()
        out[6] = 0xFF.toByte()
        out[10] = 0x01
        for (k in 11..18) out[k] = 0xFF.toByte()
    }
}

/** Parsed view of a received frame header. */
data class FrameHeader(val kind: Byte, val service: Int, val sub: Int, val mode: Int, val op: Int, val length: Int) {
    /** For KIND_RESULT frames: 0 = success. */
    val result: Int get() = (length ushr 8) and 0xFF

    companion object {
        fun parse(v: ByteArray): FrameHeader? {
            if (v.size < Frame.HEADER_SIZE) return null
            return FrameHeader(
                kind = v[0],
                service = v[1].toInt() and 0xFF,
                sub = v[2].toInt() and 0xFF,
                mode = v[3].toInt() and 0xFF,
                op = v[4].toInt() and 0xFF,
                length = ((v[7].toInt() and 0xFF) shl 8) or (v[8].toInt() and 0xFF),
            )
        }
    }
}
