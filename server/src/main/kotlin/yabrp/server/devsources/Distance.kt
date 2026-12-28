package yabrp.server.devsources

import yabrp.server.planner.LatLon
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Straight-line metres on a round earth. */
internal fun distanceM(a: LatLon, b: LatLon): Double {
    val lat1 = Math.toRadians(a.lat)
    val lat2 = Math.toRadians(b.lat)
    val h = sin((lat2 - lat1) / 2).pow(2) + cos(lat1) * cos(lat2) * sin(Math.toRadians(b.lon - a.lon) / 2).pow(2)
    return 2 * 6_371_000 * asin(sqrt(h))
}
