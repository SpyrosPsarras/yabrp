package yabrp.android.drive

import yabrp.shared.api.FoundCharger
import yabrp.shared.api.LiveStatus
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Plan
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// A car does not stop while the server plans. This is what follows from that. Plain Kotlin, without Android.

/** A demo drives at most this much faster than a real car while an answer is on its way: 8 seconds are then 1.2 km. */
internal const val DEMO_ANSWER_TIMES = 5

/** Nobody knows yet how long the server takes. */
internal const val FIRST_ANSWER_S = 8.0
private const val SHORTEST_LEAD_S = 20.0
private const val LONGEST_LEAD_S = 120.0

/** The driver needs this long to see a turn and take it. */
private const val TURN_S = 12.0
private const val TURN_M = 150.0

/** Two roads are the same as long as they are this close. */
private const val SAME_ROAD_M = 30.0
private const val COMPARE_M = 60_000.0
private const val BATTERY_FITS_POINTS = 3.0

/** The driver looks at a question for this long. Each question that ran out doubles it, so that an open warning does not ask the server all the time. */
internal const val THINK_S = 45.0
internal const val LONGEST_THINK_S = 360.0

/** How far the car gets until the driver has the answer and can take a turn. The last answer took [answerS]. */
fun leadM(speedKmh: Double?, answerS: Double, thinkS: Double = 0.0): Double {
    val speed = speedKmh ?: return 0.0
    return if (speed < STANDS_KMH) 0.0 else speed / 3.6 * ((answerS * 1.5 + TURN_S + 5).coerceIn(SHORTEST_LEAD_S, LONGEST_LEAD_S) + thinkS)
}

private fun sums(line: List<LatLon>) = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)

/** How far the [new] road stays on the [old] one, in metres from the start of the new one. */
fun commonM(old: List<LatLon>, new: List<LatLon>): Double {
    if (old.size < 2 || new.size < 2) return 0.0
    val along = sums(new)
    var at = old.nearest(new.first()).index
    for (i in new.indices) {
        val spot = old.nearest(new[i], at, min(at + 300, old.lastIndex))
        if (spot.distanceM > SAME_ROAD_M) return if (i == 0) 0.0 else along[i - 1]
        at = spot.index
        if (along[i] > COMPARE_M) return COMPARE_M
    }
    return along.last()
}

/**
 * Up to where on the old road the new plan can be taken, in metres from where it was asked for, or null when it is too late now.
 * [drivenM] is how far the car came since then.
 */
fun lastChanceM(old: Plan, new: Plan, drivenM: Double, speedKmh: Double, batteryNow: Double): Double? {
    val expected = new.battery.let { line -> line.firstOrNull { it.distanceM >= drivenM } ?: line.last() }.percent
    if (abs(expected - batteryNow) > BATTERY_FITS_POINTS) return null
    val until = commonM(decodePolyline(old.polyline), decodePolyline(new.polyline)) - max(TURN_M, speedKmh / 3.6 * TURN_S)
    return until.takeIf { drivenM <= it }
}

/** Whether a car that left the road is on the road of [new]. */
fun onRoad(new: Plan, here: LatLon) = decodePolyline(new.polyline).let { it.size > 1 && it.nearest(here).distanceM < 60 }

// ---- What happens when the driver does nothing

private const val EMERGENCY_PERCENT = 3.0
private const val SOON_M = 15_000.0
private const val NOW_M = 5_000.0
private const val DETOUR = 1.4

/** How bad a low battery is. It only goes up, until the warning ends. */
data class Urgency(
    /** 0 there is time, 1 the last charger in reach comes within 15 km, 2 within 5 km, 3 no charger is in reach any more. */
    val level: Int,
    val text: String,
    /** The chargers on this road are not known yet. */
    val looks: Boolean = false,
)

/** A place to charge beside the road of the plan. */
data class Beside(val name: String, val atM: Double, val besideM: Double)

fun beside(found: List<FoundCharger>, fromM: Double) = found.map { Beside(it.charger.run { if (network == null || name.startsWith(network!!, ignoreCase = true)) name else "$network $name" }, fromM + it.alongM, it.besideM) }

/** The chargers of the other plans, for a phone without a signal. */
fun beside(plan: Plan): List<Beside> {
    val line = decodePolyline(plan.polyline)
    if (line.size < 2) return emptyList()
    val along = sums(line)
    val scale = (plan.profile?.distanceM?.sum() ?: return emptyList()) / max(along.last(), 1.0)
    return plan.alternatives.flatMap { it.stops }.filter { it.charger != null }.distinctBy { it.name }.map { stop ->
        val spot = line.nearest(LatLon(stop.lat, stop.lon))
        Beside(stop.name, (along[spot.index] + (along.getOrElse(spot.index + 1) { along.last() } - along[spot.index]) * spot.part) * scale, spot.distanceM)
    }.filter { it.besideM < 3_000 }
}

/** The road ahead has none. The server also looks behind the car and beside the road. */
internal const val NO_CHARGER_AHEAD = 3

/**
 * [percentAt] is the battery at a place of the road, and [wayPercent] what a metre beside it costs. Without the [complete] list of
 * chargers it does not say that there is none.
 */
fun urgency(status: LiveStatus, next: Int, chargers: List<Beside>, complete: Boolean, before: Int, wayPercent: Double, percentAt: (Double) -> Double): Urgency? {
    val stop = status.stops.firstOrNull { it.index == next } ?: return null
    if (stop.arrivalPercent >= EMERGENCY_PERCENT) return Urgency(before, "You still reach ${stop.name.substringBefore(',')} with ${stop.arrivalPercent.toInt()}%.")
    // At the edge of the reach a charger comes and goes. After "none" it needs a bit more to count again.
    val least = EMERGENCY_PERCENT + if (before == 3) 2 else 0
    val last = chargers.filter { it.atM > status.distanceM + TURN_M && it.atM < status.distanceM + stop.distanceM }
        .filter { percentAt(it.atM) - it.besideM * DETOUR * wayPercent >= least }.maxByOrNull { it.atM }
    if (last == null && !complete) return Urgency(before, "Looking for the chargers on this road.", looks = true)
    if (last == null) return Urgency(NO_CHARGER_AHEAD, "yabrp knows no charger in reach on the road ahead. Drive slowly.")
    val left = last.atM - status.distanceM
    val level = max(if (before == 3) 0 else before, if (left < NOW_M) 2 else if (left < SOON_M) 1 else 0)
    return Urgency(level, "The last charger you can reach is ${last.name}, in ${yabrp.android.kilometres(left)}.")
}
