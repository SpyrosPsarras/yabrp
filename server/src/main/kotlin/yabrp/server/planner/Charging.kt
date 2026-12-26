package yabrp.server.planner

import yabrp.shared.plan.ChargePoint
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
