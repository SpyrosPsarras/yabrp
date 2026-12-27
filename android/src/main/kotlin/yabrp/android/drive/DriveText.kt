package yabrp.android.drive

import androidx.annotation.DrawableRes
import yabrp.android.R
import yabrp.android.duration
import yabrp.android.kilometres
import yabrp.android.percent
import yabrp.shared.api.ArrivalChange
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.StopForecast
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.StopKind
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A stop counts as reached this close to it, as in [yabrp.shared.live.TripTracker]. */
private const val AT_STOP_M = 500.0

const val FERRY_FIRST = "First the ferry"

/** A smaller change of the arrival is no news. */
private const val NEWS_POINTS = 2.0

/** What the driver sees, on the phone and in the car. */
data class Facts(
    @DrawableRes val icon: Int,
    val battery: String,
    val source: String,
    val next: String,
    val distance: String,
    /** The road to it in metres, without the sea. */
    val roadM: Double,
    val arrival: String,
    val planned: String,
    /** What comes after that. */
    val then: String?,
    val atCharger: Boolean,
)

private fun DriveState.chargesAt(stop: StopForecast) = (plan?.plan?.stops?.getOrNull(stop.index)?.chargeMinutes ?: 0.0) > 0

/** The ferries before the next stop that are not behind the car, with the metres to the port. */
private val DriveState.ferries: List<Pair<PlanFerry, Double>> get() {
    val next = status?.stops?.firstOrNull() ?: return emptyList()
    val stop = plan?.plan?.stops?.getOrNull(next.index) ?: return emptyList()
    val driven = stop.distanceM - next.distanceM
    return stop.ferries.map { it to it.afterM - driven }.filter { (ferry, toPort) -> toPort + ferry.distanceM > 100 }
}

/** The ferry that the car is on. */
val DriveState.aboard: PlanFerry? get() = ferries.firstOrNull()?.first?.takeIf { status?.onFerry == true }

/** On the ferry, or in the queue for it. Below deck there is no GPS, so for the phone the car can still be in the queue. */
val DriveState.atPort get() = status?.onFerry == true || ferries.firstOrNull()?.let { (_, toPort) -> toPort < AT_STOP_M } == true

val DriveState.atCharger get() = status?.stops?.firstOrNull()?.let { it.distanceM < AT_STOP_M && chargesAt(it) } == true

fun batterySource(status: LiveStatus?, typed: Boolean = false): String {
    val age = status?.batteryAgeS
    return when {
        status == null -> "Waiting for GPS"
        status.batteryLive -> if (typed) "typed by you" else "live from the car"
        age != null && typed -> "estimate, typed by you ${duration(age / 60.0)} ago"
        age != null -> "estimate, last value from the car ${duration(age / 60.0)} ago"
        else -> "estimate from the plan"
    }
}

fun facts(state: DriveState): Facts {
    val plan = state.plan!!.plan
    val status = state.status
    val battery = percent(status?.batteryPercent ?: plan.battery.first().percent)
    val ahead = status?.stops.orEmpty()
    val stop = plan.stops[ahead.firstOrNull()?.index ?: 1]
    val target = stop.departurePercent?.takeIf { stop.chargeMinutes > 0 }
    val planned = percent(stop.arrivalPercent ?: 0.0)
    if (status?.offRoute == true) return Facts(R.drawable.ic_route, battery, batterySource(status, state.typed), "Off the planned road", "", 0.0, "", "", null, false)
    val icon = if (stop.charger != null) R.drawable.ic_zap else if (stop.kind == StopKind.DESTINATION) R.drawable.ic_flag else R.drawable.ic_map_pin
    val seas = state.ferries
    // The sea is not a road to drive.
    val road = max(0.0, (ahead.firstOrNull()?.distanceM ?: stop.distanceM) - (if (status == null) stop.ferries.map { it to 0.0 } else seas).sumOf { (ferry, toPort) -> ferry.distanceM + min(0.0, toPort) })
    val arrive = "arrive ${percent(ahead.firstOrNull()?.arrivalPercent ?: stop.arrivalPercent ?: 0.0)}"
    state.aboard?.let { ferry ->
        return Facts(R.drawable.ic_ship, battery, "stays the same on board", ferry.name ?: "Ferry", "", road, "", "", "After the port: ${stop.name}, ${kilometres(road)}, $arrive", false)
    }
    if (state.arrived) return Facts(icon, battery, batterySource(status, state.typed), stop.name, "", 0.0, "You have arrived", "planned with $planned", null, false)
    if (state.atCharger) {
        val after = ahead.getOrNull(1)
        return Facts(icon, battery, batterySource(status, state.typed), stop.name, "", 0.0, "Charge to ${percent(target ?: 0.0)} here", "about ${duration(stop.chargeMinutes)}", after?.let { "Then: ${it.name}, ${kilometres(it.distanceM)}" }, true)
    }
    val charger = ahead.drop(1).firstOrNull { state.chargesAt(it) }
    val sea = seas.firstOrNull()?.let { (ferry, toPort) -> if (state.atPort) "Wait for the ferry ${ferry.name.orEmpty()}. The battery stays the same on board" else "$FERRY_FIRST ${ferry.name.orEmpty()}, in ${kilometres(toPort)}".replace(" ,", ",") }
    val then = when {
        sea != null -> sea
        target != null -> "Then charge to ${percent(target)}, ${duration(stop.chargeMinutes)}"
        charger != null -> "Next charger: ${charger.name}, ${kilometres(charger.distanceM)}, arrive ${percent(charger.arrivalPercent)}"
        else -> null
    }
    val forecast = ahead.firstOrNull()
    return Facts(
        icon, battery, batterySource(status, state.typed), stop.name, kilometres(road), road,
        "Arrive ${percent(forecast?.arrivalPercent ?: stop.arrivalPercent ?: 0.0)}", "plan $planned", then, false,
    )
}

