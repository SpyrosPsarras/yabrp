package yabrp.server.structures

import yabrp.shared.geo.LatLon
import yabrp.shared.geo.Spot
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.eastM
import yabrp.shared.geo.nearest
import yabrp.shared.geo.northM
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

enum class StructureKind { TUNNEL, BRIDGE }

/** A tunnel or a long bridge of a main road, or a piece of one. [layer] is OpenStreetMap's: below 0 is under the ground. */
data class Structure(val kind: StructureKind, val line: List<LatLon>, val layer: Int)

/** Where a road runs in a tunnel or on a bridge, in metres from its start. [layer] is the one that is furthest from the ground. */
data class Stretch(val fromM: Double, val toM: Double, val kind: StructureKind, val layer: Int)

/** Shorter ones do not change the heights of a road, because the terrain is known every 40 to 60 m. */
private const val SHORTEST_M = 100.0

/** How far the kept line may be from the real one. */
private const val EXACT_M = 2.0

/** Looks at the road every so many metres. */
private const val STEP_M = 10.0

/** Two pieces of the same kind with less between them are one. */
private const val GAP_M = 30.0

/** The road only touches a shorter one, for example beside a portal. */
private const val TOUCH_M = 60.0

/** Cosine of 30 degrees. The road and the structure must go the same way, or the opposite one. */
private const val SAME_WAY = 0.866

/** The road is looked at in parts of this length. */
private const val PART_M = 5_000.0

/** A structure with the box around it. The line stays packed, because a trip needs few of a country's thousands. */
internal class Packed(val structure: () -> Structure, val south: Double, val north: Double, val west: Double, val east: Double)

internal fun List<LatLon>.lengthM() = zipWithNext(::distanceM).sum()

/**
 * The stretches of this road that run through one of the [structures]. [withinM] is how far apart the two drawings of the same road
 * may be: 8 m when both come from OpenStreetMap, 20 m for a road of Google. [along] are the metres of each point from the start, for a
 * caller who has them from the source of the road.
 */
fun List<LatLon>.through(structures: List<Structure>, withinM: Double = 8.0, along: List<Double>? = null) = through(structures.map(::pack), withinM, along)

internal fun pack(structure: Structure) = pack(structure.line) { structure }

internal fun pack(line: List<LatLon>, structure: () -> Structure) =
    Packed(structure, line.minOf { it.lat }, line.maxOf { it.lat }, line.minOf { it.lon }, line.maxOf { it.lon })

@JvmName("throughPacked")
internal fun List<LatLon>.through(structures: List<Packed>, withinM: Double, along: List<Double>?): List<Stretch> {
    val metres = along ?: zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    require(metres.size == size) { "Each point needs its metres" }
    val found = mutableListOf<Stretch>()
    var from = 0
    while (from < lastIndex) {
        var to = from + 1
        while (to < lastIndex && metres[to + 1] - metres[from] < PART_M) to++
        val part = subList(from, to + 1)
        val near = structures.within(part, withinM).map { it.structure() }
        if (near.isNotEmpty()) for (i in from until to) look(i, metres, near, withinM, found)
        from = to
    }
    return found.filter { it.toM - it.fromM >= TOUCH_M }
}

private fun List<Packed>.within(line: List<LatLon>, withinM: Double): List<Packed> {
    // A degree of latitude is 111 km, and one of longitude 19 km at 80 degrees north.
    val (lat, lon) = withinM / 111_000 to withinM / 19_000
    val (south, north) = line.minOf { it.lat } - lat to line.maxOf { it.lat } + lat
    val (west, east) = line.minOf { it.lon } - lon to line.maxOf { it.lon } + lon
    return filter { it.north >= south && it.south <= north && it.east >= west && it.west <= east }
}

/** Looks at the road from point [i] to the next one and adds what it finds to [found]. */
private fun List<LatLon>.look(i: Int, metres: List<Double>, near: List<Structure>, withinM: Double, found: MutableList<Stretch>) {
    val (a, b) = this[i] to this[i + 1]
    val length = distanceM(a, b)
    if (length == 0.0) return
    val steps = ceil(length / STEP_M).toInt()
    val step = (metres[i + 1] - metres[i]) / steps
    for (k in 0 until steps) {
        val part = (k + 0.5) / steps
        val place = LatLon(a.lat + (b.lat - a.lat) * part, a.lon + (b.lon - a.lon) * part)
        val here = near.map { it to it.line.nearest(place) }.filter { (one, spot) -> spot.distanceM <= withinM && sameWay(a, b, one.line, spot) }
            .minByOrNull { it.second.distanceM }?.first ?: continue
        val start = metres[i] + k * step
        val last = found.lastOrNull()
        if (last != null && last.kind == here.kind && start - last.toM <= GAP_M) {
            found[found.lastIndex] = last.copy(toM = start + step, layer = if (abs(here.layer) > abs(last.layer)) here.layer else last.layer)
        } else {
            found += Stretch(start, start + step, here.kind, here.layer)
        }
    }
}

