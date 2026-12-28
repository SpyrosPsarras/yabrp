package yabrp.server.structures

import yabrp.shared.geo.LatLon
import java.util.PriorityQueue
import kotlin.math.pow
import kotlin.math.roundToInt

/** A car ferry with its course from port to port. It sails both ways. [name] can be empty. [estimated] when the map does not have the [seconds]. */
data class Ferry(val name: String, val line: List<LatLon>, val seconds: Int, val estimated: Boolean)

/** A piece of a ferry line as OpenStreetMap has it. */
class FerryWay(val name: String?, val seconds: Int?, val line: List<LatLon>)

private val allowed = setOf("yes", "designated", "permissive")

/** Many ferries say only which kind of road they are a part of, for example Bognes - Lødingen. */
private val roadClasses = setOf("trunk", "primary", "secondary", "tertiary", "unclassified")

/** How far the kept course may be from the one on the map. A ship is never that exact. */
private const val FERRY_EXACT_M = 30.0

/** Shorter ones are pieces in a harbour. */
private const val SHORTEST_FERRY_M = 100.0

/** A time that needs another speed is that of something else, for example of a round trip. Metres a second, 3 to 75 km/h. */
private val possibleSpeed = 0.8..21.0

fun takesCars(tags: Map<String, String>): Boolean = (tags["motorcar"] ?: tags["motor_vehicle"])?.let { it in allowed } ?: (tags["ferry"] in roadClasses)

/** The map has minutes, hours:minutes or hours:minutes:seconds. */
fun crossingSeconds(duration: String?): Int? {
    val parts = duration?.split(":")?.map { it.trim().toIntOrNull()?.takeIf { part -> part in 0..10_000 } ?: return null } ?: return null
    return when (parts.size) {
        1 -> parts[0] * 60
        2 -> parts[0] * 3600 + parts[1] * 60
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        else -> null
    }?.takeIf { it > 0 }
}

/** From the 205 given times around Norway of December 2026. Half of them are within 13% of it, and one in ten is more than 47% off. */
private fun usualSeconds(metres: Double) = (2.66 * metres.pow(0.72)).roundToInt()

private class Piece(val way: FerryWay, val line: List<LatLon>) {
    val metres = line.lengthM()
    fun back() = Piece(way, line.asReversed())
}

/**
 * One ferry for each two ports that are connected without a port between them. OpenStreetMap cuts lines on the water, where they part.
 * A port is where a line touches a road, so [roads] are the points that lines and roads share. An end without a road is a port too.
 */
fun ferries(ways: List<FerryWay>, roads: Set<LatLon>): List<Ferry> {
    val ends = ways.flatMap { listOf(it.line.first(), it.line.last()) }.toSet()
    val pieces = ways.flatMap { way ->
        val cuts = way.line.indices.filter { it == 0 || it == way.line.lastIndex || way.line[it] in roads || way.line[it] in ends }
        cuts.zipWithNext { from, to -> Piece(way, way.line.subList(from, to + 1)) }
    }
    val from = (pieces + pieces.map { it.back() }).groupBy { it.line.first() }
    val ports = from.keys.filter { it in roads || from.getValue(it).size == 1 }.toSet()
    val found = LinkedHashMap<Set<LatLon>, Ferry>()
    for (port in ports) for (course in courses(port, from, ports)) found.getOrPut(setOf(port, course.last().line.last())) { ferry(course) }
    return found.values.filter { it.line.lengthM() >= SHORTEST_FERRY_M }
}

/** The shortest course from [port] to each other port that it reaches without a port between them. */
private fun courses(port: LatLon, from: Map<LatLon, List<Piece>>, ports: Set<LatLon>): List<List<Piece>> {
    val found = mutableListOf<List<Piece>>()
    val done = hashSetOf(port)
    val open = PriorityQueue(compareBy<Pair<Double, List<Piece>>> { it.first })
    for (piece in from.getValue(port)) open += piece.metres to listOf(piece)
    while (true) {
        val (metres, course) = open.poll() ?: return found
        val here = course.last().line.last()
        if (!done.add(here)) continue
        if (here in ports) found += course else for (piece in from.getValue(here)) open += (metres + piece.metres) to (course + piece)
    }
}

private fun ferry(course: List<Piece>): Ferry {
    val metres = course.sumOf { it.metres }
    val byLength = course.groupBy { it.way }.mapValues { (_, pieces) -> pieces.sumOf { it.metres } }.entries.sortedByDescending { it.value }
    val (main, mainM) = byLength.first()
    // Only when the time is that of this course, and not of a piece or of a longer line.
    val given = main.seconds?.takeIf { mainM >= 0.9 * metres && mainM >= 0.9 * main.line.lengthM() && metres / it in possibleSpeed }
    val line = course.flatMap { it.line.dropLast(1) } + course.last().line.last()
    return Ferry(byLength.firstNotNullOfOrNull { it.key.name }.orEmpty(), line.simple(FERRY_EXACT_M), given ?: usualSeconds(metres), estimated = given == null)
}
