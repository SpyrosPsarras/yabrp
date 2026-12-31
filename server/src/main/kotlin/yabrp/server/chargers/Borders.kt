package yabrp.server.chargers

import yabrp.shared.geo.decodePolyline
import yabrp.server.planner.LatLon
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor

/** Two points of the line in this many metres are enough to find every country that matters. */
private const val EVERY_M = 2_000.0

/**
 * Which country a place is in. The borders are from Natural Earth, public domain, mostly right to about 2 km in Europe and 6 km
 * elsewhere. At Finland and Russia they are up to 5.5 km off (docs/speed-cameras.md).
 * borders.txt has a country code and an encoded polyline in hundredths of a degree on each line.
 */
object Borders {
    private class Area(val country: String, val points: List<LatLon>) {
        val south = points.minOf { it.lat }
        val north = points.maxOf { it.lat }
        val west = points.minOf { it.lon }
        val east = points.maxOf { it.lon }

        /** Counts the borders east of the place. A small country inside another can count as the one around it. */
        operator fun contains(place: LatLon): Boolean {
            if (place.lat !in south..north || place.lon !in west..east) return false
            var inside = false
            for (i in 1 until points.size) {
                val (a, b) = points[i - 1] to points[i]
                if (a.lat > place.lat != b.lat > place.lat && place.lon < a.lon + (place.lat - a.lat) / (b.lat - a.lat) * (b.lon - a.lon)) inside = !inside
            }
            return inside
        }
    }

    private val areas by lazy {
        checkNotNull(Borders::class.java.classLoader.getResource("borders.txt")) { "borders.txt is missing" }.readText().lines()
            .filter { it.isNotEmpty() }
            .map { line -> Area(line.take(2), decodePolyline(line.drop(3)).map { LatLon(it.lat * 1000, it.lon * 1000) }) }
    }

    /** The countries in the order of the road. The sea has none. */
    fun along(line: List<LatLon>): Set<String> {
        val countries = linkedSetOf<String>()
        var here: Area? = null
        var passed = EVERY_M
        for ((index, point) in line.withIndex()) {
            if (index > 0) passed += distance(point, listOf(line[index - 1]))
            if (passed < EVERY_M && index < line.lastIndex) continue
            passed = 0.0
            if (here == null || point !in here) here = areas.find { point in it }
            here?.let { countries += it.country }
        }
        return countries
    }

    fun at(place: LatLon): String? = areas.find { place in it }?.country

    /** The countries that are at most so many [metres] from the place, with its own. */
    fun near(place: LatLon, metres: Double): Set<String> {
        val lat = metres / METRES_PER_DEGREE
        val lon = lat / cos(place.lat / 180 * PI).coerceAtLeast(0.01)
        return areas.filter { place.lat in it.south - lat..it.north + lat && place.lon in it.west - lon..it.east + lon && (place in it || distance(place, it.points) <= metres) }
            .mapTo(mutableSetOf()) { it.country }
    }

    data class Box(val south: Double, val west: Double, val north: Double, val east: Double)

    /** Boxes of [degrees] on a fixed grid that cover the country, with some of the land and sea around it. */
    fun boxes(country: String, degrees: Double): List<Box> {
        val cells = sortedSetOf(compareBy<Pair<Int, Int>>({ it.first }, { it.second }))
        fun cell(lat: Double, lon: Double) = floor(lat / degrees).toInt() to floor(lon / degrees).toInt()
        for (area in areas) {
            if (area.country != country) continue
            for ((a, b) in area.points.zipWithNext()) {
                val parts = ceil(maxOf(abs(b.lat - a.lat), abs(b.lon - a.lon)) / degrees * 4).toInt().coerceAtLeast(1)
                for (i in 0..parts) cells += cell(a.lat + (b.lat - a.lat) * i / parts, a.lon + (b.lon - a.lon) * i / parts)
            }
            val (first, last) = cell(area.south, area.west) to cell(area.north, area.east)
            for (y in first.first..last.first) for (x in first.second..last.second) if (LatLon((y + 0.5) * degrees, (x + 0.5) * degrees) in area) cells += y to x
        }
        return cells.map { (y, x) -> Box(y * degrees, x * degrees, (y + 1) * degrees, (x + 1) * degrees) }
    }

    fun name(country: String): String = Locale.of("", country).getDisplayCountry(Locale.ENGLISH)
}
