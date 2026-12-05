package org.freewheel.protocol

import java.nio.ByteBuffer

/** The four GATT channels (Nordic-UART-like services). */
enum class Channel(suffix: String) {
    FIRST("ca9e"), SECOND("ca8e"), THIRD("ca7e"), FOURTH("ca6e");

    val service: String = "6e400001-b5a3-f393-e0a9-e50e24dc$suffix"
    val tx: String = "6e400002-b5a3-f393-e0a9-e50e24dc$suffix"
    val rx: String = "6e400003-b5a3-f393-e0a9-e50e24dc$suffix"
}

object Svc {
    const val BACK = 3
    const val FIRMWARE = 4
    const val CYCLING_DATA = 6
    const val ROUTE_PLAN = 7
    const val FACTORY = 11
    const val DEV_STATUS = 13
    const val FILE_OPERATION = 21
}

object CyclingOp {
    const val LIST_GET = 1
    const val LIST_SEND = 2
    const val FILE_GET = 3
    const val FILE_SEND = 4
}

object RouteOp {
    const val LIST_GET = 1
    const val LIST_SEND = 2
    const val FILE_DEL = 3
    const val LIST_NUM_GET = 7
}

const val OP_ADD = 3
const val BACK_WEATHER = 2
const val BACK_EPHEMERIS = 5
const val BACK_TIME = 6
const val BACK_OP_SEND = 2

object CyclingStatus {
    const val IDLE = 0
    const val RIDING = 1
    const val PAUSED = 2
}
const val FILE_TYPE_ROUTE_PLAN = 2
const val ROUTE_TYPE_CNX = 1

/** Seconds between Unix epoch and FIT epoch (1989-12-31T00:00:00Z). */
const val FIT_EPOCH_OFFSET = 631065600L

data class DeviceActivity(val fitTimestamp: Long, val size: Int) {
    val unixSeconds: Long get() = fitTimestamp + FIT_EPOCH_OFFSET
}

data class DeviceRoute(val id: Long, val fileType: Int, val name: String, val status: Int)

/** Request builders and response parsers. */
object Messages {
    fun activityListRequest(): ByteArray = Frame.build(
        Svc.CYCLING_DATA, 0xFF, CyclingOp.LIST_GET,
        pb { int(1, Svc.CYCLING_DATA); int(2, CyclingOp.LIST_GET) },
        Frame.MODE_FILE_REQUEST,
    )

    fun activityFileRequest(fitTimestamp: Long): ByteArray = Frame.build(
        Svc.CYCLING_DATA, 0xFF, CyclingOp.FILE_GET,
        pb {
            int(1, Svc.CYCLING_DATA); int(2, CyclingOp.FILE_GET)
            message(3) { int(1, fitTimestamp) }
        },
        Frame.MODE_FILE_REQUEST,
    )

    fun parseActivityList(payload: ByteArray): List<DeviceActivity> =
        PbMessage.decode(payload).messages(3)
            .map { DeviceActivity(fitTimestamp = it.long(1), size = it.int(2)) }
            .sortedBy { it.fitTimestamp }

    fun routeCountRequest(): ByteArray = route(RouteOp.LIST_NUM_GET) {}

    fun routeListRequest(start: Int, end: Int): ByteArray =
        route(RouteOp.LIST_GET) { message(12) { int(3, start); int(4, end) } }

    fun routeDeleteRequest(r: DeviceRoute): ByteArray = route(RouteOp.FILE_DEL) {
        message(5) { int(1, r.id); int(2, r.fileType); string(3, r.name) }
    }

    /** @return (total routes, page size) */
    fun parseRouteCount(payload: ByteArray): Pair<Int, Int> {
        val info = PbMessage.decode(payload).message(12)
        return info.int(1) to info.int(2).coerceAtLeast(1)
    }

    fun parseRouteList(payload: ByteArray): List<DeviceRoute> =
        PbMessage.decode(payload).messages(5).map {
            DeviceRoute(id = it.long(1), fileType = it.int(2), name = it.string(3), status = it.int(7))
        }

    fun routeUpload(name: String, cnx: ByteArray, fileId: Int, distanceM: Double, ascentM: Double): ByteArray {
        val meta = pb {
            int(1, Svc.FILE_OPERATION); int(2, OP_ADD); int(3, FILE_TYPE_ROUTE_PLAN)
            int(4, cnx.size); int(5, fileId)
            string(6, name); string(7, "cnx")
            message(11) { int(1, distanceM.toLong() * 100); int(2, ascentM.toLong() * 100) }
        }
        return Frame.buildFileUpload(Svc.FILE_OPERATION, OP_ADD, meta, cnx)
    }

    /** Answer to the device's periodic time request (BACK/TIME), sent on [Channel.FOURTH]. */
    fun timeResponse(nowMs: Long, utcOffsetMs: Int): ByteArray = Frame.build(
        Svc.BACK, BACK_TIME, BACK_OP_SEND,
        pb {
            int(1, Svc.BACK); int(2, BACK_TIME); int(3, BACK_OP_SEND)
            message(9) { int(1, nowMs / 1000); int(2, utcOffsetMs / 1000); int(3, nowMs) }
        },
    )

