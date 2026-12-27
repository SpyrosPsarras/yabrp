package yabrp.shared.live

import yabrp.shared.api.LiveSample
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StopKind
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

private const val KM_PER_DEGREE = 111.19492664455873
const val BATTERY_WH = 32_000.0
const val PLAN_KMH = 90.0

/** A made-up straight road to the north. */
fun at(km: Double, eastKm: Double = 0.0) = LatLon(60 + km / KM_PER_DEGREE, 10 + eastKm / KM_PER_DEGREE * 2)

/** Per km: 80 Wh air, 50 Wh rolling, 20 Wh heating, and 5 Wh for each metre up, of which 3 come back on the way down. */
fun profile(km: Int, airWh: Double = 80.0, heatWh: Double = 20.0, heightM: (Double) -> Double = { 0.0 }) = EnergyProfile(
    batteryWh = BATTERY_WH,
    floorPercent = 10.0,
    distanceM = List(km * 2) { 500 },
    lineM = List(km * 2) { 500 },
    seconds = List(km * 2) { (1800 / PLAN_KMH).roundToInt() },
    airWh = List(km * 2) { (airWh / 2).roundToInt() },
    rollWh = List(km * 2) { 25 },
    hillWh = List(km * 2) { hillWh(heightM(it / 2.0 + 0.5) - heightM(it / 2.0)).roundToInt() },
    heatWh = List(km * 2) { (heatWh / 2).roundToInt() },
    heightM = List(km * 2 + 1) { heightM(it / 2.0).roundToInt() },
)

private fun hillWh(climb: Double) = if (climb > 0) climb * 5 else climb * 3

/** Leaves with 90%, charges to 80% at a charger after [chargerKm], and goes on to [endKm]. */
fun plan(chargerKm: Int = 100, endKm: Int = 180, chargerMinimum: Double = 10.0, start: Double = 90.0, heightM: (Double) -> Double = { 0.0 }): Plan {
    val profile = profile(endKm, heightM = heightM)
    val battery = mutableListOf(BatteryPoint(0.0, start))
    var percent = start
    fun drive(from: Int, to: Int) {
        for (i in from * 2 until to * 2) {
            percent -= (profile.airWh[i] + profile.rollWh[i] + profile.hillWh[i] + profile.heatWh[i]) / BATTERY_WH * 100
            battery += BatteryPoint((i + 1) * 500.0, percent)
        }
    }
    fun stop(kind: StopKind, km: Int, from: Int) = at(km.toDouble()).let { PlanStop(kind, "$kind $km", it.lat, it.lon, (km - from) * 1000.0, (km - from) / PLAN_KMH * 60) }
    val origin = stop(StopKind.ORIGIN, 0, 0).copy(departurePercent = start)
    drive(0, chargerKm)
    val charger = stop(StopKind.CHARGER, chargerKm, 0).copy(arrivalPercent = percent, departurePercent = 80.0, chargeMinutes = 30.0, minimumPercent = chargerMinimum)
    percent = 80.0
    drive(chargerKm, endKm)
    val end = stop(StopKind.DESTINATION, endKm, chargerKm).copy(arrivalPercent = percent, minimumPercent = 15.0)
    return Plan(PlanStatus.OK, stops = listOf(origin, charger, end), polyline = encodePolyline(List(endKm + 1) { at(it.toDouble()) }), battery = battery, profile = profile)
}

/** The road of [plan], but from km 40 to km 60 the car is on a ferry and needs nothing. */
fun ferryPlan(): Plan {
    val plan = plan()
    val road = plan.profile!!
    fun List<Int>.still() = mapIndexed { i, wh -> if (i in 80 until 120) 0 else wh }
    val profile = road.copy(airWh = road.airWh.still(), rollWh = road.rollWh.still(), hillWh = road.hillWh.still(), heatWh = road.heatWh.still())
    val saved = 20 * 150 / BATTERY_WH * 100
    // The charger is at km 100 and fills up to 80%, so the part after it stays the same.
    val battery = plan.battery.map { if (it.distanceM > 100_000) it else it.copy(percent = it.percent + saved * ((it.distanceM - 40_000) / 20_000).coerceIn(0.0, 1.0)) }
    val (from, to) = at(40.0) to at(60.0)
    val ferry = PlanFerry("Here–There", 40.0, 10.0, 20_000.0, 40_000.0, 26.7, 71.25, from.lat, from.lon, to.lat, to.lon)
    val charger = plan.stops[1].let { it.copy(ferries = listOf(ferry), arrivalPercent = it.arrivalPercent!! + saved) }
    return plan.copy(stops = listOf(plan.stops[0], charger, plan.stops[2]), profile = profile, battery = battery)
}

/** Drives along the plan, with its own battery, and tells the tracker what the car sees. */
class TestCar(val tracker: TripTracker, private val profile: EnergyProfile, var percent: Double = 90.0) {
    var km = 0.0
    var utc = 1_000_000.0
    var step = 1.0

    /** What the car shows. A test can replace it. */
    var shows: (Double) -> Double? = { floor(it / step + 0.5) * step }

    fun sample(isCharging: Int = 0, eastKm: Double = 0.0) = at(km, eastKm).let { LiveSample(utc, shows(percent), lat = it.lat, lon = it.lon, isCharging = isCharging) }

    fun drive(toKm: Double, driving: Double = 1.0, kmh: Double = PLAN_KMH, heatKw: Double = 1.8, silent: Boolean = false, each: () -> Unit = {}) {
        while (km < toKm - 1e-9) {
            val i = (km * 2 + 1e-6).toInt().coerceAtMost(profile.distanceM.lastIndex)
            val part = minOf(kmh * 5 / 3600, toKm - km) * 2
            val speed = kmh / PLAN_KMH
            val seconds = part * 1800 / kmh
            percent -= (part * (driving * (profile.rollWh[i] + profile.airWh[i] * speed * speed) + profile.hillWh[i]) + heatKw * seconds / 3.6) / BATTERY_WH * 100
            km += part / 2
            utc += seconds
            if (!silent) tracker.add(sample())
            each()
        }
    }

    fun stand(minutes: Double, kw: Double, isCharging: Int = 0, silent: Boolean = false) {
        repeat((minutes * 12).roundToInt()) {
            percent -= kw * 5 / 3.6 / BATTERY_WH * 100
            utc += 5
            if (!silent) tracker.add(sample(isCharging))
        }
    }
}

fun near(expected: Double, actual: Double, within: Double, what: String = "") =
    check(abs(expected - actual) <= within) { "$what expected $expected ± $within, got $actual" }
