package yabrp.server.planner

import kotlin.math.abs

/** Main roads are built with at most 6 to 8%. Steeper than this between two samples means that the terrain is not the road. */
private const val STEEPEST = 0.08

/**
 * Heights of the road from heights of the terrain, which has a mountain above a tunnel and a valley below a bridge.
 * Keeps the first and the last point, because no trip starts in a tunnel, and between them the most points that one road
 * of at most [STEEPEST] can pass through. Draws straight lines over the rest.
 * The samples should be some hundred metres apart, because terrain models are too rough for less.
 */
// shortcut: compares all pairs, fine for the few thousand samples of any drive in Europe.
internal fun roadHeights(along: List<Double>, terrain: List<Double>): List<Double> {
    val length = along.last() - along.first()
    if (length == 0.0) return terrain
    // A short trip up a steep hill is steeper as a whole.
    val steepest = maxOf(STEEPEST, abs(terrain.last() - terrain.first()) / length)
    // How many points the best road from the first point to this one keeps. 0 means that there is no such road.
    val kept = IntArray(terrain.size).also { it[0] = 1 }
    val before = IntArray(terrain.size) { -1 }
    for (i in terrain.indices) {
        for (j in i - 1 downTo 0) {
            // A hair more, because the distances are sums of fractions.
            if (kept[j] > 0 && kept[j] >= kept[i] && abs(terrain[i] - terrain[j]) <= steepest * (along[i] - along[j]) + 1e-6) {
                kept[i] = kept[j] + 1
                before[i] = j
            }
        }
    }
    val road = generateSequence(terrain.lastIndex) { before[it] }.takeWhile { it >= 0 }.toList().asReversed()
    return along.map { at -> interpolate(road, at, { along[it] }, { terrain[it] }) }
}
