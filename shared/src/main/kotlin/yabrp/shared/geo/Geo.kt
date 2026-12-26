package yabrp.shared.geo

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class LatLon(val lat: Double, val lon: Double)

private const val METRES_PER_DEGREE = 6_371_000 * PI / 180

private fun radians(degrees: Double) = degrees / 180 * PI

/** Metres to the east and to the north, on a flat map around the two places. */
fun eastM(from: LatLon, to: LatLon) = (to.lon - from.lon) * METRES_PER_DEGREE * cos(radians((from.lat + to.lat) / 2))

fun northM(from: LatLon, to: LatLon) = (to.lat - from.lat) * METRES_PER_DEGREE

fun distanceM(a: LatLon, b: LatLon) = hypot(eastM(a, b), northM(a, b))

/** The place on a line nearest to a point: [part] of the way from point [index] to the next one. */
class Spot(val index: Int, val part: Double, val distanceM: Double)

/** Looks only at the line between its points [from] and [to]. */
fun List<LatLon>.nearest(point: LatLon, from: Int = 0, to: Int = lastIndex): Spot {
    val metresPerLon = METRES_PER_DEGREE * cos(radians(point.lat))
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
    return Spot(index, part, sqrt(best))
}

/** Google's encoded polyline format with 5 decimals. OSRM uses it too. */
fun decodePolyline(text: String): List<LatLon> {
    val points = mutableListOf<LatLon>()
    var index = 0
    fun next(): Int {
        var value = 0
        var shift = 0
        do {
            val chunk = text[index++].code - 63
            value = value or ((chunk and 0x1f) shl shift)
            shift += 5
        } while (chunk >= 0x20)
        return if (value and 1 == 1) (value shr 1).inv() else value shr 1
    }
    var lat = 0
    var lon = 0
    while (index < text.length) {
        lat += next()
        lon += next()
        points += LatLon(lat / 1e5, lon / 1e5)
    }
    return points
}

fun encodePolyline(points: List<LatLon>): String = buildString {
    fun add(difference: Int) {
        var value = if (difference < 0) (difference shl 1).inv() else difference shl 1
        while (value >= 0x20) {
            append(((value and 0x1f or 0x20) + 63).toChar())
            value = value shr 5
        }
        append((value + 63).toChar())
    }
    var lat = 0
    var lon = 0
    for (point in points) {
        val nextLat = (point.lat * 1e5).roundToInt()
        val nextLon = (point.lon * 1e5).roundToInt()
        add(nextLat - lat)
        add(nextLon - lon)
        lat = nextLat
        lon = nextLon
    }
}
