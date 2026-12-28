package yabrp.server.simulator

import yabrp.server.planner.Weather
import yabrp.shared.api.LiveSample
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.eastM
import yabrp.shared.geo.northM
import yabrp.shared.plan.Plan
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.random.Random

/** What the simulated car does differently from the plan. */
data class Habits(
    /** Multiplies the energy the motor takes, on climbs too. The plan's own idea only multiplies air and rolling. */
    val thirst: Double = 1.0,
    val speed: Double = 1.0,
    /** The speed that depends on the place: km from the start and the speed of the plan give the real km/h. */
    val drives: ((Double, Double) -> Double)? = null,
    /** The real battery, compared with the profile. */
    val battery: Double = 1.0,
    /** kW on top of the normal heating. */
    val extraHeatKw: Double = 0.0,
)

/** A terrain model is too rough for the slope of less road than this. */
private const val HEIGHT_STEP_M = 100
private const val SLOPE_STEP_M = 400

/** The road of a plan as a car sees it: where it is and how fast the traffic goes. The [heights] are the real ones and not those of the plan, which can be wrong. */
class SimulatedRoad(private val plan: Plan, heights: (List<LatLon>) -> List<Double>) {
    private val profile = plan.profile!!
    private val line = decodePolyline(plan.polyline)
    private val drawn = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    private val along = profile.distanceM.runningFold(0.0) { a, b -> a + b }
    private val lineAlong = profile.lineM.runningFold(0.0) { a, b -> a + b }
    val stopsM = plan.stops.runningFold(0.0) { sum, stop -> sum + stop.distanceM }.drop(1)
    val lengthM = along.last()

    private fun List<Double>.at(value: Double) = binarySearch(value).let { if (it >= 0) it else -it - 2 }.coerceIn(0, size - 2)

    fun kmh(m: Double) = along.at(m).let { profile.distanceM[it] * 3.6 / max(1, profile.seconds[it]) }

    private val high = heights(List((lengthM / HEIGHT_STEP_M).toInt() + 1) { place(it * HEIGHT_STEP_M.toDouble()) }).chunked(SLOPE_STEP_M / HEIGHT_STEP_M) { it.first() }

    fun slope(m: Double) = (m / SLOPE_STEP_M).toInt().coerceIn(0, max(0, high.size - 2)).let { if (high.size < 2) 0.0 else (high[it + 1] - high[it]) / SLOPE_STEP_M }

    fun place(m: Double): LatLon {
        val piece = along.at(m)
        val target = lineAlong[piece] + (m - along[piece]) / max(1, profile.distanceM[piece]) * profile.lineM[piece]
        val i = drawn.at(target)
        val part = if (drawn[i + 1] > drawn[i]) (target - drawn[i]) / (drawn[i + 1] - drawn[i]) else 0.0
        return LatLon(line[i].lat + (line[i + 1].lat - line[i].lat) * part, line[i].lon + (line[i + 1].lon - line[i].lon) * part)
    }

    /** Battery points the planner's model gives this part of the road, without a correction. */
    fun modelPercent(fromM: Double, toM: Double): Double {
        fun used(m: Double): Double {
            val i = along.at(m)
            fun wh(piece: Int) = (profile.airWh[piece] + profile.rollWh[piece] + profile.hillWh[piece] + profile.heatWh[piece]).toDouble()
            return (0 until i).sumOf(::wh) + wh(i) * (m - along[i]) / max(1, profile.distanceM[i])
        }
        return (used(toM) - used(fromM)) / profile.batteryWh * 100
    }

    /** Degrees, 0 is north. */
    fun heading(m: Double) = place(max(0.0, m - 150)).let { a -> place(min(lengthM, m + 150)).let { b -> atan2(eastM(a, b), northM(a, b)) * 180 / PI } }
}

/**
 * An e-Golf with its own physics, second by second. It shares no code and no numbers with the planner. The forces come from the
 * same 190 Wh/km at 110 km/h, worked out by hand: 607 N at the wheels, of which 364 N air and 243 N rolling.
 */
class SimulatedCar(private val habits: Habits, private val real: Weather, private val random: Random, var percent: Double) {
    var utc = 0.0

    private fun heatKw() = habits.extraHeatKw + when (val t = real.temperatureC) {
        in -100.0..-10.0 -> 3.0 - (t + 10) * 0.15
        in -10.0..0.0 -> 2.0 - t * 0.1
        in 0.0..10.0 -> 2.0 - t * 0.1
        else -> max(0.3, 1.0 - (t - 10) * 0.07)
    }

    /** What leaves the battery now, as a dongle reads it. */
    var kw = 0.0
        private set

    private fun take(wattSeconds: Double) {
        percent = min(100.0, percent - wattSeconds / 3600 / (32_000 * habits.battery) * 100)
    }

    fun stand(seconds: Int, chargeKw: Double = 0.0) {
        take((heatKw() - chargeKw) * 1000 * seconds)
        utc += seconds
    }

    /** One second of driving. Returns the metres. Nobody holds the speed, and no road is as smooth as its 800 m samples. */
    fun drive(kmh: Double, slope: Double, headingDeg: Double): Double {
        val v = max(10.0, kmh * habits.speed * (1 + 0.07 * sin(utc / 47) + 0.02 * random.nextDouble(-1.0, 1.0))) / 3.6
        val wind = real.windMs * cos((real.windFromDeg - headingDeg) * PI / 180)
        val air = 364 * (v + wind) * abs(v + wind) / (30.556 * 30.556) * 293 / (273 + real.temperatureC)
        val bumps = 0.004 * sin(utc / 19)
        val force = air + 243 * (if (real.rainMmPerHour > 0.1) 1.1 else 1.0) + 1615 * 9.81 * (slope + bumps)
        val watt = if (force > 0) force * v / 0.9 * habits.thirst else max(-40_000.0, force * v * 0.7)
        kw = watt / 1000 + heatKw()
        take(watt + heatKw() * 1000)
        utc += 1
        return v
    }
}

/** What the car tells: battery % in whole steps and late, a shaky position, lost samples, and nonsense now and then. */
class SimulatedSensors(private val random: Random, private val step: Double = 1.0, private val power: Boolean = false, private val lateS: Int = 30) {
    private val seen = ArrayDeque<Double>()

    /** Call it every 5 seconds. */
    fun sample(car: SimulatedCar, place: LatLon, charging: Boolean = false): LiveSample? {
        seen.addLast(car.percent)
        val late = if (seen.size > lateS / 5) seen.removeFirst() else seen.first()
        if (random.nextDouble() < 0.05) return null
        val soc = if (random.nextDouble() < 0.004) listOf(0.0, 100.0, late + 25, late - 25).random(random).coerceIn(0.0, 100.0) else round(late / step) * step
        fun shake() = (random.nextDouble() + random.nextDouble() - 1) * 15 / 111_195
        return LiveSample(
            car.utc, soc.coerceIn(0.0, 100.0), lat = place.lat + shake(), lon = place.lon + shake() / cos(place.lat * PI / 180),
            isCharging = if (charging) 1 else 0, power = if (power && !charging) car.kw else null,
        )
    }
}