/** The biggest cause of a change that is worth telling. [forecast] is the text for the weather. */
fun reason(why: ArrivalChange, forecast: String): String? {
    val all = why.untilNow + why.weather + why.speed + why.driving
    if (abs(all) < NEWS_POINTS) return null
    fun text(points: Double, worse: String, better: String) = if (points < 0) worse else better
    return listOf(
        why.untilNow to text(why.untilNow, "used more than planned so far", "used less than planned so far"),
        why.weather to forecast,
        why.speed to text(why.speed, "you drive faster than planned", "you drive slower than planned"),
        why.driving to text(why.driving, "the car needs more than planned", "the car needs less than planned"),
    ).filter { (points, _) -> points * all > 0 }.maxByOrNull { (points, _) -> abs(points) }?.second
}

/** What a new forecast changed the most. */
fun forecastChange(old: EnergyProfile?, new: EnergyProfile?): String {
    if (old == null || new == null) return "the forecast changed"
    return listOf(
        new.airWh.sum() - old.airWh.sum() to "wind",
        new.rollWh.sum() - old.rollWh.sum() to "rain",
        new.heatWh.sum() - old.heatWh.sum() to "heating or cooling",
    ).maxBy { (wh, _) -> abs(wh) }.let { (wh, what) -> if (wh == 0) "the forecast changed" else "${if (wh > 0) "more" else "less"} $what than forecast" }
}

fun nextStop(plan: Plan): String = plan.stops.getOrNull(1)?.let { "Next: ${it.name}, ${kilometres(it.distanceM)}, arrive ${percent(it.arrivalPercent ?: 0.0)}." }.orEmpty()

/** Battery points for a part of the road. */
private fun points(profile: EnergyProfile, fromM: Double, toM: Double, correction: Correction): Double {
    var at = 0.0
    var wh = 0.0
    for (i in profile.distanceM.indices) {
        val end = at + profile.distanceM[i]
        val part = max(0.0, min(end, toM) - max(at, fromM)) / max(end - at, 1.0)
        if (part > 0) wh += part * correction.wh(profile.airWh[i].toDouble(), profile.rollWh[i].toDouble(), profile.hillWh[i].toDouble(), profile.heatWh[i].toDouble())
        at = end
    }
    return wh / profile.batteryWh * 100
}

/** What the driver can do when the server cannot make a new plan. It uses only what the phone knows. */
fun offlineAdvice(plan: Plan, status: LiveStatus): String {
    val start = "No connection to your server, so no new plan."
    val again = "Tap Replan again when there is a signal."
    if (status.offRoute) return "$start Go back to the planned road. $again"
    val profile = plan.profile
    val next = status.stops.firstOrNull { it.distanceM > AT_STOP_M }
    if (profile == null || next == null) return "$start $again"
    val target = status.distanceM + next.distanceM
    fun use(slower: Double) = points(profile, status.distanceM, target, status.correction.copy(speed = max(0.5, status.correction.speed * slower)))
    // From the forecast that the panel shows, so that both say the same.
    fun arrival(slower: Double) = next.arrivalPercent + use(1.0) - use(slower)
    // The margin below which yabrp warns, or the advice would say that all is well right after a warning.
    val goal = next.minimumPercent + 3
    if (arrival(1.0) >= goal) return "$start The old plan still works: you arrive at ${next.name} with ${percent(arrival(1.0))}. $again"

    val slower = listOf(5, 10, 15, 20, 25, 30).firstOrNull { arrival(1 - it / 100.0) >= goal }
    val charger = otherCharger(plan, status, target, profile)
    val advice = listOfNotNull(
        slower?.let { "Drive about $it% slower, then you arrive at ${next.name} with ${percent(arrival(1 - it / 100.0))}." },
        charger?.let { (name, metres) -> "${if (slower == null) "Charge" else "Or charge"} at $name, in ${kilometres(metres)}." },
    )
    return "$start ${advice.joinToString(" ").ifEmpty { "Slower is not enough. Find a charger before ${next.name}, for example in Google Maps." }} $again"
}

/** The last charger of another way to charge that is on this road, before the next stop, and in reach. */
private fun otherCharger(plan: Plan, status: LiveStatus, targetM: Double, profile: EnergyProfile): Pair<String, Double>? {
    val line = decodePolyline(plan.polyline)
    if (line.size < 2) return null
    val sums = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    val scale = profile.distanceM.sum() / max(sums.last(), 1.0)
    return plan.alternatives.flatMap { it.stops }.filter { it.charger != null }.distinctBy { it.name }.mapNotNull { stop ->
        val spot = line.nearest(LatLon(stop.lat, stop.lon))
        val at = (sums[spot.index] + (sums.getOrElse(spot.index + 1) { sums.last() } - sums[spot.index]) * spot.part) * scale
        val left = status.batteryPercent - points(profile, status.distanceM, at, status.correction)
        if (spot.distanceM < 2_000 && at > status.distanceM + AT_STOP_M && at < targetM - AT_STOP_M && left >= 5) stop.name to at - status.distanceM else null
    }.maxByOrNull { it.second }
}
