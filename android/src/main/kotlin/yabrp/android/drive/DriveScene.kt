package yabrp.android.drive

import yabrp.android.Pin
import yabrp.android.Room
import yabrp.android.difference
import yabrp.android.R
import yabrp.android.Scene
import yabrp.android.decodePolyline
import yabrp.android.duration
import yabrp.android.kilometres
import yabrp.android.latLon
import yabrp.android.part
import yabrp.android.percent
import yabrp.android.roadPin
import yabrp.android.cuts
import yabrp.android.scene
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.OtherRoad
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Stop

/** What the map shows during a drive. A question shows its change, and a charging car shows how far the battery reaches. */
fun driveScene(state: DriveState, numbers: Boolean = false, roads: List<RoadAhead> = emptyList(), next: NextTurn? = null): Scene = plainScene(state, numbers, roads).run {
    val turn = next?.turn?.takeIf { next.metres < TURN_SHOWN_M && it.type != "arrive" && it.type != "depart" }
    if (road.isEmpty()) this else copy(driving = true, turn = turn?.let { decodePolyline(state.plan!!.plan.polyline).part(it.lineM - if (goal == null) 45 else 18, it.lineM + if (goal == null) 55 else 26) }.orEmpty())
}

private const val TURN_SHOWN_M = 1_500.0

private fun plainScene(state: DriveState, numbers: Boolean, roads: List<RoadAhead>): Scene {
    val plan = state.plan?.plan ?: return Scene()
    val status = state.status
    val whole = scene(plan, numbers = numbers)
    val road = RoadLine(plan)
    // The way to the next stop, and what comes after it.
    val next = state.ahead.firstOrNull()?.index ?: 1
    if (status == null || status.offRoute) return whole.copy(parts = emptyList(), road = road.to(0.0, next), later = road.after(next))
    // The label of the destination says the same as the sheet.
    val pins = whole.pins.mapIndexed { i, pin -> status.stops.find { it.index == i && plan.stops[i].charger == null }?.let { pin.copy(text = percent(it.arrivalPercent)) } ?: pin }
    val ahead = pins.filterIndexed { i, _ -> i > state.passed && status.stops.any { it.index == i } }
    val offer = state.offer
    val low = state.low
    val left by lazy { road.part(status.distanceM, Double.MAX_VALUE) }
    if (state.asks) {
        val bad = low?.stopIndex
        val warned = if (bad == null) emptyList() else listOf(pins[bad].copy(icon = R.drawable.ic_triangle_alert, text = percent(status.stops.find { it.index == bad }?.arrivalPercent ?: 0.0), failed = true, charge = false))
        val removed = offer?.removed.orEmpty().map { it.pin(R.drawable.ic_circle_minus, "", good = false) }
        val added = offer?.added.orEmpty().map { it.pin(R.drawable.ic_circle_plus, duration(it.chargeMinutes), good = true) }
        return Scene(
            listOfNotNull(ahead.lastOrNull()).filter { end -> warned.none { it.lat == end.lat && it.lon == end.lon } } + warned + removed + added,
            offer?.response?.plan?.polyline?.let(::decodePolyline)?.ifEmpty { null } ?: road.to(status.distanceM, next), if (low == null || state.guess) emptyList() else listOf(left), offer?.response?.plan?.estimated ?: state.guess, later = if (offer == null) road.after(next) else emptyList(),
        )
    }
    if (state.atCharger) {
        val reach = status.reachM ?: return whole.copy(pins = pins)
        val total = road.lengthM - status.distanceM
        val now = percent(maxOf(0.0, status.endPercent ?: 0.0))
        val here = pins[state.ahead.first().index].copy(text = duration(state.chargeMinutesLeft()))
        val destination = pins.last().copy(text = if ((status.endPercent ?: 0.0) < 0) "Not yet" else now)
        val far = road.part(status.distanceM, status.distanceM + reach)
        val end = far.lastOrNull()?.takeIf { reach < total - 1_000 }?.let { Pin(it.first, it.second, R.drawable.ic_battery_medium, kilometres(reach), "The battery lasts to here", charge = true) }
        return Scene(listOfNotNull(here, end, destination), far, estimate = state.guess, rest = if (state.guess) emptyList() else road.part(status.distanceM + reach, Double.MAX_VALUE))
    }
    // In the car a label takes no tap, so there it would only be in the way.
    val room = Room(listOfNotNull(state.position?.let { it.lat to it.lon }) + ahead.map { it.lat to it.lon })
    val others = if (numbers) emptyList() else state.others().withIndex().filter { room.take(it.value.stop.lat to it.value.stop.lon) }
        .map { (i, way) -> Pin(way.stop.lat, way.stop.lon, R.drawable.ic_split, difference(way.minutes), "Another way", other = i) }
    val choices = roads.withIndex().filter { (_, road) -> !numbers && state.low == null && room.take(road.other.via.lat to road.other.via.lon) }
    val forks = choices.map { (i, road) -> roadPin(road.other, road.minutes, OTHER_ROADS + i) }
    val goal = state.goal()
    // Nothing else may cover the charger to stop at now.
    val near = if (goal == null) ahead else ahead.filterIndexed { i, pin -> i == 0 || distanceM(yabrp.shared.geo.LatLon(pin.lat, pin.lon), yabrp.shared.geo.LatLon(goal.stop.lat, goal.stop.lon)) > 250 }.mapIndexed { i, pin -> if (i == 0) pin.copy(text = "Charge here", big = true) else pin }
    return whole.copy(pins = near + others + forks, parts = emptyList(), later = road.after(next), goal = goal?.stop?.let { it.lat to it.lon }, others = choices.map { decodePolyline(it.value.other.polyline) }, road = road.to(status.distanceM, next), failed = if (low == null || state.guess) emptyList() else listOf(road.to(status.distanceM, next)))
}

