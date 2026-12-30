package yabrp.server.planner

import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.VehicleProfile
import java.time.Instant
import kotlin.math.roundToInt

/** New weather also explains the road just driven, as in [Drive.refresh]. */
private const val EXPLAINED_M = 20_000.0
private const val WEATHER_POINTS = 20

/**
 * The forecast for a plan without one that the server has only from its disk, after a restart: its road with a height at each point is
 * gone. Each piece of the profile keeps its hills. Its air drag, rolling and heating change by as much as the model of the whole piece
 * says, from the weather that the plan had ([wishes], [start]) to the forecast. The car is [atM] along the road [now].
 */
internal suspend fun WeatherSource.restored(plan: Plan, vehicle: VehicleProfile, wishes: Preferences, start: Instant, atM: Double, now: Instant): EnergyProfile {
    val old = checkNotNull(plan.profile)
    val line = decodePolyline(plan.polyline)
    val drawn = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    fun at(metres: Double): LatLon {
        val i = drawn.indexOfFirst { it >= metres }.let { if (it < 1) if (metres <= 0) 1 else drawn.lastIndex else it }
        val part = ((metres - drawn[i - 1]) / (drawn[i] - drawn[i - 1]).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
        return between(line[i - 1], line[i], part)
    }
    val ends = old.lineM.runningFold(0.0) { sum, m -> sum + m }
    val along = old.distanceM.runningFold(0.0) { sum, m -> sum + m }
    val clock = old.seconds.runningFold(0.0) { sum, s -> sum + s }
    val pieces = old.lineM.indices
    val heading = pieces.map { headingDeg(at(ends[it]), at(ends[it + 1])) }
    val middle = pieces.map { at((ends[it] + ends[it + 1]) / 2) }

    val month = wishes.month ?: Climate.month(start)
    val before = pieces.map { i ->
        wishes.weather?.let { Weather(it.temperatureC, it.headWindMs, Double.NaN, if (it.rain) 1.0 else 0.0) }
            ?: Climate.weather(middle[i], heading[i], month, careful = wishes.month == null)
    }
    val here = pieces.firstOrNull { along[it + 1] > atM } ?: pieces.last
    val asked = (0 until WEATHER_POINTS).map { here + (it * (pieces.last - here) / (WEATHER_POINTS - 1.0)).roundToInt() }.distinct()
    val forecast = weather(asked.map { middle[it] }, asked.map { now.plusMillis(((clock[it] - clock[here]) * 1000).toLong()) })
    val after = pieces.map { i -> forecast[asked.indices.minBy { kotlin.math.abs(asked[it] - i) }] }

    val model = Consumption(vehicle)
    val heights = old.heightM.takeIf { it.size == old.lineM.size + 1 }
    fun piece(i: Int, weather: Weather) =
        model.segment(old.distanceM[i].toDouble(), old.seconds[i].toDouble().coerceAtLeast(1.0), heights?.let { (it[i + 1] - it[i]).toDouble() } ?: 0.0, heading[i], weather)
    val air = old.airWh.toMutableList()
    val roll = old.rollWh.toMutableList()
    val heat = old.heatWh.toMutableList()
    // A part that is almost nothing in the model, as on a ferry, stays as it was.
    fun scaled(now: Int, from: Double, to: Double) = if (from > 1) (now * to / from).roundToInt() else now
    for (i in pieces) {
        if (along[i + 1] < atM - EXPLAINED_M) continue
        val (was, will) = piece(i, before[i]) to piece(i, after[i])
        air[i] = scaled(air[i], was.airWh, will.airWh)
        roll[i] = scaled(roll[i], was.rollWh, will.rollWh)
        heat[i] = if (was.heatWh > 1) scaled(heat[i], was.heatWh, will.heatWh) else will.heatWh.roundToInt()
    }
    return old.copy(airWh = air, rollWh = roll, heatWh = heat)
}
