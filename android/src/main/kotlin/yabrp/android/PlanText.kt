package yabrp.android

import androidx.annotation.DrawableRes
import java.text.Normalizer
import java.time.Month
import java.time.format.TextStyle
import yabrp.shared.api.ErrorCode
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.PlanResponse
import yabrp.shared.car.CarFacts
import yabrp.shared.car.CarValues
import yabrp.shared.api.LoadingCountry
import yabrp.shared.api.SearchResult
import yabrp.shared.api.Status
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** One stop as text, for the phone and the car. */
data class StopLine(val marker: String, val name: String, val battery: String, val drive: String?, val charger: String?, val failed: Boolean)

/** What the server loads for the first time. Null when nothing. The page has the same in app.js. */
fun loadingText(loading: List<LoadingCountry>): String? {
    if (loading.isEmpty()) return null
    val left = loading.maxOf { it.aboutS - it.sinceS }
    val time = if (left <= 15) "almost done" else "about ${if (left < 90) "${(left / 10.0).roundToInt() * 10} seconds" else duration(left / 60.0)} more"
    return "Loading the chargers of ${loading.joinToString(" and ") { it.name }}, $time."
}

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

val PlanFerry.minutes get() = boardingMinutes + crossingMinutes

/** Of the drive to this stop, without its ferries. */
val PlanStop.roadMinutes get() = driveMinutes - ferries.sumOf { it.minutes }
val PlanStop.roadM get() = distanceM - ferries.sumOf { it.distanceM }

/** The car charges a short walk from a place of the user, during the stay. Then the stop is that place, with [PlanStop.charger]. */
val PlanStop.chargesNear get() = walkM != null

/** To go to this charger. Near a place of the user the stay goes on, and the server knows where the place is. */
/** A stop of the user by its name and how many of that name come before it. Two stops can have the same name. */
typealias StopKey = Pair<String, Int>

/** The keys of [names] in their order. */
fun keys(names: List<String>): List<StopKey> {
    val seen = HashMap<String, Int>()
    return names.map { it to seen.merge(it, 1, Int::plus)!! }
}

/** The stops for a meal, from the stop [from] on. */
fun Plan.meals(from: Int = 0): Set<StopKey> = stops.drop(from).filter { it.kind == StopKind.STOP }.let { mine -> keys(mine.map { it.name }).filterIndexed { i, _ -> mine[i].meal }.toSet() }

/**
 * The same plan with its [meals] marked. An older server refuses a question with a field that it does not know, so no question says what a
 * stop is for, and the phone marks each answer. The server gives a stop back with the name that it got.
 */
fun PlanResponse.withMeals(meals: Set<StopKey>): PlanResponse {
    if (meals.isEmpty()) return this
    fun mark(stops: List<PlanStop>): List<PlanStop> {
        val mine = keys(stops.filter { it.kind == StopKind.STOP }.map { it.name }).iterator()
        return stops.map { if (it.kind == StopKind.STOP && mine.next() in meals) it.copy(meal = true) else it }
    }
    return copy(plan = plan.copy(stops = mark(plan.stops), alternatives = plan.alternatives.map { it.copy(stops = mark(it.stops)) }))
}

fun PlanStop.asStop() = if (chargesNear) Stop(lat, lon, name, stayMinutes = stayMinutes, chargeNear = ChargeNear(charger!!.id, charger!!.plug)) else Stop(lat, lon, name, chargeHere = true)

/** When the car arrives at each stop and leaves it. The extra time of a charge stop is what the total has more than driving and charging. */
fun schedule(stops: List<PlanStop>, totals: PlanTotals, start: Long): List<Pair<Long, Long>> {
    // During a stay the car is parked anyway.
    val extra = (totals.totalMinutes - totals.driveMinutes - totals.chargeMinutes - stops.sumOf { it.waitMinutes }) / stops.count { it.charger != null && !it.chargesNear }.coerceAtLeast(1)
    var time = start.toDouble()
    return stops.map { stop ->
        time += stop.driveMinutes * 60_000
        val arrive = time.toLong()
        if (stop.charger != null) time += (stop.chargeMinutes + if (stop.chargesNear) 0.0 else extra) * 60_000
        time += stop.waitMinutes * 60_000
        arrive to time.toLong()
    }
}

/** The time of day, with the weekday when it is not the day of [start]. */
fun clock(time: Long, start: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val at = Instant.ofEpochMilli(time).atZone(zone)
    val sameDay = at.toLocalDate() == Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
    return DateTimeFormatter.ofPattern(if (sameDay) "HH:mm" else "EEE HH:mm", Locale.ENGLISH).format(at)
}

