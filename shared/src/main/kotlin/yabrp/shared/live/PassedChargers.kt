package yabrp.shared.live

import kotlinx.serialization.Serializable

/** Who is this far from a charger that he passed, and did not take the way back, drives on without it. */
private const val GIVES_UP_M = 2_000.0

/**
 * The chargers that the car has driven past, over all plans of a drive. Each new plan has a tracker of its own, for which such a charger is
 * ahead again, so without this yabrp would lead back to it for ever.
 *
 * The first new road leads back, also over an exit that is far away. Who leaves that road too, more than 2 km from the charger, goes on
 * without it.
 */
class PassedChargers(known: Map<String, Step> = emptyMap()) {
    @Serializable
    enum class Step { TOLD, LED_BACK, GONE }

    private val steps = known.toMutableMap()

    /** To keep it while the app is not running. */
    val all: Map<String, Step> get() = steps.toMap()

    /** The car drives past [charger]. True the first time, when the driver should hear it. */
    fun tell(charger: String): Boolean = steps.putIfAbsent(charger, Step.TOLD) == null

    /** The car needs a new road, and [charger] is its next stop. Whether that road leads to it. */
    fun leadsTo(charger: String, awayM: Double): Boolean {
        if (steps[charger] == Step.LED_BACK && awayM > GIVES_UP_M) steps[charger] = Step.GONE
        return !isGone(charger)
    }

    /** The driver has a road back to [charger] now. One that never came, without a network, is none that he ignored. */
    fun leadsBack(charger: String) {
        if (steps[charger] == Step.TOLD) steps[charger] = Step.LED_BACK
    }

    /** The driver goes on without it. */
    fun leave(charger: String) {
        steps[charger] = Step.GONE
    }

    /** The driver wants to go there after all. */
    fun want(charger: String) {
        steps -= charger
    }

    fun isGone(charger: String) = steps[charger] == Step.GONE
}