private fun PlanStop.pin(icon: Int, text: String, good: Boolean) = Pin(lat, lon, icon, text, name, charge = good, failed = !good)

/** The drawn line of a plan, by the metres of its road. The two differ a little in length. */
private class RoadLine(plan: Plan) {
    private val line = decodePolyline(plan.polyline)
    val lengthM = plan.stops.sumOf { it.distanceM }
    private val scale = line.zipWithNext { a, b -> distanceM(a.latLon, b.latLon) }.sum() / maxOf(lengthM, 1.0)

    private val cuts = cuts(line.map { it.latLon }, plan.stops)

    /** From [fromM] of the plan to its stop number [stop]. */
    fun to(fromM: Double, stop: Int) = cuts.getOrElse(stop) { Double.MAX_VALUE }.let { end -> line.part(minOf(fromM * scale, end), end) }

    fun after(stop: Int) = if (stop >= cuts.lastIndex) emptyList() else line.part(cuts[stop], Double.MAX_VALUE)

    fun part(fromM: Double, toM: Double) = line.part(fromM * scale, if (toM >= lengthM) Double.MAX_VALUE else toM * scale)
}

/** Another road to the next stop. [minutes] is what the road of the plan takes from where both were asked for. */
data class RoadAhead(val other: OtherRoad, val minutes: Double, /** Metres of the plan. After it the car is past the fork. */ val untilM: Double)

/** Labels of roads count from here, so that they do not mix with those of chargers. */
const val OTHER_ROADS = 100

fun RoadAhead.asStop() = Stop(other.via.lat, other.via.lon, "Via another road")

/** Another plan from before the drive that still works from here: it charges somewhere else first. [minutes] is what it costs more. */
data class OtherWay(val stop: PlanStop, val minutes: Double)

/** Not when the driver has something else to answer or to do. Later chargers can still change with each new plan, so only the next one counts. */
fun DriveState.others(): List<OtherWay> {
    val plan = plan?.plan ?: return emptyList()
    val status = status ?: return emptyList()
    val now = plan.totals ?: return emptyList()
    if (asks || seeking || low != null || atCharger || atPort || aboard != null || status.offRoute) return emptyList()
    val next = ahead.firstOrNull { plan.stops[it.index].charger != null } ?: return emptyList()
    fun List<PlanStop>.chargers() = mapIndexedNotNull { i, stop -> stop.charger?.let { it.id to i } }
    val nth = plan.stops.chargers().indexOfFirst { it.second == next.index }
    return plan.alternatives.mapNotNull { other ->
        val chargers = other.stops.chargers()
        val (id, at) = chargers.getOrNull(nth) ?: return@mapNotNull null
        if (chargers.take(nth).map { it.first } != plan.stops.chargers().take(nth).map { it.first } || plan.stops.any { it.charger?.id == id }) return@mapNotNull null
        // The answer needs a moment, and the exit a bit of road.
        if (other.stops.take(at + 1).sumOf { it.distanceM } < status.distanceM + EXIT_M) return@mapNotNull null
        OtherWay(other.stops[at], other.totals.totalMinutes - now.totalMinutes)
    }.distinctBy { it.stop.charger!!.id }
}

private const val EXIT_M = 5_000.0

/** A new value draws the map again, so it changes only when the picture does. */
fun DriveState.sceneKey(): List<Any?> {
    val now = status
    val still = atCharger
    return listOf(
        plan?.id, goal() != null, asks, low?.kind, low?.stopIndex, offer?.response?.id, passed, still, now?.stops?.lastOrNull()?.arrivalPercent?.toInt(), now?.offRoute,
        // The road starts at the car.
        ((now?.distanceM ?: 0.0) / 500).toInt(), others().map { it.stop.charger!!.id }, if (still) ((now?.reachM ?: 0.0) / 1_000).toInt() to now?.endPercent?.toInt() else null,
    )
}

/** For the texts of a question. */
val Offer.lowBattery get() = kind == NoticeKind.LOW_ARRIVAL || kind == NoticeKind.LOW_ON_THE_WAY
