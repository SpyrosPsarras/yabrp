package yabrp.server.planner

import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Correction
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.RoadNumber
import yabrp.shared.plan.Turn
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

private const val SEGMENT_M = 200.0

/** Only for a leg without any time. */
private const val FALLBACK_MS = 50 / 3.6

/** The recommended speed on a German motorway without a limit. It counts as the limit there, unless the user has set an own maximum. */
private const val RECOMMENDED_MS = 130 / 3.6

/** For a road without known heights. 95% of the stretches of 50 to 150 km on 9 trips from Norway need no more energy for hills than this. */
internal const val CAREFUL_CLIMB_M_PER_KM = 7

/** With careful weather on top. Together the two cost the e-Golf about 38 Wh/km, as much as both doubts together: the root of 14² + 34². */
internal const val CAREFUL_CLIMB_WITHOUT_WEATHER_M_PER_KM = 5

/** Without a road source, the car goes back to the known road within this distance behind and ahead of it. */
private const val BEHIND_M = 2_000.0
private const val AHEAD_M = 20_000.0

/** Heights of the road in metres, one per point. [guessed] marks the segments between points without a known height. */
internal class Heights(val metres: DoubleArray, val guessed: BooleanArray, val climbMPerKm: Int = CAREFUL_CLIMB_M_PER_KM) {
    fun climb(segment: Int, lengthM: Double) =
        metres[segment + 1] - metres[segment] + if (guessed[segment]) lengthM / 1000 * climbMPerKm else 0.0
}

/**
 * A route cut into segments of at most 200 m, with the car's own speed. Arrays count from the start, one value per point.
 * [drawn] is the length of the drawn line, where [along] is the length the route source gives. [seconds] is the time for the arrival,
 * and [moving] the time at the speed that the energy is for.
 */
internal class Track(val points: List<LatLon>, val along: DoubleArray, val drawn: DoubleArray, val seconds: DoubleArray, val ferry: BooleanArray, val legEnds: List<Int>, val ferries: List<Crossing> = emptyList(), val moving: DoubleArray = seconds) {
    fun road(consumption: Consumption, heights: Heights, correction: Correction, weather: (LatLon) -> Weather): Road {
        val wh = DoubleArray(points.size - 1) { energy(it, consumption, heights, weather).wh(correction) }
        return Road(points, along, seconds, legEnds, wh, ferries)
    }

    /** The energy from a point to the next one. */
    fun energy(segment: Int, consumption: Consumption, heights: Heights, weather: (LatLon) -> Weather) = consumption.segment(
        along[segment + 1] - along[segment],
        moving[segment + 1] - moving[segment],
        heights.climb(segment, along[segment + 1] - along[segment]),
        headingDeg(points[segment], points[segment + 1]),
        weather(points[segment]),
        ferry[segment],
    ).run {
        // The heating runs until the car is there.
        val slower = (seconds[segment + 1] - seconds[segment]) / (moving[segment + 1] - moving[segment]).coerceAtLeast(1e-6)
        if (slower > 1) Energy(airWh, rollWh, hillWh, heatWh * slower) else this
    }
}

/** The rest of this road for a car that has driven [distanceM] of it, through [stops]. */
internal fun Track.rest(stops: List<LatLon>, distanceM: Double, preferences: Preferences): Route {
    // A car that has left the ferry does not go back on board.
    val landed = ferries.filter { along[it.to] <= distanceM + 200 }.maxOfOrNull { it.to } ?: 0
    val from = along.indexOfFirst { it >= distanceM - BEHIND_M }.coerceAtLeast(landed)
    val to = along.indexOfLast { it <= distanceM + AHEAD_M }.coerceAtLeast(from)
    val places = mutableListOf(points.nearest(stops.first(), from, to).index)
    for (stop in stops.subList(1, stops.lastIndex)) places += points.nearest(stop, places.last()).index
    return through(stops, places + points.lastIndex, preferences)
}

/** A route through [places] along this road, with a straight line between the road and a place beside it. */
internal fun Track.through(places: List<LatLon>, indices: List<Int>, preferences: Preferences): Route {
    fun side(from: LatLon, to: LatLon): RouteStep? {
        val metres = distanceM(from, to) * DETOUR_FACTOR
        return if (metres < NEW_ROAD_M) null else RouteStep(metres, metres / DETOUR_MS, listOf(from, to))
    }
    fun part(from: Int, to: Int): RouteStep {
        val sea = ferries.find { from >= it.from && from < it.to }
        // The driver's own speed is in the known times, and the planner puts it in again.
        val time = (seconds[to] - seconds[from]) * if (ferry[from]) 1.0 else preferences.speedPercent / 100
        val length = along[to] - along[from]
        val pace = if (ferry[from]) null else Pace(doubleArrayOf(length), doubleArrayOf((moving[to] - moving[from]) * preferences.speedPercent / 100))
        return RouteStep(length, time, points.subList(from, to + 1), ferry[from], sea?.name, sea?.takeIf { it.from == from }?.boardingS ?: 0.0, pace = pace)
    }
    val legs = (1..places.lastIndex).map { leg ->
        val (from, to) = indices[leg - 1] to indices[leg]
        val road = buildList {
            var at = from
            while (at < to) {
                val next = minOf(to, ferries.find { at >= it.from && at < it.to }?.to ?: (at + 1))
                add(part(at, next))
                at = next
            }
        }
        val steps = listOfNotNull(side(places[leg - 1], points[from])) + road + listOfNotNull(side(points[to], places[leg]))
        val time = steps.sumOf { it.staticDurationS }
        RouteLeg(steps.sumOf { it.distanceM }, time, time, steps)
    }
    val line = legs.flatMap { it.steps }.flatMap { it.points }
    return Route(line.filterIndexed { i, point -> i == 0 || point != line[i - 1] }.ifEmpty { listOf(places.first(), places.last()) }, legs)
}

