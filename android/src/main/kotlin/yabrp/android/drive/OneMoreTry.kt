package yabrp.android.drive

import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason
import yabrp.shared.api.LiveSample
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM

private const val AFTER_M = 1_000.0

/** Less than this between two fixes is GPS that swings. */
private const val REAL_STEP_M = 25.0

/**
 * The one automatic try of design 11.7, rule 1. At home another device can hold the dongle, and it lets go when the car has left.
 * After 1 km of driving the car is on and away. If that try fails too, only the driver or opening yabrp tries again.
 */
class OneMoreTry {
    private var waitsFor: DongleState? = null
    private var tried = false
    private var last: LatLon? = null
    private var driven = 0.0

    /** Call it for every position of a trip. True once, when it is time. */
    fun now(state: DongleState, sample: LiveSample): Boolean {
        val here = LatLon(sample.lat ?: return false, sample.lon ?: return false)
        if (state == DongleState.Reading) tried = false
        val held = state is DongleState.Stopped && (state.reason == StopReason.UNREACHABLE || state.reason == StopReason.OTHER_DEVICE)
        if (!held || state !== waitsFor) {
            // The answer to the automatic try is not a reason for another one.
            if (tried && held) return false
            waitsFor = if (held) state else null
            driven = 0.0
            last = here
            return false
        }
        val step = last?.let { distanceM(it, here) } ?: 0.0
        if (step < REAL_STEP_M) return false
        last = here
        driven += step
        if (driven < AFTER_M) return false
        waitsFor = null
        tried = true
        return true
    }
}
