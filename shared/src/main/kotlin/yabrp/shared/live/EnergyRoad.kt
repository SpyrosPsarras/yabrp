package yabrp.shared.live

import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import kotlin.math.max
import kotlin.math.min

/** What the model gives a part of the road. */
internal class Part(val metres: Double, val airWh: Double, val rollWh: Double, val hillWh: Double, val heatWh: Double, val seconds: Double) {
    fun drivingWh(speed: Double) = rollWh + airWh * speed * speed

    fun wh(correction: Correction) = correction.wh(airWh, rollWh, hillWh, heatWh)

    /** The same with [maxMs] as the top speed. */
    fun wh(correction: Correction, maxMs: Double): Double {
        val speed = min(correction.speed, maxMs * seconds / max(metres, 1.0))
        return if (speed >= correction.speed || speed <= 0) wh(correction) else hillWh + correction.driving * drivingWh(speed) + heatWh / speed
    }
}

/** The road just driven that a new forecast is checked against. */
internal const val EXPLAINED_M = 20_000.0

/**
 * This correction, learned with the forecast in [was], for the newer forecast in [now]. The energy of the last 20 km is what it
 * was. If the new forecast has more wind there, the car itself needed less, or the same wind would count twice.
 */
fun Correction.after(was: EnergyProfile, now: EnergyProfile, distanceM: Double) = after(EnergyRoad(was), EnergyRoad(now), distanceM)

internal fun Correction.after(was: EnergyRoad, now: EnergyRoad, distanceM: Double): Correction {
    val from = max(0.0, distanceM - EXPLAINED_M)
    val old = was.between(from, distanceM)
    val new = now.between(from, distanceM)
    val driven = new.drivingWh(speed)
    if (driven <= 0) return this
    val same = (old.wh(this) - new.hillWh - new.heatWh / speed) / driven
    return copy(driving = (driving + trust * (same - driving)).coerceIn(MIN_DRIVING, MAX_DRIVING))
}

/**
 * Turns metres of the plan into metres along its drawn line. The two differ from part to part, because a guessed road has more metres than
 * its line, so one scale for the whole trip is wrong.
 */
fun EnergyProfile.toLine(): (Double) -> Double = EnergyRoad(this)::lineAt

/** An [EnergyProfile] with sums from the start, so that any part of the road is two lookups. */
internal class EnergyRoad(profile: EnergyProfile) {
    private val along = sums(profile.distanceM)
    private val line = sums(profile.lineM)
    private val seconds = sums(profile.seconds)
    private val air = sums(profile.airWh)
    private val roll = sums(profile.rollWh)
    private val hill = sums(profile.hillWh)
    private val heat = sums(profile.heatWh)
    private val descent = sums(profile.hillWh.map { max(0, -it) })

    /** What the descents from the start to here gave back. */
    fun descentWh(toM: Double) = read(along, descent, toM)

    fun distanceAt(lineM: Double) = read(line, along, lineM)

    fun lineAt(distanceM: Double) = read(along, line, distanceM)

    fun between(fromM: Double, toM: Double) =
        Part(toM - fromM, part(air, fromM, toM), part(roll, fromM, toM), part(hill, fromM, toM), part(heat, fromM, toM), part(seconds, fromM, toM))

    /** The pieces of the road from one place to another. */
    inline fun walk(fromM: Double, toM: Double, visit: (Part) -> Unit) {
        var at = fromM
        while (at < toM) {
            var next = along.binarySearch(at).let { if (it >= 0) it + 1 else -it - 1 }
            // A piece can have 0 m, when a road ends with a very short step.
            while (next <= along.lastIndex && along[next] <= at) next++
            val end = if (next > along.lastIndex) toM else minOf(along[next], toM)
            visit(between(at, end))
            at = end
        }
    }

    private fun part(sums: DoubleArray, fromM: Double, toM: Double) = read(along, sums, toM) - read(along, sums, fromM)

    private fun sums(values: List<Int>) = DoubleArray(values.size + 1).also { for (i in values.indices) it[i + 1] = it[i] + values[i] }

    private fun read(x: DoubleArray, y: DoubleArray, at: Double): Double {
        val found = x.binarySearch(at)
        if (found >= 0) return y[found]
        val next = -found - 1
        if (next == 0) return y.first()
        if (next > x.lastIndex) return y.last()
        return y[next - 1] + (y[next] - y[next - 1]) * (at - x[next - 1]) / max(x[next] - x[next - 1], 1e-9)
    }
}