internal fun cut(route: Route, preferences: Preferences): Track {
    val points = mutableListOf(route.points.first())
    val along = mutableListOf(0.0)
    val drawn = mutableListOf(0.0)
    val seconds = mutableListOf(0.0)
    val moving = mutableListOf(0.0)
    val ferry = mutableListOf<Boolean>()
    val legEnds = mutableListOf<Int>()
    val ferries = mutableListOf<Crossing>()
    for (leg in route.legs) {
        for (step in leg.steps) {
            if (step.distanceM <= 0 || step.points.isEmpty()) continue
            // A hair more than a whole number of segments is only rounding.
            val pieces = ceil(step.distanceM / SEGMENT_M - 1e-6).toInt().coerceAtLeast(1)
            val time = driveSeconds(leg, step, preferences)
            if (step.ferry) {
                val before = ferries.lastOrNull()?.takeIf { it.to == points.lastIndex && it.name == step.name }
                if (before != null) ferries -= before
                ferries += Crossing(before?.from ?: points.lastIndex, points.lastIndex + pieces, step.name, (before?.boardingS ?: 0.0) + step.boardingS)
            }
            val startAlong = along.last()
            val startDrawn = drawn.last()
            val length = step.points.zipWithNext(::distanceM).sum()
            val startSeconds = seconds.last()
            val startMoving = moving.last()
            // At the driver's own speed, and how much longer the source says that it takes.
            val pace = step.pace?.takeIf { !step.ferry }?.driven(preferences)
            val slower = pace?.let { (leg.traffic * step.staticDurationS / step.pace.seconds.last()).coerceAtLeast(1.0) }
            spread(step.points, pieces).forEachIndexed { i, point ->
                val part = (i + 1.0) / pieces
                points += point
                along += startAlong + step.distanceM * part
                drawn += startDrawn + length * part
                val driven = pace?.at(pace.metres.last() * part)
                moving += startMoving + (driven ?: (time * part))
                seconds += startSeconds + if (driven != null) driven * slower!! else time * part
                ferry += step.ferry
            }
        }
        legEnds += points.lastIndex
    }
    return Track(points, along.toDoubleArray(), drawn.toDoubleArray(), seconds.toDoubleArray(), ferry.toBooleanArray(), legEnds, ferries, moving.toDoubleArray())
}

private val RouteLeg.traffic get() = if (durationS > 0 && staticDurationS > 0) durationS / staticDurationS else 1.0

/** The user's percentage of the limit, and never above the user's own maximum. */
private fun Preferences.speed(limitMs: Double): Double {
    val own = maxSpeedKmh?.div(3.6) ?: return min(limitMs, RECOMMENDED_MS) * speedPercent / 100
    return min(limitMs * speedPercent / 100, own)
}

private fun Pace.driven(preferences: Preferences): Pace {
    var sum = 0.0
    return Pace(metres, DoubleArray(metres.size) { i ->
        val length = metres[i] - if (i == 0) 0.0 else metres[i - 1]
        val time = seconds[i] - if (i == 0) 0.0 else seconds[i - 1]
        if (length > 0 && time > 0) sum += length / preferences.speed(length / time)
        sum
    })
}

internal fun Pace.at(metre: Double): Double {
    val next = metres.binarySearch(metre).let { if (it >= 0) it else -it - 1 }
    if (next > metres.lastIndex) return seconds.last()
    val (fromM, fromS) = if (next == 0) 0.0 to 0.0 else metres[next - 1] to seconds[next - 1]
    return fromS + (seconds[next] - fromS) * (metre - fromM) / (metres[next] - fromM).coerceAtLeast(1e-9)
}

/** Traffic slows the whole leg (P47), then the driver's own limits count. */
private fun driveSeconds(leg: RouteLeg, step: RouteStep, preferences: Preferences): Double {
    val traffic = leg.traffic
    if (step.ferry) return step.staticDurationS * traffic
    val speed = when {
        step.staticDurationS > 0 -> step.distanceM / step.staticDurationS / traffic
        // Sources round to whole seconds, so a very short step can have none.
        leg.durationS > 0 -> leg.distanceM / leg.durationS
        else -> FALLBACK_MS
    }
    return step.distanceM / preferences.speed(speed)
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

/** The turns with their place on the drawn line, and an arrival at the end of each leg. Empty when the source tells no turns. */
internal fun turns(route: Route, names: List<String>): List<Turn> {
    var passed = 0.0
    val turns = route.legs.flatMapIndexed { i, leg ->
        leg.steps.mapNotNull { step ->
            step.turn?.copy(lineM = passed).also { passed += step.points.zipWithNext(::distanceM).sum() }
        } + Turn(passed, "Arrive at ${names.getOrNull(i) ?: "the stop"}", "arrive")
    }
    return if (turns.all { it.type == "arrive" }) emptyList() else turns
}

/** The road numbers along the drawn line. Empty when the source tells none. */
internal fun roads(route: Route): List<RoadNumber> {
    var passed = 0.0
    val all = route.legs.flatMap { it.steps }.map { step -> RoadNumber(passed, step.road).also { passed += step.points.zipWithNext(::distanceM).sum() } }
    return all.filterIndexed { i, it -> i == 0 || it.number != all[i - 1].number }.takeIf { some -> some.any { it.number != null } }.orEmpty()
}
