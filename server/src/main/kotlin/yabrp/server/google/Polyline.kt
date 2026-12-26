package yabrp.server.google

import yabrp.server.planner.LatLon
import kotlin.math.roundToInt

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
