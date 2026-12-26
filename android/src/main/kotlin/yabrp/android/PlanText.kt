package yabrp.android

import yabrp.shared.api.Status
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StopKind
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One stop as text, for the phone and the car. */
data class StopLine(val marker: String, val name: String, val battery: String, val drive: String?, val charger: String?, val failed: Boolean)

fun duration(minutes: Double): String {
    val all = minutes.roundToInt()
    return when {
        all < 60 -> "$all min"
        all % 60 == 0 -> "${all / 60} h"
        else -> "${all / 60} h ${all % 60} min"
    }
}

fun kilometres(metres: Double): String = when {
    metres < 995 -> "${(metres / 10).roundToInt() * 10} m"
    metres < 10_000 -> String.format(Locale.ROOT, "%.1f km", metres / 1000)
    else -> "${(metres / 1000).roundToInt()} km"
}

fun percent(value: Double) = "${value.roundToInt()}%"

fun stopLines(stops: List<PlanStop>): List<StopLine> = stops.mapIndexed { i, stop ->
    val arrival = stop.arrivalPercent
    val departure = stop.departurePercent
    StopLine(
        marker = when (i) { 0 -> "A"; stops.lastIndex -> "B"; else -> "$i" },
        name = stop.name.ifBlank { if (stop.kind == StopKind.CHARGER) "Charger" else "Unnamed place" },
        battery = when {
            arrival == null -> departure?.let { "Leave with ${percent(it)}" }.orEmpty()
            arrival < 0 -> "Battery empty before this stop"
            stop.chargeMinutes > 0 && departure != null -> "Arrive ${percent(arrival)}, charge ${duration(stop.chargeMinutes)} to ${percent(departure)}"
            else -> "Arrive ${percent(arrival)}"
        },
        drive = if (i == 0) null else "${kilometres(stop.distanceM)}, ${duration(stop.driveMinutes)}",
        charger = stop.charger?.let { "${it.powerKw.roundToInt()} kW ${it.plug}" + it.network?.let { network -> ", $network" }.orEmpty() },
        failed = !stop.validStep,
    )
}

/** Shorter than on the phone, because a car cuts off long lines. */
fun carLines(stop: PlanStop): List<String> {
    val arrival = stop.arrivalPercent ?: 0.0
    val leave = stop.departurePercent?.takeIf { stop.chargeMinutes > 0 }
    return listOf(
        if (arrival < 0) "Battery empty" else "Arrive ${percent(arrival)}" + leave?.let { ", leave ${percent(it)}" }.orEmpty(),
        (if (leave == null) "" else "Charge ${duration(stop.chargeMinutes)}, ") + "${kilometres(stop.distanceM)} drive",
    )
}

fun title(plan: Plan): String? = if (plan.stops.isEmpty()) null else stopLines(plan.stops).let { "${it.first().name} to ${it.last().name}" }

/** Headline and reason when the plan cannot be driven. */
fun problem(plan: Plan): Pair<String, String>? = when (plan.status) {
    PlanStatus.OK -> null
    PlanStatus.INVALID -> "This plan does not work" to (plan.reason ?: "The battery does not last to one of the stops.")
    PlanStatus.NOTFOUND -> "No plan found" to (plan.reason ?: "Try a higher start battery or a stop in between.")
    PlanStatus.ERROR -> "Cannot plan right now" to explain(plan.code.orEmpty(), plan.reason)
}

/** The cause and what to do about it. */
fun explain(code: String, detail: String?): String {
    val advice = when (code) {
        "GOOGLE_KEY_REJECTED" -> "Google refused the server's key. Check the key in the server settings."
        "GOOGLE_API_DISABLED" -> "A Google API is switched off for the server's key. Switch it on in the Google Cloud console."
        "GOOGLE_GUARD_LIMIT" -> "The server reached its own limit for Google calls. Try again tomorrow, or raise the limit."
        "GOOGLE_NO_ROUTE" -> "There is no road between these places. Check each place."
        "CHARGER_DATA_EMPTY" -> "The server has no charger data for this area. Import the chargers on the server."
        "SOURCE_UNAVAILABLE", "WEATHER_UNAVAILABLE" -> "A service that the server needs did not answer. Try again in a minute."
        "INTERNAL" -> "Something went wrong inside your server. Its log says what."
        "BAD_REQUEST" -> "The server did not accept the trip."
        else -> "The server reported $code."
    }
    return if (detail.isNullOrBlank()) advice else "$advice\nDetails: $detail"
}

