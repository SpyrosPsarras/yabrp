package yabrp.android.drive

import yabrp.shared.geo.LatLon
import kotlin.math.exp

/** The arrow of a demo: at each frame the car goes on to that moment and says where it is. */
internal class DemoTrack(override val times: Int, private val car: DemoDrive, private val clock: DemoClock, private val drive: (Long) -> Unit) : Track {
    private var heading: Double? = null
    private var lastMs = 0L
    override val still get() = clock.pace(lastMs) == 0.0

    override fun at(nowMs: Long): Pair<LatLon, Double> {
        drive(nowMs)
        val seconds = ((nowMs - lastMs) / 1000.0).coerceIn(0.0, 0.1)
        lastMs = nowMs
        // It turns with the road a bit ahead, further ahead when the demo is fast, and softly, or the map would shake in each curve.
        val goal = car.heading((25 * clock.pace(nowMs) * AHEAD_S).coerceIn(10.0, 400.0))
        val before = heading
        heading = if (goal == null) before else if (before == null) goal else (before + ((goal - before + 540).mod(360.0) - 180) * (1 - exp(-seconds / TURN_S))).mod(360.0)
        return car.place to (heading ?: 0.0)
    }

    private companion object {
        const val AHEAD_S = 0.3
        const val TURN_S = 0.25
    }
}
