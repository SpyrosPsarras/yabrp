package yabrp.server.planner

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot

private const val METRES_PER_DEGREE = 6_371_000 * Math.PI / 180

private fun east(from: LatLon, to: LatLon) = (to.lon - from.lon) * METRES_PER_DEGREE * cos(Math.toRadians((from.lat + to.lat) / 2))

private fun north(from: LatLon, to: LatLon) = (to.lat - from.lat) * METRES_PER_DEGREE

internal fun distanceM(a: LatLon, b: LatLon) = hypot(east(a, b), north(a, b))

/** 0 is north, 90 is east. */
internal fun headingDeg(from: LatLon, to: LatLon) = Math.toDegrees(atan2(east(from, to), north(from, to)))

internal fun between(a: LatLon, b: LatLon, part: Double) = LatLon(a.lat + (b.lat - a.lat) * part, a.lon + (b.lon - a.lon) * part)

/** The place on a line nearest to a point: [part] of the way from point [index] to the next one. */
internal class Spot(val index: Int, val part: Double, val distanceM: Double)

/** Looks only at the line between its points [from] and [to]. */
internal fun List<LatLon>.nearest(point: LatLon, from: Int = 0, to: Int = lastIndex): Spot {
    val metresPerLon = METRES_PER_DEGREE * cos(Math.toRadians(point.lat))
    fun x(i: Int) = (this[i].lon - point.lon) * metresPerLon
    fun y(i: Int) = (this[i].lat - point.lat) * METRES_PER_DEGREE

    var ax = x(from)
    var ay = y(from)
    var best = ax * ax + ay * ay
    var index = from
    var part = 0.0
    for (i in from until to) {
        val bx = x(i + 1)
        val by = y(i + 1)
        val dx = bx - ax
        val dy = by - ay
        val length = dx * dx + dy * dy
        val t = if (length > 0) (-(ax * dx + ay * dy) / length).coerceIn(0.0, 1.0) else 0.0
        val px = ax + t * dx
        val py = ay + t * dy
        val distance = px * px + py * py
        if (distance < best) {
            best = distance
            index = i
            part = t
        }
        ax = bx
        ay = by
    }
    return Spot(index, part, kotlin.math.sqrt(best))
}

/** Google's encoded polyline format with 5 decimals. */
internal fun encodePolyline(points: List<LatLon>) = buildString {
    fun add(value: Long) {
        var rest = if (value < 0) (value shl 1).inv() else value shl 1
        while (rest >= 0x20) {
            append(((rest and 0x1f or 0x20) + 63).toInt().toChar())
            rest = rest shr 5
        }
        append((rest + 63).toInt().toChar())
    }

    var lat = 0L
    var lon = 0L
    for (point in points) {
        val nextLat = Math.round(point.lat * 1e5)
        val nextLon = Math.round(point.lon * 1e5)
        add(nextLat - lat)
        add(nextLon - lon)
        lat = nextLat
        lon = nextLon
    }
}
