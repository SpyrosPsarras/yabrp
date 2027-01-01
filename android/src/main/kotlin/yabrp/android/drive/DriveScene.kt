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
import yabrp.android.from
import yabrp.android.scene
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.OtherRoad
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.SpeedCamera
import yabrp.shared.plan.Stop

/** What the map shows during a drive. A question shows its change, and a charging car shows how far the battery reaches. */
fun driveScene(state: DriveState, numbers: Boolean = false, roads: List<RoadAhead> = emptyList(), next: NextTurn? = null, whole: Boolean = false, camera: SpeedCamera? = null): Scene = plainScene(state, numbers, roads, whole, camera).run {
    val turn = next?.turn?.takeIf { next.metres < TURN_SHOWN_M && it.type != "arrive" && it.type != "depart" }
    if (road.isEmpty()) this else copy(driving = true, turn = turn?.let { decodePolyline(state.plan!!.plan.polyline).part(it.lineM - if (goal == null) 45 else 18, it.lineM + minOf(if (goal == null) 55.0 else 26.0, (next.toStopM?.minus(next.metres) ?: 1_000.0) * 0.3)) }.orEmpty())
}

private const val TURN_SHOWN_M = 1_500.0

private fun plainScene(state: DriveState, numbers: Boolean, roads: List<RoadAhead>, all: Boolean, camera: SpeedCamera?): Scene {
    val plan = state.plan?.plan ?: return Scene()
    val status = state.status
    val whole = scene(plan, numbers = numbers)
    val road = RoadLine(plan)
    // Only the way to the next stop. What comes after it appears when the car drives on, so nobody has to ask where the road ends.
    val next = state.ahead.firstOrNull()?.index ?: 1
    if (status == null || status.offRoute) return whole.copy(parts = emptyList(), road = road.to(0.0, next))
    // The label of the destination says the same as the sheet.
    val pins = whole.pins.mapIndexed { i, pin -> status.stops.find { it.index == i && plan.stops[i].charger == null }?.let { pin.copy(text = percent(it.arrivalPercent)) } ?: pin }
    val ahead = pins.filterIndexed { i, _ -> i > state.passed && status.stops.any { it.index == i } }
    val offer = state.offer
    val low = state.low
    val left by lazy { road.part(status.distanceM, Double.MAX_VALUE) }
    // For a new trip the driver judges all of it. A low battery is about the way to the next charger, and some questions are about the next turn.
    if (offer != null && !offer.lowBattery && !offer.near) return newWay(offer, left, listOfNotNull(state.position?.let { it.lat to it.lon }))
    if (state.asks) {
        val bad = low?.stopIndex
        val warned = if (bad == null) emptyList() else listOf(pins[bad].copy(icon = R.drawable.ic_triangle_alert, text = percent(status.stops.find { it.index == bad }?.arrivalPercent ?: 0.0), failed = true, charge = false))
        val removed = offer?.removed.orEmpty().map { it.pin(R.drawable.ic_circle_minus, "", good = false) }
        val added = offer?.added.orEmpty().map { it.pin(R.drawable.ic_circle_plus, duration(it.chargeMinutes), good = true) }
        return Scene(
            listOfNotNull(ahead.lastOrNull()).filter { end -> warned.none { it.lat == end.lat && it.lon == end.lon } } + warned + removed + added,
            offer?.response?.plan?.let { new -> RoadLine(new).to(0.0, new.stops.indexOfFirst { it.charger != null }.takeIf { it > 0 } ?: new.stops.lastIndex) }?.ifEmpty { null } ?: road.to(status.distanceM, next), if (low == null || state.guess) emptyList() else listOf(left), offer?.response?.plan?.estimated ?: state.guess,
        )
    }
    // Arrived: the charger and nothing else.
    if (state.atCharger) return Scene(listOf(pins[next].copy(text = "", icon = R.drawable.ic_zap, beside = true)), driving = true)
    // In the car a label takes no tap, so there it would only be in the way.
    val room = Room(listOfNotNull(state.position?.let { it.lat to it.lon }) + ahead.map { it.lat to it.lon })
    val others = if (numbers) emptyList() else state.others().withIndex().filter { room.take(it.value.stop.lat to it.value.stop.lon) }
        .map { (i, way) -> Pin(way.stop.lat, way.stop.lon, R.drawable.ic_split, difference(way.minutes), "Another way", other = i) }
    val choices = roads.withIndex().filter { (_, road) -> !numbers && state.low == null && room.take(road.other.via.lat to road.other.via.lon) }
    val forks = choices.map { (i, road) -> roadPin(road.other, road.minutes, OTHER_ROADS + i) }
    if (all) return whole.copy(pins = ahead, road = left, parts = if (state.guess) emptyList() else road.partsFrom(status.distanceM, next))
    // From the car itself, because the counted metres can be a bit ahead of it or behind.
    val way = state.position?.let { road.to(maxOf(0.0, status.distanceM - 300), next).from(it) } ?: road.to(status.distanceM, next)
    val end = way.lastOrNull()
    val goal = state.goal()
    // How long it charges says the sheet. On the map the pin only marks the place, and nothing else stands near it.
    val stop = ahead.firstOrNull()?.copy(text = "", icon = R.drawable.ic_zap, big = goal != null)?.takeIf { it.charge } ?: ahead.firstOrNull()
    val place = stop?.let { it.lat to it.lon }
    val later = ahead.drop(1).filter { pin -> place == null || distanceM(pin.lat to pin.lon, place) > 1_000 }
    val beside = if (end != null && place != null && stop.charge) distanceM(end, place) else 0.0
    return whole.copy(
        pins = listOfNotNull(stop) + (if (goal == null) later + others + forks else emptyList()) + listOfNotNull(camera?.run { Pin(lat, lon, R.drawable.ic_cctv, "", "Speed camera") }), parts = emptyList(), goal = goal?.let { place }, end = end,
        walk = if (beside in 15.0..500.0) listOf(end!!, place!!) else emptyList(),
        others = if (goal == null) choices.map { decodePolyline(it.value.other.polyline) } else emptyList(), road = way, failed = if (low == null || state.guess) emptyList() else listOf(way),
    )
}

