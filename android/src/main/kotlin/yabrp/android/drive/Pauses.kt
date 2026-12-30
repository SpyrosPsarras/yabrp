package yabrp.android.drive

import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import kotlin.math.min
import kotlin.math.pow

/** After an answer that brought nothing, the next question for the same reason waits this long, then twice as long, up to 15 minutes. */
private val PAUSES_S = listOf(60.0, 120.0, 240.0, 480.0, 900.0)

/** The battery rose by this much since the last answer, by a charge or a value of the car: a plan may work now that did not. Less never helps. */
private const val NEW_BATTERY_POINTS = 3.0

/**
 * What the server knew when it answered, and where the car was. Each new plan costs data and a wake-up of the radio, so the same question does
 * not go out again. [moving]: the car drives.
 */
data class Situation(val batteryPercent: Double, val charges: Int, val at: LatLon? = null, val moving: Boolean = false)

/**
 * How long the drive waits before it asks the server again for the same [reason], after an answer that brought nothing: no plan, a plan
 * that does not work, or a new road that the car does not take. Something real starts it again at once: the battery rises by 3 points, the
 * car charges, the reason changes, or [wake] for a tap of the driver or a network that is back. The first question never waits.
 * With [awayM] the car has got so far from the place of the answer: the pause ends once, and the next one after it doubles as before, so a
 * long detour does not ask more often. The way doubles too. While the car drives, a pause is never longer than [longestS] and its way never
 * longer than [farthestM].
 */
class Pauses(private val awayM: Double? = null, private val longestS: Double? = null, private val farthestM: Double? = null) {
    private var reason: Any? = null
    private var misses = 0
    private var until = 0.0
    private var missedAt = 0.0
    private var then: Situation? = null

    /** The time at which [reason] may be asked again, in seconds like [now]. */
    fun nextAt(reason: Any?, now: Situation): Double {
        val then = then
        if (reason != this.reason || then == null || now.batteryPercent - then.batteryPercent >= NEW_BATTERY_POINTS || now.charges != then.charges) {
            wake()
            return 0.0
        }
        val from = then.at
        val way = awayM?.let { it * 2.0.pow(misses - 1) }?.let { if (now.moving && farthestM != null) min(it, farthestM) else it }
        if (way != null && from != null && now.at != null && distanceM(from, now.at) >= way) return 0.0
        return if (now.moving && longestS != null) min(until, missedAt + longestS) else until
    }

    /** An answer for [reason] at [time] brought nothing. [pauseS] instead of the growing pause. */
    fun missed(reason: Any?, time: Double, now: Situation, pauseS: Double? = null) {
        if (reason != this.reason) wake()
        this.reason = reason
        until = time + (pauseS ?: PAUSES_S[min(misses, PAUSES_S.lastIndex)])
        missedAt = time
        misses++
        then = now
    }

    /** It may ask once now, for example on the road of an answer that did not fit before. The next pause doubles as before. */
    fun once() {
        until = 0.0
    }

    /** It may ask at once again. */
    fun wake() {
        reason = null
        misses = 0
        until = 0.0
        then = null
    }
}
