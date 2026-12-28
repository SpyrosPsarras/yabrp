package yabrp.server.planner

import yabrp.shared.api.ShownAverage
import yabrp.shared.api.ShownReply
import yabrp.shared.plan.VehicleProfile
import yabrp.shared.plan.facts
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt

/** A normal mix: half of the road in towns and half on motorways. With it the e-Golf's profile gives 145 Wh/km, and ev-database estimates 149. */
private const val TOWN_KMH = 45.0
private const val MOTORWAY_KMH = 110.0
private const val MILD_C = 20.0

/** How wrong the reference can be: always, for an unknown speed, for an unknown temperature, and for 100 km. */
private const val ALWAYS = 0.08
private const val NO_SPEED = 0.12
private const val NO_TEMPERATURE = 0.05
private const val SHORT = 0.1

/** A slow average has stops, traffic and short cold trips in it, and the model knows none of them. */
private val SLOW = listOf(30.0 to 0.3, 60.0 to 0.12, 90.0 to 0.0)

/** Two out of three cars are within this share of their profile. */
private const val PROFILE = 0.15

/** An average is a reason to change the number only when it is this many doubts away. */
private const val CLEAR = 1.5

/**
 * The mean of the squared speed over the road, compared with the square of the average speed. Air drag follows the first one. A single
 * long trip has 1.05 to 1.4 (332 roads of cached plans), a mix of town and motorway up to 1.7. The display adds up both kinds, so this
 * is the middle.
 */
private val UNEVEN = listOf(30.0 to 1.6, 55.0 to 1.45, 65.0 to 1.4, 80.0 to 1.27, 95.0 to 1.14, 110.0 to 1.0)

/** Works out the consumption at 110 km/h from an average over mixed roads, with the same model as the plans. */
internal fun shown(average: ShownAverage, vehicle: VehicleProfile): ShownReply {
    val kmh = average.averageKmh ?: (2 / (1 / TOWN_KMH + 1 / MOTORWAY_KMH))
    val temperature = average.temperatureC ?: MILD_C
    val factor = if (average.averageKmh != null) interpolate(UNEVEN, kmh, { it.first }, { it.second }) else (TOWN_KMH.pow(2) + MOTORWAY_KMH.pow(2)) / 2 / kmh.pow(2)
    // Air drag as at the higher speed, heating by the clock of the real one.
    val calm = Weather(temperature, 0.0, 0.0, 0.0)
    val consumption = Consumption(vehicle)
    val heat = consumption.segment(1000.0, 3600 / kmh, 0.0, 0.0, calm).heatWh
    val drive = consumption.segment(1000.0, 3600 / (kmh * factor.pow(0.5)), 0.0, 0.0, calm).let { it.airWh + it.rollWh }
    val reference = vehicle.referenceWhPerKm
    val limits = vehicle.facts.references
    val still = consumption.segment(1000.0, 3600 / 110.0, 0.0, 0.0, Weather(MILD_C, 0.0, 0.0, 0.0)).heatWh
    val found = ((reference - still) * (average.whPerKm - heat) / drive + still).coerceIn(limits)

    var doubt = ALWAYS
    doubt = hypot(doubt, if (average.averageKmh == null) NO_SPEED else interpolate(SLOW, kmh, { it.first }, { it.second }))
    if (average.temperatureC == null) doubt = hypot(doubt, NO_TEMPERATURE)
    doubt = hypot(doubt, SHORT * (100 / (average.overKm ?: 100.0).coerceAtLeast(10.0)).pow(0.5))
    val differs = abs(found / reference - 1) > CLEAR * doubt
    // Between the profile and the display, each by its doubt.
    val advice = reference + (found - reference) * PROFILE.pow(2) / (PROFILE.pow(2) + doubt.pow(2))

    val missing = listOfNotNull("average speed".takeIf { average.averageKmh == null }, "outside temperature".takeIf { average.temperatureC == null }, "distance".takeIf { average.overKm == null })
    val text = "On ${if (average.averageKmh == null) "a normal mixed drive" else "such a drive"} yabrp expects ${kwh(drive + heat)} from this car, and yours shows ${kwh(average.whPerKm)}. " +
        "That fits to ${kwh(found)} at 110 km/h, give or take ${kwh(found * doubt)}. " +
        (if (differs) "So your car differs from the ${kwh(reference)} of the profile. yabrp suggests ${kwh(advice)}, between the two." else "The ${kwh(reference)} of the profile fits as well, so there is no reason to change it.") +
        if (missing.isEmpty() || differs) "" else " It gets surer with the ${missing.joinToString(" and the ")}."
    return ShownReply(found, found * doubt, drive + heat, differs, advice, text)
}

private fun kwh(whPerKm: Double) = "${(whPerKm.roundToInt() / 10.0)}".removeSuffix(".0") + " kWh/100 km"
