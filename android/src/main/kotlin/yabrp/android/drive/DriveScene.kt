package yabrp.android.drive

import yabrp.android.Pin
import yabrp.android.R
import yabrp.android.Scene
import yabrp.android.decodePolyline
import yabrp.android.duration
import yabrp.android.kilometres
import yabrp.android.latLon
import yabrp.android.part
import yabrp.android.percent
import yabrp.android.scene
import yabrp.shared.api.NoticeKind
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop

/** What the map shows during a drive. A question shows its change, and a charging car shows how far the battery reaches. */
fun driveScene(state: DriveState, numbers: Boolean = false): Scene {
    val plan = state.plan?.plan ?: return Scene()
    val status = state.status
    val whole = scene(plan, numbers = numbers)
    if (status == null || status.offRoute) return whole
    // The label of the destination says the same as the sheet.
    val pins = whole.pins.mapIndexed { i, pin -> status.stops.find { it.index == i && plan.stops[i].charger == null }?.let { pin.copy(text = percent(it.arrivalPercent)) } ?: pin }
    val road = RoadLine(plan)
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
            offer?.response?.plan?.polyline?.let(::decodePolyline)?.ifEmpty { null } ?: left, if (low == null) emptyList() else listOf(left),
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
        return Scene(listOfNotNull(here, end, destination), far, rest = road.part(status.distanceM + reach, Double.MAX_VALUE))
    }
    return whole.copy(pins = pins, failed = if (low == null) whole.failed else listOf(left))
}

private fun PlanStop.pin(icon: Int, text: String, good: Boolean) = Pin(lat, lon, icon, text, name, charge = good, failed = !good)

/** The drawn line of a plan, by the metres of its road. The two differ a little in length. */
private class RoadLine(plan: Plan) {
    private val line = decodePolyline(plan.polyline)
    val lengthM = plan.stops.sumOf { it.distanceM }
    private val scale = line.zipWithNext { a, b -> distanceM(a.latLon, b.latLon) }.sum() / maxOf(lengthM, 1.0)

    fun part(fromM: Double, toM: Double) = line.part(fromM * scale, if (toM >= lengthM) Double.MAX_VALUE else toM * scale)
}

/** A new value draws the map again, so it changes only when the picture does. */
fun DriveState.sceneKey(): List<Any?> {
    val now = status
    val still = atCharger
    return listOf(
        plan?.id, asks, low?.kind, low?.stopIndex, offer?.response?.id, passed, still, now?.stops?.lastOrNull()?.arrivalPercent?.toInt(), now?.offRoute,
        // The red road starts at the car.
        if (low != null) ((now?.distanceM ?: 0.0) / 500).toInt() else null, if (still) ((now?.reachM ?: 0.0) / 1_000).toInt() to now?.endPercent?.toInt() else null,
    )
}

/** For the texts of a question. */
val Offer.lowBattery get() = kind == NoticeKind.LOW_ARRIVAL || kind == NoticeKind.LOW_ON_THE_WAY