fun warnings(status: Status): List<String> = buildList {
    when (status.sources) {
        "missing" -> add("Your server has no Google key yet, so it cannot plan.")
        "dev" -> add("Test server: roads come from free services, without traffic.")
        "fake" -> add("Test server: roads and heights are made-up. Do not drive by these plans.")
    }
    val days = (status.chargerAgeS ?: 0) / 86_400
    if (status.chargers == 0) add("Your server has no charger data yet, so it can only plan trips without a charge stop. Import the chargers on the server.")
    else if (days > 30) add("The charger data is $days days old. Import it again on the server.")
}

/** Estimated from the plan: the battery falls in a straight line from the stop before to stop [next]. */
fun batteryAt(stops: List<PlanStop>, next: Int, remainingM: Double): Int? {
    val to = stops.getOrNull(next) ?: return null
    val left = stops.getOrNull(next - 1)?.departurePercent ?: return null
    val arrival = to.arrivalPercent ?: return null
    val share = if (to.distanceM <= 0) 0.0 else (remainingM / to.distanceM).coerceIn(0.0, 1.0)
    return (arrival + (left - arrival) * share).roundToInt().coerceAtLeast(0)
}

/** Google's encoded polyline with 5 decimals, as latitude and longitude. Empty when it is broken. */
fun decodePolyline(text: String): List<Pair<Double, Double>> {
    val points = mutableListOf<Pair<Double, Double>>()
    var index = 0
    fun next(): Int {
        var value = 0
        var shift = 0
        do {
            val chunk = text[index++].code - 63
            value = value or ((chunk and 0x1f) shl shift)
            shift += 5
        } while (chunk >= 0x20)
        return if (value and 1 == 1) (value shr 1).inv() else value shr 1
    }
    var lat = 0
    var lon = 0
    try {
        while (index < text.length) {
            lat += next()
            lon += next()
            points += lat / 1e5 to lon / 1e5
        }
    } catch (_: StringIndexOutOfBoundsException) {
        return emptyList()
    }
    return points
}

/** Puts latitude and longitude on a flat picture with north up, as large as fits. */
fun project(points: List<Pair<Double, Double>>, width: Float, height: Float): List<Pair<Float, Float>> {
    if (points.isEmpty()) return emptyList()
    val south = points.minOf { it.first }
    val north = points.maxOf { it.first }
    val west = points.minOf { it.second }
    val east = points.maxOf { it.second }
    // A degree of longitude gets shorter towards the poles.
    val shrink = cos((south + north) / 2 * PI / 180)
    val scale = min(width / max((east - west) * shrink, 1e-6), height / max(north - south, 1e-6))
    return points.map { (lat, lon) ->
        (width / 2 + (lon - (west + east) / 2) * shrink * scale).toFloat() to (height / 2 - (lat - (south + north) / 2) * scale).toFloat()
    }
}

/** What the driver sees next to the map: the battery, and what comes next. [leg] counts the finished drives. */
fun driveLines(stops: List<PlanStop>, leg: Int, remainingM: Double?, arrived: Boolean): Pair<String, String> {
    val next = stops.getOrNull(leg + 1) ?: return "" to ""
    val target = next.departurePercent?.takeIf { next.chargeMinutes > 0 }?.let(::percent)
    if (arrived) {
        val first = if (target == null) "Arrived at ${next.name}" else "Charge to $target, about ${duration(next.chargeMinutes)}"
        return first to stops.getOrNull(leg + 2)?.let { "Then: ${it.name}, arrive ${percent(it.arrivalPercent ?: 0.0)}" }.orEmpty()
    }
    val now = batteryAt(stops, leg + 1, remainingM ?: next.distanceM)
    return "Battery about $now%" to "Next: ${next.name}, arrive ${percent(next.arrivalPercent ?: 0.0)}" + target?.let { ", charge to $it" }.orEmpty()
}

/** Leaves out points closer than [step] to the one before. A long route has thousands, and drawing them all blocks scrolling. */
fun thin(points: List<Pair<Float, Float>>, step: Float): List<Pair<Float, Float>> {
    if (points.size < 3) return points
    val kept = mutableListOf(points.first())
    for (point in points.subList(1, points.lastIndex)) {
        if (hypot(point.first - kept.last().first, point.second - kept.last().second) >= step) kept += point
    }
    return kept + points.last()
}

fun mapNote(key: MapKey): String? = when (key) {
    MapKey.READY -> null
    MapKey.NONE -> "Sketch only. The real map needs a Google key on your server."
    MapKey.RESTART -> "The Google key of your server changed. Close yabrp and open it again to use it."
}

/** Why Navigate is off, or null when it works. */
fun navigateBlocked(key: MapKey, plan: Plan?): String? = when {
    plan == null -> "Make a plan first."
    problem(plan) != null -> "This plan cannot be driven yet."
    key == MapKey.NONE -> "Navigation needs a Google key on your server."
    key == MapKey.RESTART -> mapNote(key)
    else -> null
}
