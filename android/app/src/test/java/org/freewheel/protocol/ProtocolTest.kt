package org.freewheel.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

class FrameTest {
    @Test
    fun `frame matches packet captured by Gadgetbridge`() {
        val f = Frame.build(0x0C, 0x14, 0x02, hex("080c10141802"))
        assertEquals("010c14ff02ffff00064a01fffffffffffffffff0080c10141802", f.hex())
    }

    @Test
    fun `activity list request matches PoC bytes sent to BSC300T`() {
        assertEquals("0106ff5501ffff00047f01ffffffffffffffff9108061001", Messages.activityListRequest().hex())
    }

    @Test
    fun `activity file request matches PoC bytes sent to BSC300T`() {
        assertEquals(
            "0106ff5503ffff000c0801ffffffffffffffffd3080610031a0608e285d3a904",
            Messages.activityFileRequest(1161085666).hex(),
        )
    }

    @Test
    fun `route requests match PoC bytes`() {
        assertEquals("0107ffff07ffff00040901ffffffffffffffffe608071007", Messages.routeCountRequest().hex())
        assertEquals("0107ffff01ffff000a8d01ffffffffffffffffbe08071001620418002008", Messages.routeListRequest(0, 8).hex())
    }

    @Test
    fun `upload header matches Gadgetbridge capture`() {
        val up = Messages.routeUpload("IGP Test", ByteArray(10), 123456, 10350.0, 144.0)
        assertEquals("0115ffaa03ffff00000001ffffffffffffffff57", up.copyOfRange(0, 20).hex())
        val pbLen = ByteBuffer.wrap(up, 20, 4).int
        val meta = PbMessage.decode(up, 24, pbLen)
        assertEquals(21, meta.int(1))
        assertEquals(10, meta.int(4))
        assertEquals("IGP Test", meta.string(6))
        assertEquals("cnx", meta.string(7))
        assertEquals(1035000L, meta.message(11).long(1))
        assertEquals(24 + pbLen + 10, up.size)
    }
}

class TimeTest {
    @Test
    fun `time request from BSC300T is recognised`() {
        val p = FrameAssembler().feed(Channel.SECOND, hex("030306ff01ffff00ffffffffffffffffffffffc2")).single() as Incoming.Packet
        assertTrue(Messages.isTimeRequest(p.header))
    }

    @Test
    fun `time response carries unix seconds, offset and millis`() {
        val f = Messages.timeResponse(1796471655123L, 3600_000)
        assertEquals("010306ff02ffff", f.copyOfRange(0, 7).hex())
        val h = FrameHeader.parse(f)!!
        assertEquals(Svc.BACK, h.service); assertEquals(BACK_TIME, h.sub); assertEquals(BACK_OP_SEND, h.op)
        val t = PbMessage.decode(f, 20, h.length).message(9)
        assertEquals(1796471655L, t.long(1))
        assertEquals(3600, t.int(2))
        assertEquals(1796471655123L, t.long(3))
    }
}

class AssemblerTest {
    @Test
    fun `complete packet is parsed`() {
        val a = FrameAssembler()
        val out = a.feed(Channel.FOURTH, hex("0107ffff07ffff000a2401ffffffffffffffffb70807100762040809100a"))
        val p = out.single() as Incoming.Packet
        assertEquals(Svc.ROUTE_PLAN, p.header.service)
        assertEquals(9 to 10, Messages.parseRouteCount(p.payload))
    }

    @Test
    fun `split packet is reassembled`() {
        val payload = pb {
            message(5) { int(1, 4317833); int(2, 1); string(3, "Rundtour am See"); int(7, 2) }
            message(5) { int(1, 1299860602); int(2, 1); string(3, "Testroute"); int(7, 2) }
        }
        val frame = Frame.build(Svc.ROUTE_PLAN, 0xFF, RouteOp.LIST_SEND, payload)
        val a = FrameAssembler()
        assertTrue(a.feed(Channel.FOURTH, frame.copyOfRange(0, 30)).isEmpty())
        val p = a.feed(Channel.FOURTH, frame.copyOfRange(30, frame.size)).single() as Incoming.Packet
        val routes = Messages.parseRouteList(p.payload)
        assertEquals(listOf("Rundtour am See", "Testroute"), routes.map { it.name })
    }

    @Test
    fun `result packet exposes result byte`() {
        val p = FrameAssembler().feed(Channel.FOURTH, hex("0215ffff03ffff01ffffffffffffffffffffff3d")).single() as Incoming.Packet
        assertEquals(Frame.KIND_RESULT, p.header.kind)
        assertEquals(1, p.header.result)
    }

