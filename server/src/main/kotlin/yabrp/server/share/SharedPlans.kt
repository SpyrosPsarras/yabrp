package yabrp.server.share

import yabrp.shared.api.SharedBattery
import yabrp.shared.api.SharedCharger
import yabrp.shared.api.SharedPlan
import yabrp.shared.api.SharedStop
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.Plan
import yabrp.shared.plan.StopKind
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt

/** The height of a square of the map in degrees, 5.6 km. */
private const val SQUARE = 0.05

/**
 * The square of a fixed grid that a place is in, about 5.6 km wide and high. A hidden start is only ever this square. Everybody in it gives
 * the same picture, so more links or other directions tell nothing more.
 */
private class Square(place: LatLon) {
    private val row = floor(place.lat / SQUARE)
    private val width = SQUARE / cos((row + 0.5) * SQUARE * PI / 180).coerceAtLeast(0.05)
    private val column = floor(place.lon / width)
    val centre = LatLon((row + 0.5) * SQUARE, (column + 0.5) * width)

    operator fun contains(place: LatLon) = floor(place.lat / SQUARE) == row && floor(place.lon / width) == column
}

/**
 * What somebody with a link may see of a plan that starts at [startMs]. It is a class of its own, so that a new field of the plan does not
 * get out by itself. Without [exactStart] everything inside the square of the start is left out: the road, the names and the exact stops.
 * The metres and the battery count only the road that is shown, because the length of the first leg would lead back to the door.
 */
internal fun shared(plan: Plan, name: String, startMs: Long, expiresMs: Long, exactStart: Boolean): SharedPlan {
    val line = decodePolyline(plan.polyline)
    val start = plan.stops.first().let { LatLon(it.lat, it.lon) }
    val square = if (exactStart) null else Square(start)
    fun hidden(place: LatLon) = square != null && place in square

    // Metres from the start along the drawn line, all of them and those that are shown.
    val all = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    val shown = line.zipWithNext { a, b -> if (hidden(a) || hidden(b)) 0.0 else distanceM(a, b) }.runningFold(0.0, Double::plus)
    val planned = plan.stops.sumOf { it.distanceM }
    /** The shown metres before a place that is [metres] from the start in the plan. */
    fun shownAt(metres: Double): Double {
        if (square == null) return metres
        val at = metres * (all.lastOrNull() ?: 0.0) / planned.coerceAtLeast(1.0)
        val i = all.indexOfFirst { it >= at }
        if (i <= 0) return if (i == 0) 0.0 else shown.lastOrNull() ?: 0.0
        return shown[i - 1] + (shown[i] - shown[i - 1]) * ((at - all[i - 1]) / (all[i] - all[i - 1]).coerceAtLeast(1e-9))
    }

    // What a charge stop takes besides the charging is only in the total.
    val chargers = plan.stops.count { it.charger != null }
    val totals = plan.totals!!
    val extra = if (chargers == 0) 0.0 else (totals.totalMinutes - totals.driveMinutes - totals.chargeMinutes - plan.stops.sumOf { it.waitMinutes }) / chargers
    var minutes = 0.0
    var metres = 0.0
    val stops = plan.stops.mapIndexed { index, stop ->
        val from = shownAt(metres)
        metres += stop.distanceM
        minutes += stop.driveMinutes
        val arrive = minutes
        if (stop.charger != null) minutes += stop.chargeMinutes + extra
        minutes += stop.waitMinutes
        val here = LatLon(stop.lat, stop.lon)
        // A charger is a public place.
        val secret = stop.charger == null && hidden(here)
        val origin = index == 0
        fun time(after: Double) = startMs + (after * 60_000).toLong()
        SharedStop(
            kind = stop.kind,
            name = if (!secret) stop.name else if (origin) "Start" else "Near the start",
            lat = if (secret) square!!.centre.lat else stop.lat,
            lon = if (secret) square!!.centre.lon else stop.lon,
            distanceM = shownAt(metres) - from,
            arriveMs = if (origin) null else time(arrive),
            leaveMs = if (origin && square != null || index == plan.stops.lastIndex) null else time(minutes),
            arrivalPercent = stop.arrivalPercent?.whole(),
            departurePercent = if (origin && square != null) null else stop.departurePercent?.whole(),
            chargeMinutes = stop.chargeMinutes,
            charger = stop.charger?.let { SharedCharger(it.name, it.network, it.powerKw, it.attribution, it.powerKnown) },
            ferries = stop.ferries.mapNotNull { it.name },
        )
    }
    val lines = if (square == null) listOf(line) else buildList {
        var part = mutableListOf<LatLon>()
        for (point in line) {
            if (hidden(point)) {
                if (part.size > 1) add(part)
                part = mutableListOf()
            } else {
                part += point
            }
        }
        if (part.size > 1) add(part)
    }
    val battery = plan.battery.filter { point ->
        val at = point.distanceM * (all.lastOrNull() ?: 0.0) / planned.coerceAtLeast(1.0)
        square == null || line.isNotEmpty() && !hidden(line[all.indexOfFirst { it >= at }.let { if (it < 0) line.lastIndex else it }])
    }.map { SharedBattery(shownAt(it.distanceM), it.percent.whole()) }
    return SharedPlan(name, expiresMs, exactStart, stops, lines.map(::encodePolyline), battery, plan.sources)
}

private fun Double.whole() = roundToInt().toDouble()

/** Without the start when that is hidden. */
internal fun nameOf(plan: Plan, exactStart: Boolean): String {
    val (from, to) = plan.stops.first() to plan.stops.last()
    fun short(name: String) = name.substringBefore(',')
    val home = Square(LatLon(from.lat, from.lon))
    val end = if (!exactStart && to.kind != StopKind.CHARGER && LatLon(to.lat, to.lon) in home) "a round trip" else short(to.name)
    return if (exactStart) "${short(from.name)} to $end" else if (end == "a round trip") "A round trip" else "To $end"
}
