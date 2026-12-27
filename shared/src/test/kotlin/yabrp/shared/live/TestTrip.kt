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

/** The plan drives at 45 km/h for the first [townKm] and at 90 after it. Per km: 80 Wh air, 50 Wh rolling, 20 Wh heating, and 5 Wh for each metre up, of which 3 come back on the way down. */
fun profile(km: Int, townKm: Int = 0, airWh: Double = 80.0, heatWh: Double = 20.0, heightM: (Double) -> Double = { 0.0 }) = EnergyProfile(
    batteryWh = BATTERY_WH,
    floorPercent = 10.0,
    distanceM = List(km * 2) { 500 },
    lineM = List(km * 2) { 500 },
    seconds = List(km * 2) { (1800 / PLAN_KMH).roundToInt() * if (it < townKm * 2) 2 else 1 },
    airWh = List(km * 2) { (airWh / 2 / if (it < townKm * 2) 4 else 1).roundToInt() },
    rollWh = List(km * 2) { 25 },
    hillWh = List(km * 2) { hillWh(heightM(it / 2.0 + 0.5) - heightM(it / 2.0)).roundToInt() },
    heatWh = List(km * 2) { (heatWh / 2).roundToInt() },
    heightM = List(km * 2 + 1) { heightM(it / 2.0).roundToInt() },
)

private fun hillWh(climb: Double) = if (climb > 0) climb * 5 else climb * 3

/** Leaves with 90%, charges to 80% at a charger after [chargerKm], and goes on to [endKm]. */
fun plan(chargerKm: Int = 100, endKm: Int = 180, chargerMinimum: Double = 10.0, start: Double = 90.0, townKm: Int = 0, heightM: (Double) -> Double = { 0.0 }): Plan {
    val profile = profile(endKm, townKm, heightM = heightM)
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

/** The same trip with a ferry between these km, at 20 km/h. */
fun ferryPlan(fromKm: Int = 40, toKm: Int = 60, start: Double = 90.0): Plan {
    val road = plan(start = start)
    fun List<Int>.sea(value: Int) = mapIndexed { i, it -> if (i in fromKm * 2 until toKm * 2) value else it }
    val profile = road.profile!!.let { it.copy(seconds = it.seconds.sea(90), airWh = it.airWh.sea(0), rollWh = it.rollWh.sea(0), hillWh = it.hillWh.sea(0), heatWh = it.heatWh.sea(0)) }
    val points = (toKm - fromKm) * 150 / 320.0
    val sea = (toKm - fromKm) * 1000.0
    val port = at(fromKm.toDouble())
    val other = at(toKm.toDouble())
    val ferry = PlanFerry("A - B", sea / 1000 * 3, 0.0, sea, fromKm * 1000.0, fromKm / PLAN_KMH * 60, 0.0, port.lat, port.lon, other.lat, other.lon)
    val battery = road.battery.map { point ->
        val passed = ((point.distanceM / 1000 - fromKm) / (toKm - fromKm)).coerceIn(0.0, 1.0)
        if (point.distanceM <= 100_000) point.copy(percent = point.percent + points * passed) else point
    }
    val charger = road.stops[1].let { it.copy(arrivalPercent = it.arrivalPercent!! + points, ferries = listOf(ferry)) }
    return road.copy(profile = profile, battery = battery, stops = listOf(road.stops[0], charger, road.stops[2]))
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
            val speed = kmh * profile.seconds[i] / 1800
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
