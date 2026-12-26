package yabrp.android.drive

import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug

private const val KM_PER_DEGREE = 111.19492664455873
private const val BATTERY_WH = 32_000.0
private const val PERCENT_PER_KM = 150 / BATTERY_WH * 100

/** A made-up straight road to the north. */
fun at(km: Double, eastKm: Double = 0.0) = LatLon(60 + km / KM_PER_DEGREE, 10 + eastKm / KM_PER_DEGREE * 2)

/** 80 Wh air, 50 Wh rolling and 20 Wh heating for each km, at 90 km/h. */
fun roadProfile(km: Int, airWh: Int = 40, heatWh: Int = 10) = EnergyProfile(
    BATTERY_WH, 10.0, List(km * 2) { 500 }, List(km * 2) { 500 }, List(km * 2) { 20 },
    List(km * 2) { airWh }, List(km * 2) { 25 }, List(km * 2) { 0 }, List(km * 2) { heatWh }, List(km * 2 + 1) { 0 },
)

private fun charger(name: String) = PlanCharger(name, name, "Net", VehiclePlug.CCS2, 50.0, "")

/** Leaves with [start]%, charges to 80% at a charger after [chargerKm] and drives on to [endKm]. */
fun roadPlan(chargerKm: Int = 100, endKm: Int = 180, start: Double = 90.0, others: List<Int> = emptyList()): PlanResponse {
    fun stop(kind: StopKind, name: String, km: Int, from: Int, arrive: Double?, leave: Double?, minutes: Double = 0.0, least: Double? = null) = at(km.toDouble()).let {
        PlanStop(kind, name, it.lat, it.lon, (km - from) * 1000.0, (km - from) / 1.5, arrive, leave, minutes, minimumPercent = least, charger = if (kind == StopKind.CHARGER) charger(name) else null)
    }
    val arrive = start - chargerKm * PERCENT_PER_KM
    val stops = listOf(
        stop(StopKind.ORIGIN, "Start", 0, 0, null, start),
        stop(StopKind.CHARGER, "Charger A", chargerKm, 0, arrive, 80.0, 30.0, 10.0),
        stop(StopKind.DESTINATION, "End", endKm, chargerKm, 80 - (endKm - chargerKm) * PERCENT_PER_KM, null, least = 10.0),
    )
    val battery = List(chargerKm + 1) { BatteryPoint(it * 1000.0, start - it * PERCENT_PER_KM) } + List(endKm - chargerKm + 1) { BatteryPoint((chargerKm + it) * 1000.0, 80 - it * PERCENT_PER_KM) }
    val alternatives = others.map { km -> PlanAlternative(listOf(stops[0], stop(StopKind.CHARGER, "Charger at $km", km, 0, 30.0, 80.0, 30.0, 10.0), stops[2]), PlanTotals(1.0, 1.0, 1.0, 1.0)) }
    return PlanResponse("p1", Plan(PlanStatus.OK, stops = stops, polyline = encodePolyline(List(endKm + 1) { at(it.toDouble()) }), battery = battery, alternatives = alternatives, profile = roadProfile(endKm)))
}