    /** Device status push (service 13); [FrameHeader.result] holds the cycling status. */
    fun isStatusPush(h: FrameHeader) = h.kind == Frame.KIND_REQUEST && h.service == Svc.DEV_STATUS

    /** Weather for the device (BACK/WEATHER), sent on [Channel.FOURTH]; also the answer to a weather request. */
    fun weather(w: WeatherReport): ByteArray = Frame.build(
        Svc.BACK, BACK_WEATHER, BACK_OP_SEND,
        pb { int(1, Svc.BACK); int(2, BACK_WEATHER); int(3, BACK_OP_SEND); weather(w) },
    )

    fun isWeatherRequest(h: FrameHeader) =
        h.kind == Frame.KIND_REQUEST && h.service == Svc.BACK && h.sub == BACK_WEATHER

    fun isTimeRequest(h: FrameHeader) =
        h.kind == Frame.KIND_REQUEST && h.service == Svc.BACK && h.sub == BACK_TIME

    private fun route(op: Int, extra: PbWriter.() -> Unit): ByteArray = Frame.build(
        Svc.ROUTE_PLAN, 0xFF, op,
        pb { int(1, Svc.ROUTE_PLAN); int(2, op); extra() },
    )
}

/** Something that arrived from the device. */
sealed interface Incoming {
    /** A complete frame (header + payload). */
    data class Packet(val channel: Channel, val header: FrameHeader, val payload: ByteArray) : Incoming

    data class DownloadProgress(val received: Int, val total: Int) : Incoming

    /** A finished activity file download. */
    data class FileDownloaded(val data: ByteArray) : Incoming
}

/**
 * Reassembles notifications into frames. Multi-notification frames are buffered
 * until complete; an activity file download (mode 0x55, FILE_SEND) switches the
 * THIRD channel into streaming mode until the announced file size has arrived.
 */
class FrameAssembler {
    private var partial: ByteArray? = null
    private var partialFill = 0
    private var partialChannel = Channel.FIRST

    private var download: java.io.ByteArrayOutputStream? = null
    private var downloadExpected = 0
    private var downloadPbSize = 0

    val isDownloading: Boolean get() = download != null

    fun feed(channel: Channel, value: ByteArray): List<Incoming> {
        download?.let { dl ->
            if (channel != Channel.THIRD) return emptyList()
            dl.write(value)
            return downloadStep()
        }
        partial?.let { buf ->
            val n = minOf(value.size, buf.size - partialFill)
            value.copyInto(buf, partialFill, 0, n)
            partialFill += n
            if (partialFill < buf.size) return emptyList()
            partial = null
            return listOf(packet(partialChannel, buf))
        }
        val h = FrameHeader.parse(value) ?: return emptyList()
        if (h.mode == Frame.MODE_FILE_REQUEST && h.service == Svc.CYCLING_DATA && h.op == CyclingOp.FILE_SEND) {
            download = java.io.ByteArrayOutputStream().apply { write(value) }
            downloadExpected = 0
            return downloadStep()
        }
        if (h.kind == Frame.KIND_DATA && h.mode == Frame.MODE_NORMAL && Frame.HEADER_SIZE + h.length > value.size) {
            partial = ByteArray(Frame.HEADER_SIZE + h.length).also { value.copyInto(it) }
            partialFill = value.size
            partialChannel = channel
            return emptyList()
        }
        return listOf(packet(channel, value))
    }

    fun reset() {
        partial = null
        download = null
    }

    private fun packet(channel: Channel, v: ByteArray): Incoming.Packet {
        val h = FrameHeader.parse(v)!!
        val payload = if (h.kind == Frame.KIND_DATA) {
            v.copyOfRange(Frame.HEADER_SIZE, minOf(v.size, Frame.HEADER_SIZE + h.length))
        } else ByteArray(0)
        return Incoming.Packet(channel, h, payload)
    }

    private fun downloadStep(): List<Incoming> {
        val dl = download ?: return emptyList()
        val size = dl.size()
        if (downloadExpected == 0 && size >= Frame.HEADER_SIZE + 4) {
            val bytes = dl.toByteArray()
            val pbSize = ByteBuffer.wrap(bytes, Frame.HEADER_SIZE, 4).int
            if (size >= Frame.HEADER_SIZE + 4 + pbSize) {
                val info = PbMessage.decode(bytes, Frame.HEADER_SIZE + 4, pbSize)
                downloadPbSize = pbSize
                downloadExpected = Frame.HEADER_SIZE + 4 + pbSize + info.int(1)
            }
        }
        if (downloadExpected == 0) return emptyList()
        if (size < downloadExpected) return listOf(Incoming.DownloadProgress(size, downloadExpected))
        val bytes = dl.toByteArray()
        download = null
        val start = Frame.HEADER_SIZE + 4 + downloadPbSize
        return listOf(
            Incoming.DownloadProgress(downloadExpected, downloadExpected),
            Incoming.FileDownloaded(bytes.copyOfRange(start, downloadExpected)),
        )
    }
}
