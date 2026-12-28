package yabrp.server.planner

import yabrp.shared.api.FoundCharger
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.ChargePoint
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.VehiclePlug
import yabrp.shared.plan.VehicleProfile
import kotlin.math.min

internal val VehicleProfile.batteryWh get() = usableKwh * 1000 * healthPercent / 100

/** The measured curve, or the default shape of design 8.3. */
internal fun VehicleProfile.curve(): List<ChargePoint> = chargeCurve ?: listOf(
    ChargePoint(chargeKneePercent, dcKw),
    ChargePoint(chargeKneePercent + 5, dcKw * 0.6),
    ChargePoint(100.0, dcKw * 0.05),
)

internal fun List<ChargePoint>.kwAt(percent: Double) = interpolate(this, percent, { it.percent }, { it.kw })

/** Charge time at one charger, from a sum over 1% steps. */
internal class Charging(vehicle: VehicleProfile, plug: VehiclePlug, chargerKw: Double) {
    /** Seconds from empty to each whole battery %. */
    private val fromEmpty = DoubleArray(101)

    init {
        val curve = vehicle.curve()
        for (percent in 1..100) {
            val carKw = if (plug == VehiclePlug.TYPE2) vehicle.acKw else min(vehicle.dcKw, curve.kwAt(percent - 0.5))
            val stepWh = vehicle.batteryWh / 100 / vehicle.chargeEfficiency
            fromEmpty[percent] = fromEmpty[percent - 1] + stepWh * 3.6 / min(carKw, chargerKw)
        }
    }

    fun seconds(from: Double, to: Double) = if (to <= from) 0.0 else at(to) - at(from)

    private fun at(percent: Double): Double {
        val whole = min(percent.toInt(), 99)
        return fromEmpty[whole] + (fromEmpty[whole + 1] - fromEmpty[whole]) * (percent - whole)
    }
}

/** The fastest way to charge there, or null when the car or the user rules it out. With [unknown] also at a plug without a known power, when there is no other fast one. */
internal fun VehicleProfile.plug(charger: Charger, minKw: Double, wanted: Set<VehiclePlug>, unknown: Boolean = false): Plugged? {
    val known = best(charger, charger.connectors.filter { it.powerKnown }, minKw, wanted)
    return if (!unknown || known?.slow == false) known else best(charger, charger.connectors.filter { !it.powerKnown }, minKw, wanted) ?: known
}

private fun VehicleProfile.best(charger: Charger, connectors: List<Connector>, minKw: Double, wanted: Set<VehiclePlug>): Plugged? = connectors
    .mapNotNull { connector ->
        val plug = VehiclePlug.entries.find { it.name == connector.plug.name } ?: return@mapNotNull null
        if (plug !in plugs || wanted.isNotEmpty() && plug !in wanted) return@mapNotNull null
        if (connector.powerKw <= 0 || connector.powerKw < minKw) return@mapNotNull null
        plug to connector
    }
    .maxByOrNull { (plug, it) -> min(it.powerKw, if (plug == VehiclePlug.TYPE2) acKw else dcKw) }
    ?.let { (plug, it) -> Plugged(charger, plug, it.powerKw, Charging(this, plug, it.powerKw), it.powerKnown) }

internal fun Plugged.forUser() = PlanCharger(charger.id, charger.name, charger.network, plug, powerKw, charger.attribution, plugs, now, charger.updated?.toEpochMilli(), powerKnown)

/** The chargers for this car along [line], in the order of the road, at most [count]. Close ones win when there are more. */
internal fun VehicleProfile.along(line: List<LatLon>, chargers: List<Charger>, minKw: Double, count: Int, unknown: Boolean = false): List<FoundCharger> {
    val sums = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    return chargers.mapNotNull { plug(it, minKw, emptySet(), unknown) }.map { plugged ->
        val place = plugged.charger.position
        val spot = line.nearest(place)
        val along = sums[spot.index] + (sums.getOrElse(spot.index + 1) { sums.last() } - sums[spot.index]) * spot.part
        FoundCharger(plugged.forUser(), place.lat, place.lon, along, spot.distanceM)
    }.sortedBy { it.besideM }.take(count).sortedWith(compareBy({ it.alongM }, { it.besideM }))
}
