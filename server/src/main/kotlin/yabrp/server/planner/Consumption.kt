package yabrp.server.planner

import yabrp.shared.plan.Correction
import yabrp.shared.plan.VehicleProfile
import kotlin.math.abs
import kotlin.math.cos

private const val GRAVITY = 9.81
private const val REFERENCE_TEMPERATURE_C = 20.0
private const val REFERENCE_MS = 110 / 3.6

/** Below this the road counts as dry. */
private const val RAIN_MM_PER_HOUR = 0.1

/**
 * The energy of a road segment, split so that the live correction can change one part. Air and rolling are what the segment would
 * cost more if they doubled, also on a descent, where less of it comes back. The hill is the rest of the driving energy.
 */
internal class Energy(val airWh: Double, val rollWh: Double, val hillWh: Double, val heatWh: Double) {
    fun wh(correction: Correction) = correction.wh(airWh, rollWh, hillWh, heatWh)
}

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
    ) = segment(distanceM, seconds, climbM, headingDeg, weather, ferry).wh(Correction.NONE)

    fun segment(
        distanceM: Double,
        seconds: Double,
        climbM: Double,
        headingDeg: Double,
        weather: Weather,
        ferry: Boolean = false,
    ): Energy {
        val auxWh = auxKw(weather.temperatureC) * seconds / 3.6
        // On board the car is off.
        if (ferry) return Energy(0.0, 0.0, 0.0, 0.0)
        if (distanceM <= 0) return Energy(0.0, 0.0, 0.0, auxWh)

        val headWind = weather.windMs * if (weather.windFromDeg.isNaN()) 1.0 else cos(Math.toRadians(weather.windFromDeg - headingDeg))
        val airSpeed = (distanceM / seconds + headWind) / REFERENCE_MS
        val density = (REFERENCE_TEMPERATURE_C + 273.15) / (weather.temperatureC + 273.15)
        // A tail wind faster than the car pushes it, so the sign has to survive the square.
        val air = referenceAir * density * airSpeed * abs(airSpeed)
        val rain = if (weather.rainMmPerHour >= RAIN_MM_PER_HOUR) vehicle.rainRollingFactor else 1.0
        val grade = vehicle.massKg * GRAVITY * climbM / distanceM

        val wheelWh = distanceM * (air + rolling * rain + grade) / 3600
        val mostBackWh = vehicle.regenMaxKw * seconds / 3.6
        // How much a bit more force at the wheels costs at the battery. Nothing while the brakes take the rest anyway.
        val (moveWh, share) = when {
            wheelWh > 0 -> wheelWh / vehicle.driveEfficiency to 1 / vehicle.driveEfficiency
            wheelWh * vehicle.regenEfficiency > -mostBackWh -> wheelWh * vehicle.regenEfficiency to vehicle.regenEfficiency
            else -> -mostBackWh to 0.0
        }
        val airWh = distanceM * air / 3600 * share
        val rollWh = distanceM * rolling * rain / 3600 * share
        return Energy(airWh, rollWh, moveWh - airWh - rollWh, auxWh)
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
