package yabrp.server.chargers

import yabrp.server.google.decodePolyline
import yabrp.server.planner.LatLon
import java.util.Locale

/** Two points of the line in this many metres are enough to find every country that matters. */
private const val EVERY_M = 2_000.0

/**
 * Which country a place is in. The borders are from Natural Earth, public domain, right to about 2 km in Europe and 6 km elsewhere.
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

    fun name(country: String): String = Locale.of("", country).getDisplayCountry(Locale.ENGLISH)
}