fun plugName(plug: VehiclePlug) = when (plug) { VehiclePlug.CCS2 -> "CCS"; VehiclePlug.CHADEMO -> "CHAdeMO"; VehiclePlug.TYPE2 -> "Type 2" }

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
        (if (leave == null) "" else "Charge ${duration(stop.chargeMinutes)}, ") + kilometres(stop.distanceM) + if (stop.ferries.isEmpty()) " drive" else ", ferry",
    )
}

/** The second line of a search result: what it is, where, and how far. */
fun details(result: SearchResult, away: String?) =
    listOfNotNull(result.kind?.replaceFirstChar { it.uppercase() }, result.label.substringAfter(", ", "").ifEmpty { null }, away).joinToString(" · ").ifEmpty { null }

/** The search waits so long for the next letter, as the web page does, and begins with so many letters. */
const val TYPING_MS = 700L
const val LEAST_LETTERS = 3

/** A place that the user had before the search. [sort] says where it comes from, when the name does not. */
class OwnPlace(val name: String, val sort: String, @DrawableRes val icon: Int, val place: Place)

/** Home, Work, the bookmarks and the last places that fit the [typed] text, all of them without one. A running drive starts where the car is, so it has no current position to choose. */
fun ownPlaces(state: AppState, typed: String): List<OwnPlace> = (
    listOfNotNull(OwnPlace(HERE.label, "", R.drawable.ic_my_location, HERE).takeIf { state.searchFrom != Screen.NAVIGATION }) +
        state.places.map { (name, place) -> OwnPlace(name, if (name == "Home" || name == "Work") "" else "Bookmark", when (name) { "Home" -> R.drawable.ic_house; "Work" -> R.drawable.ic_briefcase; else -> R.drawable.ic_bookmark }, place) } +
        state.recent.map { OwnPlace(it.label, "Last place", R.drawable.ic_history, it) }
    ).distinctBy { it.place.label }.filter { fits(typed, "${it.name} ${it.place.label}") }

/** Every typed word begins a word of the [name], whatever the capitals and accents. */
fun fits(typed: String, name: String) = words(name).let { all -> words(typed).all { word -> all.any { it.startsWith(word) } } }

