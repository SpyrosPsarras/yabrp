package yabrp.server.planner

import yabrp.shared.api.OtherRoad
import yabrp.shared.api.Position
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.geo.nearest

/** Less than this is the other lane of the same road, or a petrol station. */
private const val APART_M = 200.0

/** Two roads that never get this far apart are no choice for a driver. */
private const val CHOICE_M = 1_500.0
private const val LOOK_EVERY_M = 400.0

/** Where [other] leaves [main], and the place on it that no other road leads over. Null when it is nearly the same road. */
fun otherRoad(main: Route, other: Route): OtherRoad? {
    val along = other.points.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    var next = 0.0
    val looked = other.points.indices.filter { i -> (along[i] >= next).also { if (it) next = along[i] + LOOK_EVERY_M } }.map { other.points[it] to main.points.nearest(other.points[it]) }
    val at = looked.indices.maxByOrNull { looked[it].second.distanceM } ?: return null
    val (via, far) = looked[at]
    if (far.distanceM < CHOICE_M) return null
    // The last place where they are together. Before it they can part for a moment, in a city for example.
    val fork = looked.take(at).lastOrNull { it.second.distanceM < APART_M }?.second?.index ?: 0
    return OtherRoad(
        encodePolyline(other.points), other.legs.sumOf { it.distanceM }, other.legs.sumOf { it.durationS } / 60, Position(via.lat, via.lon),
        main.points.take(fork + 1).zipWithNext(::distanceM).sum(),
    )
}
