package yabrp.android.drive

import androidx.annotation.DrawableRes
import yabrp.android.R
import yabrp.android.chargesNear
import yabrp.android.clock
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
import yabrp.shared.geo.eastM
import yabrp.shared.geo.northM
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.skippedAgain
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A stop counts as reached this close to it, as in [yabrp.shared.live.TripTracker]. */
internal const val AT_STOP_M = 500.0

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
val DriveState.ferries: List<Pair<PlanFerry, Double>> get() {
    val next = ahead.firstOrNull() ?: return emptyList()
    val stop = plan?.plan?.stops?.getOrNull(next.index) ?: return emptyList()
    val driven = stop.distanceM - next.distanceM
    return stop.ferries.map { it to it.afterM - driven }.filter { (ferry, toPort) -> toPort + ferry.distanceM > 100 }
}

/** The ferry that the car is on. */
val DriveState.aboard: PlanFerry? get() = ferries.firstOrNull()?.first?.takeIf { status?.onFerry == true }

/** On the ferry, or in the queue for it. Below deck there is no GPS, so for the phone the car can still be in the queue. */
val DriveState.atPort get() = status?.onFerry == true || ferries.firstOrNull()?.let { (_, toPort) -> toPort < AT_STOP_M } == true

/** Near a charger of the plan and not on the move. */
val DriveState.atCharger get() = ahead.firstOrNull()?.let { it.distanceM < AT_STOP_M && chargesAt(it) } == true && (speedKmh ?: 0.0) < STANDS_KMH

/** At the charger, and the car or the driver says that it charges. */
val DriveState.charging get() = atCharger && filling

/** The battery is low at a charger and nothing says that it charges. A slow charge without a dongle looks like that, so the driver can say it. */
val DriveState.mayCharge get() = asks && low != null && atCharger && !charging

/** After two tries without a road the screen stays calm and says what is known, also while yabrp tries again. */
val DriveState.looksForRoad get() = rerouting && noRoad < 2 && !guess && !toRoad
val DriveState.foundNoRoad get() = noRoad >= 2 && !guess && !toRoad

const val NO_ROAD = "No new road yet"
const val TO_ROAD = "Drive to the road"
/** Until the checks 5 and 6 on the owner's car have passed (issue 16). */
const val UNPLUG_SHORT = "Unplug dongle"
const val UNPLUG = "Unplug the dongle when you leave the car locked and charging."
const val NO_TURNS = "No turns yet"
const val GUESSED = "The road service did not answer, so the road is a guess. yabrp asks again."
const val ON_WATER = "On the water? yabrp goes on when you land."

/** The charger to stop at now. [metres] is the straight way, and [turnDeg] where it is as the driver sees it: 0 is ahead, 90 to the right. */
data class Goal(val stop: PlanStop, val index: Int, val metres: Double, val turnDeg: Double?)

/** So near the card, the map and the voice are about the charger. */
private const val NEAR_M = 1_000.0

/** The way back to a charger that the car has driven past can be longer. */
private const val BACK_M = 3_000.0

/** The next charge stop, on the way there. Null when it is far, and when the car stands there already. */
fun DriveState.goal(): Goal? {
    val withinM = if (missed) BACK_M else NEAR_M
    val here = position ?: return null
    val next = ahead.firstOrNull()?.takeIf { chargesAt(it) && it.index == status?.chargeStop } ?: return null
    if (atCharger || arrived || aboard != null) return null
    val stop = plan!!.plan.stops[next.index]
    val place = LatLon(stop.lat, stop.lon)
    val metres = distanceM(here, place).takeIf { it <= withinM } ?: return null
    return Goal(stop, next.index, metres, headingDeg?.let { (Math.toDegrees(atan2(eastM(here, place), northM(here, place))) - it).mod(360.0) })
}

val DriveState.missed get() = status?.pastChargeStop == true && !leftBefore

/** "240 m ahead to the right". */
fun Goal.where(): String {
    val far = if (metres >= 950) "1 km" else "${(metres / 10).roundToInt() * 10} m"
    val side = when (((turnDeg ?: return far) / 45).roundToInt() % 8) { 0 -> "ahead"; 1 -> "ahead to the right"; 2 -> "to the right"; 3 -> "behind you to the right"; 4 -> "behind you"; 5 -> "behind you to the left"; 6 -> "to the left"; else -> "ahead to the left" }
    return "$far $side"
}

/** "Recharge, 4 plugs, 150 kW". */
fun chargerFacts(stop: PlanStop) = stop.charger?.run { listOfNotNull(network?.takeIf { it !in stop.name }, yabrp.android.plugs(plugs), "${powerKw.roundToInt()} kW").joinToString(", ") }.orEmpty()

/** The minutes from here to each stop ahead: driving to it, and then charging and waiting there. */
fun legs(plan: Plan, status: LiveStatus, passed: Int = 0): List<Pair<Double, Double>> {
    val extra = plan.totals?.let { all -> (all.totalMinutes - all.driveMinutes - all.chargeMinutes - plan.stops.sumOf { it.waitMinutes }) / plan.stops.count { it.charger != null && !it.chargesNear }.coerceAtLeast(1) } ?: 0.0
    var before = 0.0
    return status.stops.filter { it.index > passed }.map { ahead ->
        val stop = plan.stops[ahead.index]
        val share = if (stop.distanceM > 0) ((ahead.distanceM - before) / stop.distanceM).coerceIn(0.0, 1.0) else 0.0
        before = ahead.distanceM
        stop.driveMinutes * share / status.correction.speed to stop.chargeMinutes + stop.waitMinutes + if (stop.charger != null && !stop.chargesNear) extra else 0.0
    }
}