private fun words(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").replace("ø", "o").replace("æ", "ae").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

/** The result is the place [own], which the list has already. */
fun same(result: SearchResult, own: OwnPlace) = own.place.lat != null && result.label.substringBefore(',').equals(own.place.label.substringBefore(','), ignoreCase = true) &&
    distanceM(LatLon(result.lat, result.lon), LatLon(own.place.lat, own.place.lon!!)) < 500

fun title(plan: Plan): String? = if (plan.stops.isEmpty()) null else stopLines(plan.stops).let { "${it.first().name} to ${it.last().name}" }

const val NEVER = "Never use this charger"

/** The button on a plan with a month or typed weather. A drive needs the weather of today. */
const val WITH_FORECAST = "Use the forecast"

/** What weather the plan on the screen has, when it is not the forecast: "December weather" or "-5 °C". After a restart only the plan is left. */
fun triedWeather(state: AppState): String? = if (state.plan?.plan?.weatherToTry != true) null else state.planned?.preferences?.run {
    weather?.let { "${it.temperatureC.roundToInt()} °C" } ?: month?.let { "${Month.of(it).getDisplayName(TextStyle.FULL, Locale.ENGLISH)} weather" }
} ?: "Not the forecast"

/**
 * "Leave 14:20" for a plan that arrives by a time, or "Leave now · 25 min late", and whether it is late. [own] is the plan itself with its
 * time to leave, else an alternative of [totalMinutes]. Null without the time, and on a plan of the drive.
 */
fun leaveText(plan: Plan, totalMinutes: Double, nowMs: Long, own: Boolean): Pair<String, Boolean>? {
    val by = plan.arriveBy?.toEpochMilliseconds() ?: return null
    val leaveAt = plan.leaveAt?.toEpochMilliseconds() ?: return null
    val leave = if (own) leaveAt else by - (totalMinutes * 60_000).toLong()
    val late = if (own) plan.lateMinutes ?: 0.0 else (nowMs - leave) / 60_000.0
    return if (late >= 1) "Leave now · ${late.roundToInt()} min late" to true else "Leave ${clock(leave, nowMs)}" to false
}

/** Headline and reason when the plan cannot be driven. */
fun problem(plan: Plan): Pair<String, String>? = when (plan.status) {
    PlanStatus.OK -> null
    PlanStatus.INVALID -> "This plan does not work" to (plan.reason ?: "The battery does not last to one of the stops.")
    PlanStatus.NOTFOUND -> "No plan found" to (plan.reason ?: "Try a higher start battery or a stop in between.")
    PlanStatus.ERROR -> "Cannot plan right now" to explain(plan.code.orEmpty(), plan.reason)
}

/** The cause and what to do about it. */
fun explain(code: String, detail: String?): String {
    val advice = ErrorCode.of(code)?.let(::advice) ?: "The server reported $code."
    return if (detail.isNullOrBlank()) advice else "$advice\nDetails: $detail"
}

/** One short line each. The server's own words are behind the info tap. A new code does not build without its words here. */
private fun advice(code: ErrorCode) = when (code) {
    ErrorCode.GOOGLE_KEY_REJECTED -> "Google refused the server key."
    ErrorCode.GOOGLE_API_DISABLED -> "A Google API is off for the server key."
    ErrorCode.GOOGLE_GUARD_LIMIT -> "The server's Google limit is reached. Try tomorrow."
    ErrorCode.GOOGLE_NO_ROUTE -> "No road between these places."
    ErrorCode.WEATHER_UNAVAILABLE -> "No weather. Try later, or set your own in Routing."
    ErrorCode.SOURCE_UNAVAILABLE -> "A service did not answer. Try again."
    ErrorCode.BAD_REQUEST -> "The server refused this. Update the app and the server."
    ErrorCode.NOT_FOUND -> "The server lost this. Plan again."
    ErrorCode.UNAUTHORIZED -> "Wrong access code. Type it in the settings."
    ErrorCode.TOO_MANY_TRIES -> "Too many wrong codes. Type the right one."
    ErrorCode.NO_LIVE -> "The server lost this drive. Plan again."
    ErrorCode.NO_LINK -> "This link has ended."
    ErrorCode.INTERNAL -> "Server error. Its log says why."
}

fun warnings(status: Status): List<String> = buildList {
    when (status.sources) {
        "missing" -> add("No Google key on the server.\nYour server cannot plan without it.")
        "dev" -> add("Test server.\nRoads come from free services, without traffic.")
        "fake" -> add("Test server, made-up roads.\nRoads and heights are made-up. Do not drive by these plans.")
    }
    val days = (status.chargerAgeS ?: 0) / 86_400
    if (status.chargers == 0) add("No charger data on the server.\nIt can only plan trips without a charge stop. Import the chargers on the server.")
    else if (days > 30) add("Charger data $days days old.\nImport it again on the server.")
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

/** Puts latitude and longitude on a flat picture with north up, so that [points] are as large as fits. */
class Flat(points: List<Pair<Double, Double>>, private val width: Float, private val height: Float) {
    private val lat = (points.minOf { it.first } + points.maxOf { it.first }) / 2
    private val lon = (points.minOf { it.second } + points.maxOf { it.second }) / 2

    /** A degree of longitude gets shorter towards the poles. */
    private val shrink = cos(lat * PI / 180)

    /** Pixels for a degree of latitude. */
    val scale = min(width / max((points.maxOf { it.second } - points.minOf { it.second }) * shrink, 1e-6), height / max(points.maxOf { it.first } - points.minOf { it.first }, 1e-6))

    fun x(lon: Double) = (width / 2 + (lon - this.lon) * shrink * scale).toFloat()
    fun y(lat: Double) = (height / 2 - (lat - this.lat) * scale).toFloat()
    fun lonAt(x: Float) = lon + (x - width / 2) / (shrink * scale)
    fun latAt(y: Float) = lat - (y - height / 2) / scale
}

fun project(points: List<Pair<Double, Double>>, width: Float, height: Float): List<Pair<Float, Float>> =
    if (points.isEmpty()) emptyList() else Flat(points, width, height).run { points.map { (lat, lon) -> x(lon) to y(lat) } }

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

/** Degrees of the sun above the horizon, right to about one degree. */
fun sunHeight(lat: Double, lon: Double, timeMs: Long): Double {
    val days = timeMs / 86_400_000.0 - 10_957.5
    val year = Math.toRadians(357.5 + 0.98560028 * days)
    val sun = Math.toRadians(280.46 + 0.9856474 * days + 1.915 * sin(year))
    val north = asin(sin(Math.toRadians(23.44)) * sin(sun))
    val east = atan2(cos(Math.toRadians(23.44)) * sin(sun), cos(sun))
    val hour = Math.toRadians((280.46061837 + 360.98564737 * days + lon).mod(360.0)) - east
    val here = Math.toRadians(lat)
    return Math.toDegrees(asin(sin(here) * sin(north) + cos(here) * cos(north) * cos(hour)))
}

/** The points of a road that are at least [metres] apart, for a call that needs no more. */
fun spaced(line: List<Pair<Double, Double>>, metres: Double): List<Pair<Double, Double>> {
    val kept = mutableListOf(line.firstOrNull() ?: return line)
    for (point in line.drop(1)) if (distanceM(kept.last().latLon, point.latLon) >= metres) kept += point
    return if (line.size > 1 && kept.last() != line.last()) kept + line.last() else kept
}

val Pair<Double, Double>.latLon get() = LatLon(first, second)

/** The part of a line between two distances from its start. */
fun List<Pair<Double, Double>>.part(fromM: Double, toM: Double): List<Pair<Double, Double>> {
    var passed = 0.0
    val part = mutableListOf<Pair<Double, Double>>()
    fun between(a: Pair<Double, Double>, b: Pair<Double, Double>, share: Double) = a.first + (b.first - a.first) * share to a.second + (b.second - a.second) * share
    for ((a, b) in zipWithNext()) {
        val length = distanceM(a.latLon, b.latLon)
        if (passed + length >= fromM && passed <= toM && length > 0) {
            if (part.isEmpty()) part += between(a, b, ((fromM - passed) / length).coerceIn(0.0, 1.0))
            part += between(a, b, ((toM - passed) / length).coerceIn(0.0, 1.0))
        }
        passed += length
    }
    return part
}

/** How far the battery lasts from [percent] down to [least], at the consumption of 110 km/h. Null without the numbers of the car. */
fun reachM(percent: Double, least: Double, car: CarValues, facts: CarFacts?): Double? {
    val kwh = car.usableKwh ?: facts?.usableKwh ?: return null
    val whPerKm = car.referenceWhPerKm ?: facts?.referenceWhPerKm ?: return null
    return (percent - least).coerceAtLeast(0.0) / 100 * kwh / whPerKm * 1_000_000
}

/** Where the first charge may be: the strongest charger in the last third of the [reachM], or else the last one before it. */
fun firstCharger(found: List<FoundCharger>, reachM: Double): FoundCharger? {
    val reached = found.filter { it.alongM <= reachM }
    return reached.filter { it.alongM >= reachM * 2 / 3 }.maxByOrNull { it.charger.powerKw } ?: reached.maxByOrNull { it.alongM }
}

/** What sets a plan apart from the best one, in one or two words. Null when nothing does. */
fun tag(plan: Plan, other: PlanAlternative): String? {
    val best = plan.totals ?: return null
    fun stops(all: List<PlanStop>) = all.count { it.charger != null }
    return other.name ?: when {
        stops(other.stops) < stops(plan.stops) -> "Fewer stops"
        other.totals.energyWh > 0 && other.totals.energyWh < best.energyWh * 0.97 -> "Saves energy"
        other.totals.chargeMinutes < best.chargeMinutes - 5 -> "Less charging"
        other.totals.distanceM < best.distanceM * 0.98 -> "Shorter"
        else -> null
    }
}

/** "+4 min", compared with the plan on the screen. */
fun difference(minutes: Double): String = minutes.roundToInt().let { if (it == 0) "Same time" else if (it > 0) "+${duration(minutes)}" else "-${duration(-minutes)}" }

fun kilowattHours(wh: Double) = "${(wh / 1000).roundToInt()} kWh"

/** "Mer, Stange", but not "Recharge, Recharge Kvikne". */
fun fullName(stop: PlanStop): String = stop.name.substringBefore(',').let { name -> stop.charger?.network?.takeIf { !name.startsWith(it, ignoreCase = true) }?.let { "$it, $name" } ?: name }

fun plugs(count: Int?): String? = count?.let { if (it == 1) "1 plug" else "$it plugs" }

fun mapNote(key: MapKey): String? = when (key) {
    MapKey.READY -> null
    MapKey.NONE -> "Route sketch. The road map needs a Google key."
    MapKey.RESTART -> "New Google key. Restart yabrp."
}

/** Why Navigate is off, or null when it works. */
fun navigateBlocked(key: MapKey, plan: Plan?): String? = when {
    plan == null -> "Make a plan first."
    problem(plan) != null -> "This plan cannot be driven yet."
    key == MapKey.NONE -> "Navigation needs a Google key on your server."
    key == MapKey.RESTART -> mapNote(key)
    else -> null
}