/** The whole way of an [offer], with the [old] one pale below it. The new place has its name, and a charger has a pin where it hides no other. */
private fun newWay(offer: Offer, old: List<Pair<Double, Double>>, car: List<Pair<Double, Double>>): Scene {
    val new = scene(offer.response.plan)
    val end = new.pins.takeLast(1)
    val place = listOfNotNull(offer.stop?.run { Pin(lat, lon, if (chargeHere) R.drawable.ic_zap else R.drawable.ic_map_pin, label.substringBefore(',').take(24), label, charge = chargeHere) })
    // The shorter list first, or its one charger finds no room among twelve others.
    val changed = listOf(offer.chargers.map { it.pin(R.drawable.ic_circle_plus, duration(it.chargeMinutes), good = true) }, offer.removed.map { it.pin(R.drawable.ic_circle_minus, "", good = false) }).sortedBy { it.size }.flatten()
    val fixed = car + (end + place).map { it.lat to it.lon }
    val seen = fixed + offer.response.plan.stops.map { it.lat to it.lon } + changed.map { it.lat to it.lon }
    val room = Room(fixed, listOf(seen.minOf { it.first } to seen.minOf { it.second }, seen.maxOf { it.first } to seen.maxOf { it.second }))
    val chargers = changed.filter { room.take(it.lat to it.lon) }
    // The last ones lie on top.
    return new.copy(pins = chargers + place + end, others = listOf(old))
}

private fun distanceM(a: Pair<Double, Double>, b: Pair<Double, Double>) = distanceM(a.latLon, b.latLon)

private fun PlanStop.pin(icon: Int, text: String, good: Boolean) = Pin(lat, lon, icon, text, name, charge = good, failed = !good)

/** The drawn line of a plan, by the metres of its road. The two differ a little in length. */
private class RoadLine(plan: Plan) {
    private val line = decodePolyline(plan.polyline)
    val lengthM = plan.stops.sumOf { it.distanceM }
    private val scale = line.zipWithNext { a, b -> distanceM(a.latLon, b.latLon) }.sum() / maxOf(lengthM, 1.0)

    private val cuts = cuts(line.map { it.latLon }, plan.stops, plan.turns)

    /** From [fromM] of the plan to its stop number [stop], and not from before the stop in front of it: the way in is no way out. */
    fun to(fromM: Double, stop: Int) = cuts.getOrElse(stop) { Double.MAX_VALUE }.let { end -> line.part((fromM * scale).coerceIn(cuts.getOrElse(stop - 1) { 0.0 }.coerceAtMost(end), end), end) }

    /** All that is left, part by part. */
    fun partsFrom(fromM: Double, stop: Int) = listOf(to(fromM, stop)) + (stop until cuts.lastIndex).map { line.part(cuts[it], if (it + 1 == cuts.lastIndex) Double.MAX_VALUE else cuts[it + 1]) }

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
        plan?.id, ahead.firstOrNull()?.index, goal() != null, asks, low?.kind, low?.stopIndex, offer?.response?.id, passed, still, now?.stops?.lastOrNull()?.arrivalPercent?.toInt(), now?.offRoute,
        // The road starts at the car.
        ((now?.distanceM ?: 0.0) / 500).toInt(), others().map { it.stop.charger!!.id }, if (still) ((now?.reachM ?: 0.0) / 1_000).toInt() to now?.endPercent?.toInt() else null,
    )
}

/** For the texts of a question. */
val Offer.lowBattery get() = kind == NoticeKind.LOW_ARRIVAL || kind == NoticeKind.LOW_ON_THE_WAY