fun minutesLeft(plan: Plan, status: LiveStatus) = legs(plan, status).sumOf { (drive, stay) -> drive + stay }

/** To the next stop. */
fun DriveState.minutesToNext() = legs(plan!!.plan, status!!, passed).first().first

/** The rest of the charging, or all of it as long as nobody knows that the car charges. It goes as fast as the plan says. */
fun DriveState.chargeMinutesLeft(): Double {
    val stop = plan!!.plan.stops[ahead.first().index]
    val (from, to) = (stop.arrivalPercent ?: 0.0) to (stop.departurePercent ?: 0.0)
    return if (to <= from) 0.0 else stop.chargeMinutes * ((to - status!!.batteryPercent) / (to - from)).coerceIn(0.0, 1.0)
}

/** "Stay under 80 km/h to arrive with 12%". */
fun DriveState.slowerText() = status?.slower?.let { "Stay under ${it.maxKmh} km/h to arrive with ${percent(it.arrivalPercent)}" }

/** The same in one word, as under the battery slider. */
fun sourceWord(status: LiveStatus, typed: Boolean = false) = (if (typed) "You" else if (status.batteryLive || status.batteryAgeS != null) "Car" else "Estimate").let { word -> status.batteryAgeS?.takeIf { it >= 60 }?.let { "$word · ${duration(it / 60.0)}" } ?: word }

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
    val ahead = state.ahead
    val stop = plan.stops[ahead.firstOrNull()?.index ?: 1]
    val target = stop.departurePercent?.takeIf { stop.chargeMinutes > 0 }
    val planned = percent(stop.arrivalPercent ?: 0.0)
    if (status?.offRoute == true) return Facts(R.drawable.ic_route, battery, batterySource(status, state.typed), "Off the planned road", "", 0.0, "", "", null, false)
    val icon = if (stop.charger != null) R.drawable.ic_zap else if (stop.kind == StopKind.DESTINATION) R.drawable.ic_flag else if (stop.meal) R.drawable.ic_utensils else R.drawable.ic_map_pin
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

/** A plan with a month or typed weather does not start a drive. */
const val TRY_WEATHER = "This plan has weather to try. Plan it with the forecast."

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

/** Why a warning has no other plan, in few words. */
fun noOfferText(why: NoOffer) = when (why) {
    NoOffer.OFFLINE -> "No network. yabrp tries again."
    NoOffer.SLOW -> "Slow network. yabrp tries again."
    NoOffer.SAME -> "No better plan."
    NoOffer.NO_CHARGER -> "No charger in reach."
    NoOffer.SERVER -> "Your server cannot plan now. yabrp tries again."
}

/** What a new plan costs, a line for each: "19 h 47 min longer" and "11 more charge stops". */
fun Offer.costs(): List<String> {
    val minutes = savedMinutes.roundToInt()
    val stops = added.size - removed.size
    return listOfNotNull(
        if (minutes == 0) "Same time" else if (minutes > 0) "${duration(savedMinutes)} shorter" else "${duration(-savedMinutes)} longer",
        if (stops == 0) null else "${abs(stops)} ${if (stops > 0) "more" else "fewer"} charge ${if (abs(stops) == 1) "stop" else "stops"}",
    )
}

/** "Arrive Sun 18:40 with 23%", the day when it is not today. */
fun Offer.arrival(): String {
    val now = System.currentTimeMillis()
    return "Arrive ${clock(now + ((response.plan.totals?.totalMinutes ?: 0.0) * 60_000).toLong(), now)}" + (response.plan.stops.lastOrNull()?.arrivalPercent?.let { " with ${percent(it)}" } ?: "")
}

/** The new chargers beside the place that the driver asked for. */
val Offer.chargers get() = added.filterNot { stop?.chargeHere == true && distanceM(LatLon(it.lat, it.lon), LatLon(stop.lat, stop.lon)) < 100 }

/** What the driver can do when the server cannot make a new plan. It uses only what the phone knows. */
fun offlineAdvice(plan: Plan, status: LiveStatus): String {
    val start = "No connection to your server, so no new plan."
    val again = "Tap Replan again when there is a signal."
    if (status.offRoute) return "$start Go back to the planned road. $again"
    val profile = plan.profile
    val next = status.stops.firstOrNull { it.distanceM > AT_STOP_M }
    if (profile == null || next == null) return "$start $again"
    val target = status.distanceM + next.distanceM
    // The margin below which yabrp warns, or the advice would say that all is well right after a warning.
    val goal = next.minimumPercent + 3
    if (next.arrivalPercent >= goal) return "$start The old plan still works: you arrive at ${next.name} with ${percent(next.arrivalPercent)}. $again"

    val slower = status.slower
    val charger = otherCharger(plan, status, target, profile)
    val advice = listOfNotNull(
        slower?.let { "Stay under ${it.maxKmh} km/h, then you arrive at ${next.name} with ${percent(it.arrivalPercent)}." },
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

/** The charger that [plan] needs although the driver skipped it. Null when there is none, or when the plan [before] had it too and he knows it. */
fun skippedBefore(plan: Plan, before: Plan?) = plan.skippedAgain?.takeIf { it != before?.skippedAgain }?.substringBefore(',')