    @Test
    fun `file download stream is reassembled`() {
        val file = ByteArray(1000) { (it * 7).toByte() }
        val info = pb { int(1, file.size); int(8, 632083099) }
        val header = Frame.build(Svc.CYCLING_DATA, 0xFF, CyclingOp.FILE_SEND, ByteArray(0), Frame.MODE_FILE_REQUEST)
            .copyOfRange(0, 20)
        val stream = header + ByteBuffer.allocate(4).putInt(info.size).array() + info + file
        val a = FrameAssembler()
        val events = stream.toList().chunked(244).flatMap { a.feed(Channel.THIRD, it.toByteArray()) }
        val done = events.filterIsInstance<Incoming.FileDownloaded>().single()
        assertArrayEquals(file, done.data)
        assertTrue(!a.isDownloading)
    }
}

class CnxTest {
    private val gpx = """<?xml version="1.0"?>
        <gpx version="1.1" xmlns="http://www.topografix.com/GPX/1/1"><trk><name>Test</name><trkseg>
        <trkpt lat="50.100000" lon="10.200000"><ele>163.8</ele></trkpt>
        <trkpt lat="50.100056" lon="10.200129"><ele>165.0</ele></trkpt>
        <trkpt lat="50.099990" lon="10.200234"><ele>166.2</ele></trkpt>
        <trkpt lat="50.099923" lon="10.200457"><ele>164.0</ele></trkpt>
        </trkseg></trk></gpx>"""

    @Test
    fun `gpx is parsed`() {
        val t = Gpx.parse(gpx.byteInputStream())
        assertEquals("Test", t.name)
        assertEquals(4, t.points.size)
        assertEquals(163.8, t.points[0].ele!!, 1e-9)
    }

    @Test
    fun `simplification drops collinear points but keeps corners`() {
        // 0..10 east along a line, then 10 points north: an L shape
        val east = (0..10).map { TrackPoint(52.0, 8.0 + it * 0.0001, null) }
        val north = (1..10).map { TrackPoint(52.0 + it * 0.0001, 8.001, null) }
        val s = Track("L", east + north).simplified(2.0)
        assertEquals(3, s.points.size)
        assertEquals(8.001, s.points[1].lon, 1e-9)
        assertEquals(52.0, s.points[1].lat, 1e-9)
    }

    @Test
    fun `tracks encoding matches python reference and roundtrips`() {
        val t = Gpx.parse(gpx.byteInputStream())
        val enc = Cnx.encodeTracks(t.points, withElevation = false)
        assertEquals("50.1,10.2,0.0;560,1290,0;-1220,-240,0;-11,1180,0", enc)
        val dec = Cnx.decodeTracks(enc)
        dec.zip(t.points).forEach { (d, p) ->
            assertEquals(p.lat, d.first, 2e-7)
            assertEquals(p.lon, d.second, 2e-7)
        }
    }
}

class CnxElevationTest {
    @Test
    fun elevationIsRoundedWithoutDriftAndGapsAreFilled() {
        val pts = listOf(
            TrackPoint(50.1, 10.2, 100.4),
            TrackPoint(50.1001, 10.2, 101.0),
            TrackPoint(50.1002, 10.2, null),
            TrackPoint(50.1003, 10.2, 101.6),
            TrackPoint(50.1004, 10.2, 102.2),
        )
        val ele = Cnx.encodeTracks(pts, withElevation = true).split(';').map { it.split(',')[2] }
        // absolute 100, then differences of the rounded values 100, 101, 101, 102, 102
        assertEquals(listOf("100.0", "1", "0", "1", "0"), ele)
    }
}

class FitTest {
    /** Builds a tiny FIT file: one session message (start, distance, elapsed). */
    private fun tinyFit(): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        // definition: local 0, little endian, global 18, 3 fields
        body.write(byteArrayOf(0x40, 0, 0, 18, 0, 3, 2, 4, 0x86.toByte(), 9, 4, 0x86.toByte(), 7, 4, 0x86.toByte()))
        val data = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).putInt(1161085666).putInt(1038000).putInt(2046000).array()
        body.write(data)
        val b = body.toByteArray()
        val header = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
            .put(14).put(0x20).putShort(2132).putInt(b.size).put(".FIT".toByteArray()).putShort(0).array()
        val all = header + b
        val crc = Fit.crc(all)
        return all + byteArrayOf(crc.toByte(), (crc ushr 8).toByte())
    }

    @Test
    fun `fit summary is extracted`() {
        val s = Fit.summarize(tinyFit())
        assertTrue(s.crcOk)
        assertEquals(1161085666L + FIT_EPOCH_OFFSET, s.startUnix)
        assertEquals(10380.0, s.distanceM!!, 1e-6)
        assertEquals(2046.0, s.elapsedS!!, 1e-6)
    }
}
