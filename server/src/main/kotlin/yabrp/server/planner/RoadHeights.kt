package yabrp.server.planner

import kotlin.math.abs

/** Main roads are built with at most 6 to 8%. Above a tunnel and below a bridge the terrain is not the road, and there this is the most it climbs. */
private const val STEEPEST = 0.08

/**
 * No road climbs this much between two samples, so here is a tunnel or a bridge. The passes of Lysebotn, Aurland and Trollstigen have
 * up to 12% on 800 m. The public road server does not mark tunnels.
 */
private const val CLIFF = 0.15

/**
 * Heights of the road from heights of the terrain, which has a mountain above a tunnel and a valley below a bridge.
 * A steep road stays as it is. Only where the terrain is steeper than any road, the road goes from the first to the last cliff as one
 * of at most [STEEPEST] can. A tunnel under a gentle hill counts as a climb, because too much energy is the careful side.
 * The samples should be some hundred metres apart, because terrain models are too rough for less.
 */
internal fun roadHeights(along: List<Double>, terrain: List<Double>): List<Double> {
    val smooth = smooth(along, terrain)
    val road = terrain.toMutableList()
    var i = 0
    while (i < terrain.size) {
        if (abs(smooth[i] - terrain[i]) < 1e-6) {
            i++
            continue
        }
        // The first and the last point never move, so both sides of a stretch exist.
        val from = i - 1
        while (abs(smooth[i] - terrain[i]) >= 1e-6) i++
        val cliffs = (from until i).filter { abs(terrain[it + 1] - terrain[it]) > CLIFF * (along[it + 1] - along[it]) }
        if (cliffs.isEmpty()) continue
        // One cliff alone does not say where the other side is.
        val zone = if (cliffs.size == 1) from..i else cliffs.first()..cliffs.last() + 1
        smooth(along.slice(zone), terrain.slice(zone)).forEachIndexed { k, height -> road[zone.first + k] = height }
    }
    return road
}

/** Keeps the first and the last point, and between them the most points that one road of at most [STEEPEST] can pass through. Straight lines over the rest. */
// shortcut: compares all pairs, fine for the few thousand samples of any drive in Europe.
private fun smooth(along: List<Double>, terrain: List<Double>): List<Double> {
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
