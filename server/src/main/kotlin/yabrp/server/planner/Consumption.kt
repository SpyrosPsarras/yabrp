package yabrp.server.planner

import yabrp.shared.plan.VehicleProfile
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max

private const val GRAVITY = 9.81
private const val REFERENCE_TEMPERATURE_C = 20.0
private const val REFERENCE_MS = 110 / 3.6

/** Below this the road counts as dry. */
private const val RAIN_MM_PER_HOUR = 0.1

/** The energy one road segment takes from the battery. Design 8.2. */
internal class Consumption(private val vehicle: VehicleProfile) {
    /** Force at the wheels at the reference point, from Wh per km at the battery. */
    private val referenceForce =
        (vehicle.referenceWhPerKm * 3.6 - auxKw(REFERENCE_TEMPERATURE_C) * 1000 / REFERENCE_MS) * vehicle.driveEfficiency
    private val referenceAir = referenceForce * vehicle.airShare
    private val rolling = referenceForce - referenceAir

    fun segmentWh(
        distanceM: Double,
        seconds: Double,
        climbM: Double,
        headingDeg: Double,
        weather: Weather,
        ferry: Boolean = false,
    ): Double {
        val auxWh = auxKw(weather.temperatureC) * seconds / 3.6
        if (ferry || distanceM <= 0) return auxWh

        val headWind = weather.windMs * cos(Math.toRadians(weather.windFromDeg - headingDeg))
        val airSpeed = (distanceM / seconds + headWind) / REFERENCE_MS
        val density = (REFERENCE_TEMPERATURE_C + 273.15) / (weather.temperatureC + 273.15)
        // A tail wind faster than the car pushes it, so the sign has to survive the square.
        val air = referenceAir * density * airSpeed * abs(airSpeed)
        val rain = if (weather.rainMmPerHour >= RAIN_MM_PER_HOUR) vehicle.rainRollingFactor else 1.0
        val grade = vehicle.massKg * GRAVITY * climbM / distanceM

        val wheelWh = distanceM * (air + rolling * rain + grade) / 3600
        val moveWh = if (wheelWh > 0) {
            wheelWh / vehicle.driveEfficiency
        } else {
            max(wheelWh * vehicle.regenEfficiency, -vehicle.regenMaxKw * seconds / 3.6)
        }
        return moveWh + auxWh
    }

    private fun auxKw(temperatureC: Double) = interpolate(vehicle.auxTable, temperatureC, { it.temperatureC }, { it.kw })
}

/** A straight line between the points, flat outside them. The points are sorted by [x]. */
internal inline fun <T> interpolate(points: List<T>, at: Double, x: (T) -> Double, y: (T) -> Double): Double {
    val next = points.indexOfFirst { x(it) >= at }
    if (next == -1) return y(points.last())
    if (next == 0) return y(points.first())
    val a = points[next - 1]
    val b = points[next]
    return y(a) + (y(b) - y(a)) * (at - x(a)) / (x(b) - x(a))
}
