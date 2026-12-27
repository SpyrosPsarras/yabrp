package yabrp.android.drive

import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason
import yabrp.shared.api.LiveSample
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM

/** So far in a straight line from the place of the failed check. Steps that only add up do not count, because GPS wanders. */
private const val AWAY_M = 1_000.0

/** Worse fixes say nothing about driving. */
private const val GOOD_M = 30f
private const val DRIVING_FIXES = 6
private val DRIVING_KMH = 15.0..200.0
private val FIX_GAP_S = 1.0..20.0

/**
 * The one automatic try of design 11.7, rule 1. At home another device can hold the dongle, and it lets go when the car has left.
 * A request to a parked car can set off its alarm, so all of this must be true: the car is 1 km away from where the check failed, and
 * the last fixes in a row are good, each tells a driving speed, and the car really came that far between them.
 * If that try fails too, only the driver or opening yabrp tries again.
 */
class OneMoreTry {
    private class Fix(val at: LatLon, val utc: Double)

    private var waitsFor: DongleState? = null
    private var tried = false
    private var failedAt: LatLon? = null
    private val run = ArrayDeque<Fix>()

    /** Call it for every position of a trip, with its [accuracyM]. True once, when it is time. */
    fun now(state: DongleState, sample: LiveSample, accuracyM: Float?): Boolean {
        val here = LatLon(sample.lat ?: return false, sample.lon ?: return false)
        val utc = sample.utc ?: return false
        if (state == DongleState.Reading) tried = false
        val held = state is DongleState.Stopped && (state.reason == StopReason.UNREACHABLE || state.reason == StopReason.OTHER_DEVICE)
        if (!held || state !== waitsFor) {
            // The answer to the automatic try is not a reason for another one.
            if (tried && held) return false
            waitsFor = if (held) state else null
            failedAt = null
            run.clear()
            if (!held) return false
        }
        if (accuracyM == null || accuracyM > GOOD_M) return false.also { run.clear() }
        val from = failedAt ?: here.also { failedAt = it }
        if (!goesOn(here, utc, sample.speed)) run.clear()
        if ((sample.speed ?: 0.0) in DRIVING_KMH) run.addLast(Fix(here, utc))
        while (run.size > DRIVING_FIXES) run.removeFirst()
        if (run.size < DRIVING_FIXES || distanceM(from, here) < AWAY_M || !gotSomewhere()) return false
        waitsFor = null
        tried = true
        return true
    }

    /** The car drove from the last fix to this one, at a speed that a car has. */
    private fun goesOn(here: LatLon, utc: Double, kmh: Double?): Boolean {
        val last = run.lastOrNull() ?: return true
        val seconds = utc - last.utc
        return (kmh ?: 0.0) in DRIVING_KMH && seconds in FIX_GAP_S && distanceM(last.at, here) / seconds * 3.6 in DRIVING_KMH
    }

    /** A car that drives gets away. A signal that jumps to and fro does not, whatever speed it tells. */
    private fun gotSomewhere(): Boolean {
        val steps = run.zipWithNext { a, b -> distanceM(a.at, b.at) }.sum()
        return distanceM(run.first().at, run.last().at) > steps / 2
    }
}
