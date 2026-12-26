package yabrp.shared.plan

import kotlinx.serialization.Serializable

/**
 * The road of a plan in pieces of about 500 m, with the energy yabrp's model gives each piece. With it a phone can follow the
 * battery without a signal. Each list has one value per piece, except [heightM].
 *
 * The energy of a piece is [airWh] + [rollWh] + [hillWh] + [heatWh]. The first two are what grows when the car needs more than
 * the model thinks, so the trip correction counts for them only. A climb needs its energy in any case.
 */
@Serializable
data class EnergyProfile(
    /** The energy of a full battery. */
    val batteryWh: Double,
    /** The battery should not go below this anywhere on the road. */
    val floorPercent: Double,
    val distanceM: List<Int>,
    /** Length of the piece on the drawn line, [Plan.polyline]. It differs a little from the length of the road. */
    val lineM: List<Int>,
    /** The time the model gives the car for the piece. */
    val seconds: List<Int>,
    /** Air drag. It grows with the square of the speed. */
    val airWh: List<Int>,
    val rollWh: List<Int>,
    /** What slopes add, and what a descent gives back below zero. */
    val hillWh: List<Int>,
    /** Heating or cooling. It runs by the clock. */
    val heatWh: List<Int>,
    /** Metres above sea level at the start and at the end of each piece, so one value more than the other lists. */
    val heightM: List<Int>,
)

/** How this trip differs from the model. Everything at 1 means that it does not. */
@Serializable
data class Correction(
    /** Multiplies the energy for air drag and rolling. */
    val driving: Double = 1.0,
    /** The real speed, compared with the plan. */
    val speed: Double = 1.0,
    /** 0 is nothing learned yet, 1 is certain. */
    val trust: Double = 0.0,
) {
    init {
        require(driving in 0.5..2.0 && speed in 0.5..2.0 && trust in 0.0..1.0) { "The correction is out of range" }
    }

    fun wh(airWh: Double, rollWh: Double, hillWh: Double, heatWh: Double) =
        hillWh + driving * (rollWh + airWh * speed * speed) + heatWh / speed

    companion object {
        val NONE = Correction()
    }
}