private fun sameWay(a: LatLon, b: LatLon, line: List<LatLon>, spot: Spot): Boolean {
    val (c, d) = line[spot.index] to line[minOf(spot.index + 1, line.lastIndex)]
    val (x, y) = eastM(a, b) to northM(a, b)
    val (u, v) = eastM(c, d) to northM(c, d)
    return abs(x * u + y * v) >= SAME_WAY * hypot(x, y) * hypot(u, v)
}

/** A piece of road as OpenStreetMap has it. */
class Way(val tunnel: String?, val bridge: String?, val layer: Int?, val line: List<LatLon>) {
    // A gallery against avalanches stands on the slope, but the terrain model shows the slope and not the road.
    val kind = when {
        tunnel == "yes" || tunnel == "avalanche_protector" -> StructureKind.TUNNEL
        bridge != null && bridge != "no" -> StructureKind.BRIDGE
        else -> null
    }
}

/**
 * The structures of at least [SHORTEST_M] in these ways. OpenStreetMap cuts a long tunnel where the lanes or the speed limit change, so
 * the length counts over all pieces that touch.
 */
fun structures(ways: List<Way>): List<Structure> = ways.filter { it.kind != null && it.line.size > 1 }.groupBy { it.kind!! }.flatMap { (kind, same) ->
    val head = HashMap<LatLon, LatLon>()
    fun find(place: LatLon): LatLon {
        var top = place
        while (head.getOrPut(top) { top } != top) top = head.getValue(top)
        head[place] = top
        return top
    }
    for (way in same) head[find(way.line.first())] = find(way.line.last())
    val lengths = same.groupBy { find(it.line.first()) }.mapValues { (_, group) -> group.sumOf { it.line.lengthM() } }
    val long = same.filter { lengths.getValue(find(it.line.first())) >= SHORTEST_M }
    joined(long).map { (layer, line) -> Structure(kind, line.simple(), layer ?: if (kind == StructureKind.TUNNEL) -1 else 1) }
}

/** Joins pieces of the same layer where only two of them meet. */
private fun joined(ways: List<Way>): List<Pair<Int?, List<LatLon>>> {
    val open = ways.map { it.layer to it.line }.toMutableList()
    val ends = HashMap<LatLon, Int>()
    for (way in ways) for (end in listOf(way.line.first(), way.line.last())) ends.merge(end, 1, Int::plus)
    val byEnd = HashMap<LatLon, MutableSet<Int>>()
    fun link(i: Int) = listOf(open[i].second.first(), open[i].second.last()).forEach { byEnd.getOrPut(it) { mutableSetOf() } += i }
    fun unlink(i: Int) = listOf(open[i].second.first(), open[i].second.last()).forEach { byEnd[it]?.remove(i) }
    open.indices.forEach(::link)
    val gone = BooleanArray(open.size)
    for ((place, count) in ends) {
        if (count != 2) continue
        val (i, j) = byEnd.getValue(place).toList().takeIf { it.size == 2 } ?: continue
        val (one, two) = open[i] to open[j]
        if (one.first != two.first) continue
        unlink(i)
        unlink(j)
        val before = if (one.second.last() == place) one.second else one.second.asReversed()
        val after = if (two.second.first() == place) two.second else two.second.asReversed()
        open[i] = one.first to before + after.drop(1)
        gone[j] = true
        link(i)
    }
    return open.filterIndexed { i, _ -> !gone[i] }
}

/** Leaves out the points that are less than [exactM] beside the line of the others (Douglas and Peucker). */
internal fun List<LatLon>.simple(exactM: Double = EXACT_M): List<LatLon> {
    if (size < 3) return this
    val chord = listOf(first(), last())
    val far = (1 until lastIndex).maxBy { chord.nearest(this[it]).distanceM }
    if (chord.nearest(this[far]).distanceM <= exactM) return chord
    return subList(0, far + 1).simple(exactM).dropLast(1) + subList(far, size).simple(exactM)
}
