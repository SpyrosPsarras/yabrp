package yabrp.server.planner

import yabrp.shared.geo.distanceM
import kotlin.math.max
import kotlin.math.min

/** The car needs some road before a stop to leave the old plan. */
private const val BEFORE_STOP_M = 300.0

/**
 * For a car that goes on while the server plans. The first [aheadM] metres stay those of the running plan, and the source is asked
 * for a road from there, in the driving direction. So the new plan starts under the car, and its first new turn is still ahead.
 */
internal class RoadAhead(private val source: RouteSource, old: Route, distanceM: Double, aheadM: Double) : RouteSource by source {
    private val kept = old.part(distanceM, old.lastBefore(distanceM, distanceM + aheadM))
    private val line = kept.flatMap { it.points }

    /** Where the new road starts. Null when the car is too close to a stop or a ferry. */
    private val start = line.lastOrNull()
    private val heading = line.lastOrNull()?.let { end -> line.lastOrNull { distanceM(it, end) > 20 }?.let { headingDeg(it, end) } }

    override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
        if (start == null || waypoints.first() != here) return source.route(waypoints, options)
        val rest = source.route(listOf(start) + waypoints.drop(1), options.copy(headingDeg = heading))
        val first = rest.legs.first()
        val seconds = kept.sumOf { it.staticDurationS }
        val leg = RouteLeg(first.distanceM + kept.sumOf { it.distanceM }, first.durationS + seconds, first.staticDurationS + seconds, kept + first.steps)
        return Route(line + rest.points, listOf(leg) + rest.legs.drop(1))
    }

    /** The first waypoint of the requests that begin at the car. The later parts of a long trip begin elsewhere. */
    var here: LatLon? = null
}

/** The furthest place up to [toM] before the next stop and the next ferry. */
private fun Route.lastBefore(fromM: Double, toM: Double): Double {
    var passed = 0.0
    var last = toM
    for (leg in legs) {
        for (step in leg.steps) {
            if (step.ferry && passed + step.distanceM > fromM) last = min(last, passed - BEFORE_STOP_M)
            passed += step.distanceM
        }
        if (passed > fromM) return min(last, passed - BEFORE_STOP_M)
    }
    return last
}

/** The steps between two places, in metres from the start. A turn belongs to the part when it is still ahead. */
internal fun Route.part(fromM: Double, toM: Double): List<RouteStep> {
    var passed = 0.0
    return legs.flatMap { it.steps }.mapNotNull { step ->
        val (start, length) = passed to step.distanceM
        passed += length
        val from = max(fromM, start) - start
        val to = min(toM, passed) - start
        if (length <= 0 || step.points.isEmpty() || to - from < 1) return@mapNotNull null
        step.copy(
            distanceM = to - from, staticDurationS = step.staticDurationS * (to - from) / length, points = step.points.part(from / length, to / length),
            turn = step.turn.takeIf { from <= 0 }, pace = step.pace?.part(from, to),
        )
    }
}

/** A line between two shares of its length. */
private fun List<LatLon>.part(from: Double, to: Double): List<LatLon> {
    val sums = zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    fun at(metres: Double): LatLon {
        val i = sums.binarySearch(metres).let { if (it >= 0) it else -it - 2 }.coerceIn(0, max(0, size - 2))
        val length = sums.getOrElse(i + 1) { sums[i] } - sums[i]
        return if (length <= 0) this[i] else between(this[i], this[i + 1], ((metres - sums[i]) / length).coerceIn(0.0, 1.0))
    }
    val (start, end) = from * sums.last() to to * sums.last()
    return listOf(at(start)) + filterIndexed { i, _ -> sums[i] > start + 0.1 && sums[i] < end - 0.1 } + at(end)
}

/** The speeds of a part, counted from its start. */
internal fun Pace.part(from: Double, to: Double): Pace? {
    if (metres.isEmpty() || to <= from) return null
    val inside = metres.filter { it > from + 1 && it < to - 1 } + to
    val start = if (from <= 0) 0.0 else at(from)
    return Pace(inside.map { it - from }.toDoubleArray(), inside.map { at(it) - start }.toDoubleArray()).takeIf { it.seconds.last() > 0 }
}
