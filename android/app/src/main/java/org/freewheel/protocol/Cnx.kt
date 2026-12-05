package org.freewheel.protocol

import org.w3c.dom.Element
import java.io.InputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

data class TrackPoint(val lat: Double, val lon: Double, val ele: Double?)

data class Track(val name: String?, val points: List<TrackPoint>) {
    /** (distance in metres, ascent in metres) */
    fun stats(): Pair<Double, Double> {
        var dist = 0.0
        var asc = 0.0
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val p1 = Math.toRadians(a.lat)
            val p2 = Math.toRadians(b.lat)
            val h = sin((p2 - p1) / 2).let { it * it } +
                cos(p1) * cos(p2) * sin(Math.toRadians(b.lon - a.lon) / 2).let { it * it }
            dist += 2 * 6371000.0 * asin(sqrt(h))
            if (a.ele != null && b.ele != null && b.ele > a.ele) asc += b.ele - a.ele
        }
        return dist to asc
    }

    /** Ramer–Douglas–Peucker simplification with a tolerance in metres. */
    fun simplified(toleranceM: Double = 2.0): Track {
        if (points.size < 3) return this
        val lat0 = Math.toRadians(points[0].lat)
        val kx = 111_320.0 * cos(lat0)
        val ky = 110_540.0
        val xs = points.map { it.lon * kx }
        val ys = points.map { it.lat * ky }
        val keep = BooleanArray(points.size).also { it[0] = true; it[points.size - 1] = true }
        val stack = ArrayDeque<Pair<Int, Int>>().apply { add(0 to points.size - 1) }
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            var maxD = 0.0
            var idx = -1
            val dx = xs[b] - xs[a]
            val dy = ys[b] - ys[a]
            val len2 = dx * dx + dy * dy
            for (i in a + 1 until b) {
                val d = if (len2 == 0.0) {
                    sqrt((xs[i] - xs[a]).let { it * it } + (ys[i] - ys[a]).let { it * it })
                } else {
                    kotlin.math.abs(dy * xs[i] - dx * ys[i] + xs[b] * ys[a] - ys[b] * xs[a]) / sqrt(len2)
                }
                if (d > maxD) { maxD = d; idx = i }
            }
            if (idx >= 0 && maxD > toleranceM) {
                keep[idx] = true
                stack.add(a to idx); stack.add(idx to b)
            }
        }
        return copy(points = points.filterIndexed { i, _ -> keep[i] })
    }
}

object Gpx {
    fun parse(input: InputStream): Track {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // no external entities / DTDs from untrusted files (not every parser supports the flag)
            try {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Exception) {
            }
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(input)
        val name = firstText(doc.getElementsByTagNameNS("*", "trk"), "name")
            ?: firstText(doc.getElementsByTagNameNS("*", "rte"), "name")
            ?: firstText(doc.getElementsByTagNameNS("*", "metadata"), "name")
        for (tag in listOf("trkpt", "rtept")) {
            val nodes = doc.getElementsByTagNameNS("*", tag)
            if (nodes.length == 0) continue
            val pts = (0 until nodes.length).map { i ->
                val e = nodes.item(i) as Element
                val ele = e.getElementsByTagNameNS("*", "ele").item(0)?.textContent?.trim()?.toDoubleOrNull()
                TrackPoint(e.getAttribute("lat").toDouble(), e.getAttribute("lon").toDouble(), ele)
            }
            return Track(name, pts)
        }
        throw IllegalArgumentException("GPX contains no track or route points")
    }

    private fun firstText(parents: org.w3c.dom.NodeList, child: String): String? {
        if (parents.length == 0) return null
        val e = (parents.item(0) as Element).getElementsByTagNameNS("*", child).item(0) ?: return null
        return e.textContent?.trim()?.takeIf { it.isNotEmpty() }
    }
}

/**
 * CNX route format of iGPSPORT devices (XML). Tracks: first point absolute,
 * second point first difference, every further point second difference of
 * lat/lon in 1e-7 degrees; third value = elevation difference in metres.
 */
object Cnx {
    private const val SCALE = 10_000_000.0

    fun encode(track: Track, withElevation: Boolean = false): ByteArray {
        val pts = track.points
        require(pts.isNotEmpty()) { "empty track" }
        val (dist, _) = track.stats()
        val sb = StringBuilder()
        sb.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n")
        sb.append("<Route>\n  <Id>0</Id>\n")
        sb.append("  <Distance>").append(String.format(java.util.Locale.ROOT, "%.1f", dist / 1000)).append("</Distance>\n")
        sb.append("  <Ascent>0</Ascent>\n  <Descent>0</Descent>\n  <Encode>2</Encode>\n  <Lang>0</Lang>\n")
        sb.append("  <TracksCount>").append(pts.size).append("</TracksCount>\n")
        sb.append("  <Tracks>").append(encodeTracks(pts, withElevation)).append("</Tracks>\n")
        sb.append("  <Navs />\n  <PointsCount>0</PointsCount>\n  <Points />\n</Route>")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun encodeTracks(pts: List<TrackPoint>, withElevation: Boolean): String {
        val la = pts.map { trunc7(it.lat) }
        val lo = pts.map { trunc7(it.lon) }
        val el = if (withElevation) elevations(pts) else pts.map { 0.0 }
        val sb = StringBuilder()
        sb.append(la[0]).append(',').append(lo[0]).append(',').append(el[0])
        for (i in 1 until pts.size) {
            val dla: Double
            val dlo: Double
            if (i == 1) {
                dla = la[1] - la[0]; dlo = lo[1] - lo[0]
            } else {
                dla = la[i] - 2 * la[i - 1] + la[i - 2]
                dlo = lo[i] - 2 * lo[i - 1] + lo[i - 2]
            }
            sb.append(';').append((dla * SCALE).roundToLong())
                .append(',').append((dlo * SCALE).roundToLong())
                .append(',').append((el[i] - el[i - 1]).toLong())
        }
        return sb.toString()
    }

    /**
     * Whole metres per point. Rounding the absolute values (not each difference)
     * keeps the profile from drifting; gaps take the neighbouring value.
     */
    private fun elevations(pts: List<TrackPoint>): List<Double> {
        var last = pts.firstNotNullOfOrNull { it.ele } ?: return pts.map { 0.0 }
        return pts.map { p -> p.ele?.let { last = it }; Math.round(last).toDouble() }
    }

        /** Inverse of [encodeTracks] (lat/lon only), used for verification. */
    fun decodeTracks(s: String): List<Pair<Double, Double>> {
        val parts = s.split(';').map { it.split(',') }
        val la = mutableListOf(parts[0][0].toDouble())
        val lo = mutableListOf(parts[0][1].toDouble())
        for (i in 1 until parts.size) {
            val a = parts[i][0].toLong() / SCALE
            val b = parts[i][1].toLong() / SCALE
            if (i == 1) {
                la += la[0] + a; lo += lo[0] + b
            } else {
                la += a + 2 * la[i - 1] - la[i - 2]; lo += b + 2 * lo[i - 1] - lo[i - 2]
            }
        }
        return la.zip(lo)
    }

    private fun trunc7(v: Double): Double {
        val p = 1e7
        return (if (v >= 0) floor(v * p) else ceil(v * p)) / p
    }
}
