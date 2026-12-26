package yabrp.server.planner

import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Correction
import yabrp.shared.plan.Preferences
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

private const val SEGMENT_M = 200.0

/** Only for a leg without any time. */
private const val FALLBACK_MS = 50 / 3.6

/** For a road without known heights. 95% of the stretches of 50 to 150 km on 9 trips from Norway need no more energy for hills than this. */
internal const val CAREFUL_CLIMB_M_PER_KM = 7

/** Heights of the road in metres, one per point. [guessed] marks the segments between points without a known height. */
internal class Heights(val metres: DoubleArray, val guessed: BooleanArray) {
    fun climb(segment: Int, lengthM: Double) =
        metres[segment + 1] - metres[segment] + if (guessed[segment]) lengthM / 1000 * CAREFUL_CLIMB_M_PER_KM else 0.0
}

/**
 * A route cut into segments of at most 200 m, with the car's own speed. Arrays count from the start, one value per point.
 * [drawn] is the length of the drawn line, where [along] is the length the route source gives.
 */
internal class Track(val points: List<LatLon>, val along: DoubleArray, val drawn: DoubleArray, val seconds: DoubleArray, val ferry: BooleanArray, val legEnds: List<Int>) {
    fun road(consumption: Consumption, heights: Heights, correction: Correction, weather: (LatLon) -> Weather): Road {
        val wh = DoubleArray(points.size - 1) { energy(it, consumption, heights, weather).wh(correction) }
        return Road(points, along, seconds, legEnds, wh)
    }

    /** The energy from a point to the next one. */
    fun energy(segment: Int, consumption: Consumption, heights: Heights, weather: (LatLon) -> Weather) = consumption.segment(
        along[segment + 1] - along[segment],
        seconds[segment + 1] - seconds[segment],
        heights.climb(segment, along[segment + 1] - along[segment]),
        headingDeg(points[segment], points[segment + 1]),
        weather(points[segment]),
        ferry[segment],
    )
}

internal fun cut(route: Route, preferences: Preferences): Track {
    val points = mutableListOf(route.points.first())
    val along = mutableListOf(0.0)
    val drawn = mutableListOf(0.0)
    val seconds = mutableListOf(0.0)
    val ferry = mutableListOf<Boolean>()
    val legEnds = mutableListOf<Int>()
    for (leg in route.legs) {
        for (step in leg.steps) {
            if (step.distanceM <= 0 || step.points.isEmpty()) continue
            // A hair more than a whole number of segments is only rounding.
            val pieces = ceil(step.distanceM / SEGMENT_M - 1e-6).toInt().coerceAtLeast(1)
            val time = driveSeconds(leg, step, preferences)
            val startAlong = along.last()
            val startDrawn = drawn.last()
            val length = step.points.zipWithNext(::distanceM).sum()
            val startSeconds = seconds.last()
            spread(step.points, pieces).forEachIndexed { i, point ->
                val part = (i + 1.0) / pieces
                points += point
                along += startAlong + step.distanceM * part
                drawn += startDrawn + length * part
                seconds += startSeconds + time * part
                ferry += step.ferry
            }
        }
        legEnds += points.lastIndex
    }
    return Track(points, along.toDoubleArray(), drawn.toDoubleArray(), seconds.toDoubleArray(), ferry.toBooleanArray(), legEnds)
}

/** Traffic slows the whole leg (P47), then the driver's own limits count. */
private fun driveSeconds(leg: RouteLeg, step: RouteStep, preferences: Preferences): Double {
    val traffic = if (leg.durationS > 0 && leg.staticDurationS > 0) leg.durationS / leg.staticDurationS else 1.0
    if (step.ferry) return step.staticDurationS * traffic
    val speed = when {
        step.staticDurationS > 0 -> step.distanceM / step.staticDurationS / traffic
        // Sources round to whole seconds, so a very short step can have none.
        leg.durationS > 0 -> leg.distanceM / leg.durationS
        else -> FALLBACK_MS
    }
    val limit = preferences.maxSpeedKmh?.div(3.6) ?: Double.MAX_VALUE
    return step.distanceM / min(speed * preferences.speedPercent / 100, limit)
}

/** [pieces] points at equal distances along the line. The last one is its end. */
private fun spread(line: List<LatLon>, pieces: Int): List<LatLon> {
    val lengths = line.zipWithNext(::distanceM)
    val total = lengths.sum()
    var i = 0
    var passed = 0.0
    return List(pieces) {
        val target = total * (it + 1) / pieces
        while (i < lengths.lastIndex && passed + lengths[i] < target) passed += lengths[i++]
        if (it == pieces - 1 || lengths[i] == 0.0) line.last() else between(line[i], line[i + 1], min(1.0, max(0.0, target - passed) / lengths[i]))
    }
}
