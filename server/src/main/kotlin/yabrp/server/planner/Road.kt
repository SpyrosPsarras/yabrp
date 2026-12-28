package yabrp.server.planner

import yabrp.shared.plan.PlanFerry
import kotlin.math.max
import kotlin.math.min

/** A ferry between the points [from] and [to] of a road. */
internal class Crossing(val from: Int, val to: Int, val name: String?, val boardingS: Double)

/**
 * A driven road, cut into segments. [along] and [seconds] count from the start, one value per point.
 * [legEnds] holds the point where each leg ends.
 */
internal class Road(
    val points: List<LatLon>,
    val along: DoubleArray,
    val seconds: DoubleArray,
    val legEnds: List<Int>,
    segmentWh: DoubleArray,
    val ferries: List<Crossing> = emptyList(),
) {
    /** Energy used from the start to each point. */
    val used = DoubleArray(points.size)

    init {
        for (i in segmentWh.indices) used[i + 1] = used[i] + segmentWh[i]
    }

    // Row k holds the extreme of 2^k values, so any range is the extreme of two lookups.
    private val highest = table { a, b -> max(a, b) }
    private val lowest = table { a, b -> min(a, b) }

    fun mostUsed(from: Int, to: Int): Double {
        val row = 31 - (to - from + 1).countLeadingZeroBits()
        return max(highest[row][from], highest[row][to + 1 - (1 shl row)])
    }

    fun leastUsed(from: Int, to: Int): Double {
        val row = 31 - (to - from + 1).countLeadingZeroBits()
        return min(lowest[row][from], lowest[row][to + 1 - (1 shl row)])
    }

    private inline fun table(pick: (Double, Double) -> Double): List<DoubleArray> {
        val rows = mutableListOf(used)
        var width = 1
        while (width * 2 <= used.size) {
            val row = rows.last()
            rows += DoubleArray(used.size - width * 2 + 1) { pick(row[it], row[it + width]) }
            width *= 2
        }
        return rows
    }
}

/** The way between the road and a charger, one direction. */
internal class Detour(val distanceM: Double, val seconds: Double, val wh: Double) {
    companion object {
        val NONE = Detour(0.0, 0.0, 0.0)
    }
}

/** Battery % at the end of a leg and at its lowest point. */
internal class Walk(val end: Double, val lowest: Double)

/** The drive from one stop to the next, along [road] from point [from] to point [to]. */
internal class Leg(
    val road: Road,
    val from: Int,
    val to: Int,
    private val batteryWh: Double,
    private val wayOut: Detour = Detour.NONE,
    private val wayIn: Detour = Detour.NONE,
    /** A route source gave this road. Otherwise the ways to the chargers are guesses. */
    val measured: Boolean = false,
) {
    val distanceM get() = wayOut.distanceM + road.along[to] - road.along[from] + wayIn.distanceM
    val wh get() = wayOut.wh + road.used[to] - road.used[from] + wayIn.wh
    val seconds get() = wayOut.seconds + road.seconds[to] - road.seconds[from] + wayIn.seconds

    /** The ferries on the way, for a car that leaves with [start] %. */
    fun ferries(start: Double): List<PlanFerry> = road.ferries.filter { it.from >= from && it.to <= to }.map { ferry ->
        var percent = start
        val after = wayOut.distanceM + road.along[ferry.from] - road.along[from]
        battery(start) { distance, now -> if (distance <= after) percent = now }
        PlanFerry(
            ferry.name,
            crossingMinutes = (road.seconds[ferry.to] - road.seconds[ferry.from] - ferry.boardingS) / 60,
            boardingMinutes = ferry.boardingS / 60,
            distanceM = road.along[ferry.to] - road.along[ferry.from],
            afterM = after,
            afterMinutes = (wayOut.seconds + road.seconds[ferry.from] - road.seconds[from]) / 60,
            batteryPercent = percent,
            fromLat = road.points[ferry.from].lat,
            fromLon = road.points[ferry.from].lon,
            toLat = road.points[ferry.to].lat,
            toLon = road.points[ferry.to].lon,
        )
    }

    /** The battery walk of design 8.2. */
    fun walk(start: Double): Walk {
        val atRoad = start - percent(wayOut.wh)
        val base = road.used[from]
        if (atRoad - percent(road.leastUsed(from, to) - base) <= 100) {
            val end = atRoad - percent(road.used[to] - base + wayIn.wh)
            return Walk(end, minOf(start, end, atRoad - percent(road.mostUsed(from, to) - base)))
        }
        // Regeneration would overfill the battery somewhere, so every segment counts.
        var lowest = start
        var end = start
        battery(start) { _, percent ->
            lowest = min(lowest, percent)
            end = percent
        }
        return Walk(end, lowest)
    }

    /** Calls [visit] with the distance from the start of the leg and the battery %, for each point and for the end. */
    inline fun battery(start: Double, visit: (Double, Double) -> Unit) {
        var percent = start - percent(wayOut.wh)
        visit(wayOut.distanceM, percent)
        for (i in from + 1..to) {
            percent = min(100.0, percent - percent(road.used[i] - road.used[i - 1]))
            visit(wayOut.distanceM + road.along[i] - road.along[from], percent)
        }
        visit(distanceM, percent - percent(wayIn.wh))
    }

    fun percent(wh: Double) = wh / batteryWh * 100
}
