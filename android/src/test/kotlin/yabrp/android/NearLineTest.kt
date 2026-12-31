package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.Spot
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import java.io.File
import java.lang.management.ManagementFactory

/**
 * What the line from the arrow costs the main thread at each step of the arrow: the bytes that the JVM allocates and the points that go to
 * MapLibre, before and after. On the road of the standard drive (docs/measuring.md), 30 frames a second, a new scene each 500 m as on a drive.
 */
class NearLineTest {
    private val road: List<Pair<Double, Double>> = File("src/debug/assets/standard-drive.csv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        .map { it.split(",") }.map { it[1].toDouble() to it[2].toDouble() }.zipWithNext().filter { (a, b) -> a != b }.map { it.first }

    private class Cost(val updates: Int, val bytes: Long, val points: Long, val nanos: Long)

    /** The arrow along the road from [startS] for [seconds] at [kmh]. [step] does one drawing and gives the points it sent. */
    private fun drive(startS: Int, seconds: Int, kmh: Double, step: (near: List<Pair<Double, Double>>, at: LatLon, newScene: Boolean) -> Pair<Int, List<Pair<Double, Double>>>): Cost {
        val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val thread = Thread.currentThread().id
        val metres = road.zipWithNext { a, b -> distanceM(LatLon(a.first, a.second), LatLon(b.first, b.second)) }.runningFold(0.0, Double::plus)
        var s = metres[startS]
        var near = emptyList<Pair<Double, Double>>()
        var sceneAt = -1_000.0
        var drawnAt = -1_000L
        var drawnFrom: LatLon? = null
        var updates = 0
        var bytes = 0L
        var points = 0L
        var nanos = 0L
        for (frame in 0 until seconds * 30) {
            s += kmh / 3.6 / 30
            val i = metres.indexOfFirst { it > s }.coerceAtLeast(1)
            val part = (s - metres[i - 1]) / (metres[i] - metres[i - 1])
            val at = LatLon(road[i - 1].first + (road[i].first - road[i - 1].first) * part, road[i - 1].second + (road[i].second - road[i - 1].second) * part)
            val newScene = s - sceneAt >= 500
            if (newScene) {
                sceneAt = s
                near = road.subList(i - 1, road.size).splitAt(3_000.0).first
            }
            val now = frame * 1000L / 30
            if (!nearAgain(now - drawnAt, drawnFrom, at) && !newScene) continue
            drawnAt = now
            drawnFrom = at
            val before = bean.getThreadAllocatedBytes(thread)
            val started = System.nanoTime()
            val (sent, rest) = step(near, at, newScene)
            nanos += System.nanoTime() - started
            bytes += bean.getThreadAllocatedBytes(thread) - before
            near = rest
            points += sent
            updates++
        }
        return Cost(updates, bytes, points, nanos)
    }

    /** As LibreMap.drawNear was in version 9: the whole line from the arrow at each step. */
    private fun before(near: List<Pair<Double, Double>>, at: LatLon, newScene: Boolean): Pair<Int, List<Pair<Double, Double>>> {
        val line = near.oldUnder(at, at)
        oldLines(listOf(line))
        return line.size to (near.oldFrom(at, anywhere = false) ?: near)
    }

    private val cut = NearCut()

    private fun after(near: List<Pair<Double, Double>>, at: LatLon, newScene: Boolean): Pair<Int, List<Pair<Double, Double>>> {
        if (newScene) cut.reset()
        val line = near.under(at, at)
        val (head, ahead) = cut.step(line)
        ahead?.let { lines(listOf(it)) }
        lines(listOf(head))
        return head.size + (ahead?.size ?: 0) to (near.from(at, anywhere = false) ?: near)
    }

    @Test
    fun `the line from the arrow costs a fraction of before, and is the same line`() {
        val text = StringBuilder("| Stretch | Version | Drawings | Bytes allocated a drawing | Points to MapLibre a drawing | µs a drawing (JVM) |\n|---|---|---|---|---|---|\n")
        for ((name, stretch) in listOf("city, 50 km/h" to Triple(120, 300, 50.0), "E6, 110 km/h" to Triple(2521, 300, 110.0))) {
            val (start, seconds, kmh) = stretch
            // Once to warm the JIT up, then counted.
            drive(start, seconds, kmh, ::before)
            drive(start, seconds, kmh, ::after)
            val old = drive(start, seconds, kmh, ::before)
            val new = drive(start, seconds, kmh, ::after)
            for ((version, c) in listOf("before" to old, "after" to new)) {
                text.append("| $name | $version | ${c.updates} | ${c.bytes / c.updates} | ${c.points / c.updates} | ${c.nanos / c.updates / 1000} |\n")
            }
            assertEquals(old.updates, new.updates)
            assertTrue("$name: ${new.bytes / new.updates} bytes a drawing", new.bytes / new.updates < 20_000)
            assertTrue("$name: ${new.points / new.updates} points a drawing", new.points * 4 < old.points)
        }
        File("build").mkdirs()
        File("build/near-line.md").writeText(text.toString())
        println(text)
    }

    @Test
    fun `the head and the rest together are the whole line, from the arrow on`() {
        val cut = NearCut()
        var ahead: List<Pair<Double, Double>>? = null
        drive(120, 300, 50.0) { near, at, newScene ->
            if (newScene) cut.reset()
            val line = near.under(at, at)
            val (head, rest) = cut.step(line)
            rest?.let { ahead = it.toList() }
            assertEquals(line.first(), head.first())
            assertEquals(line, head.dropLast(1) + ahead!!)
            0 to (near.from(at, anywhere = false) ?: near)
        }
    }

    @Test
    fun `the shorter search finds the same place on the road`() {
        val near = road.subList(200, road.size).splitAt(3_000.0).first
        for (i in 200 until 330) for (side in listOf(0.0, 0.0001, -0.0003)) {
            val at = LatLon(road[i].first + side, road[i].second)
            assertEquals(near.oldFrom(at), near.from(at))
            assertEquals(near.oldFrom(at, anywhere = false), near.from(at, anywhere = false))
        }
    }
}

private fun oldLines(lines: List<List<Pair<Double, Double>>>) = FeatureCollection.fromFeatures(lines.filter { it.size > 1 }.map { Feature.fromGeometry(LineString.fromLngLats(it.map { p -> Point.fromLngLat(p.second, p.first) })) })

/** List.from of version 9, which measured the whole road each time. */
private fun List<Pair<Double, Double>>.oldFrom(car: LatLon, anywhere: Boolean = true): List<Pair<Double, Double>>? {
    val line = map { LatLon(it.first, it.second) }
    val at = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    fun first(within: Double) = (0 until line.lastIndex).takeWhile { at[it] <= within }.map { i -> line.nearest(car, i, i + 1).let { Spot(i, it.part, it.distanceM) } }
        .filter { it.distanceM < 30 }.minByOrNull { it.distanceM + 0.25 * (at[it.index] + it.part * (at[it.index + 1] - at[it.index])) }
    val spot = first(60.0) ?: first(300.0) ?: line.nearest(car).takeIf { anywhere && it.distanceM < 80 } ?: return null
    val (a, b) = line[spot.index] to line[minOf(spot.index + 1, line.lastIndex)]
    return listOf(a.lat + (b.lat - a.lat) * spot.part to a.lon + (b.lon - a.lon) * spot.part) + drop(spot.index + 1)
}

private fun List<Pair<Double, Double>>.oldUnder(drawn: LatLon, newest: LatLon): List<Pair<Double, Double>> {
    val on = oldFrom(drawn, false)
    if (on != null && on.first() != first() && distanceM(drawn, LatLon(on.first().first, on.first().second)) in 0.5..15.0) return listOf(drawn.lat to drawn.lon) + on
    val rest = on ?: this
    return if (rest.first() == first() && distanceM(drawn, newest) > 1 && distanceM(drawn, LatLon(first().first, first().second)) < 60.0) listOf(drawn.lat to drawn.lon) + rest else rest
}
