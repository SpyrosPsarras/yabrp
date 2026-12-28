package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.cuts
import yabrp.android.frame
import yabrp.android.scene
import yabrp.android.splitAt
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.Turn
import kotlin.math.pow

/** An invented place: the road leaves the main road, passes the charger behind a fence, leads around to it, and goes out the same way. */
fun inAndOut(): PlanResponse {
    // In km: north on the main road, then east past the charger, around, and back to it.
    val road = (0..38).map { it.toDouble() to 0.0 } + listOf(39.0 to 0.0, 39.0 to 0.3, 39.0 to 0.6, 39.3 to 0.6)
    val spur = listOf(39.3 to 0.4, 39.12 to 0.4)
    val line = road + spur + spur.first() + road.drop(39).reversed() + (40..80).map { it.toDouble() to 0.0 }
    // One degree to the east is half as long there, and at() counts for that.
    val points = line.map { (north, east) -> at(north, east) }
    val metres = points.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    fun turnAt(i: Int, text: String, type: String = "turn", modifier: String = "right") = Turn(metres[i], text, type, modifier)
    val stop = road.size + 1
    val base = roadPlan(chargerKm = 40, endKm = 80)
    val stops = base.plan.stops.mapIndexed { i, it -> if (i == 0) it else (if (i == 1) points[stop] else points.last()).let { place -> it.copy(lat = place.lat, lon = place.lon, distanceM = if (i == 1) metres[stop] else metres.last() - metres[stop]) } }
    val turns = listOf(
        turnAt(39, "Take the exit on the right toward Hamlet", "off ramp", "slight right"), turnAt(41, "Turn left", modifier = "left"), turnAt(42, "Turn left", modifier = "left"), turnAt(43, "Turn left", modifier = "left"),
        turnAt(stop, "Arrive at Charger A", "arrive"), turnAt(stop, "Drive", "depart"), turnAt(stop + 1, "Turn right"), turnAt(line.size - 41, "Turn right onto E 6"), turnAt(line.lastIndex, "Arrive at End", "arrive"),
    )
    return base.copy(plan = base.plan.copy(stops = stops, polyline = encodePolyline(points), turns = turns))
}

class InAndOutTest {
    private val plan = inAndOut().plan
    private val line = decodePolyline(plan.polyline)
    private val cut = cuts(line, plan.stops)[1]
    private val at = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    private fun place(metres: Double): LatLon {
        val i = at.indexOfLast { it <= metres }.coerceIn(0, line.lastIndex - 1)
        val part = (metres - at[i]) / (at[i + 1] - at[i]).coerceAtLeast(0.1)
        return LatLon(line[i].lat + (line[i + 1].lat - line[i].lat) * part, line[i].lon + (line[i + 1].lon - line[i].lon) * part)
    }

    /** Drives the line and gives what the card and the voice say, by the metres to the stop. */
    private fun drive(from: Double, to: Double, stop: Int? = 1): List<Triple<Int, NextTurn, String?>> {
        val guide = TurnGuide(plan)
        return generateSequence(from) { it + 20 }.takeWhile { it <= to }.mapIndexed { i, metres -> guide.at(place(metres), 1_000.0 + i, stop).let { (next, words) -> Triple((cut - metres).toInt(), next, words) } }.toList()
    }

    @Test
    fun `the road is cut where the charger is, and not where it passes it the first time`() {
        assertTrue(distanceM(place(cut), LatLon(plan.stops[1].lat, plan.stops[1].lon)) < 5)
        // The first time it goes by at 120 m, on the other side of the fence.
        assertTrue(at.indices.any { at[it] < cut - 500 && distanceM(line[it], place(cut)) < 250 })
    }

    @Test
    fun `the voice says early that a charging stop comes, and the turns say where they lead`() {
        val said = drive(cut - 3_000, cut).mapNotNull { (left, _, words) -> words?.let { left to it } }
        val soon = said.first { "Charging stop" in it.second }
        assertTrue("$soon", soon.first in 950..1_060 && "Charging stop in one kilometre: Net" in soon.second)
        assertEquals("once", 1, said.count { "Charging stop" in it.second })
        assertTrue("$said", said.any { "Turn left toward the charger Net" == it.second })
        assertTrue("$said", said.any { it.second.startsWith("Turn left. The charger Net is ") && it.second.endsWith(" metres after it") })
    }

    @Test
    fun `the card has only what stands on a sign`() {
        val near = drive(cut - 1_500, cut).mapNotNull { it.second.turn }.distinctBy { it.lineM }
        assertTrue("$near", near.none { sign(it).orEmpty().contains("Net") || sign(it).orEmpty().contains("charger") })
        assertEquals("an old server only has the sentence", "Hamlet", sign(Turn(0.0, "Take the exit on the right toward Hamlet", "off ramp")))
        assertEquals("E 6", sign(Turn(0.0, "Turn right onto E 6", "turn")))
        assertEquals("the number is on the shield already", null, sign(Turn(0.0, "Turn right onto E 6", "turn", road = "E 6")))
        assertEquals("Storgata", sign(Turn(0.0, "x", "turn", street = "Storgata")))
    }

    @Test
    fun `no turn of the next part comes before the stop, and all of them after it`() {
        val before = drive(cut - 800, cut)
        assertTrue(before.all { it.second.turn != null })
        assertFalse(before.any { "Turn right" in it.second.turn!!.text || "Turn right" in it.third.orEmpty() })
        assertEquals("arrive", before.last().second.turn!!.type)
        val after = drive(cut + 40, cut + 700, stop = null)
        assertTrue(after.any { "Turn right" in it.second.turn!!.text })
    }

    @Test
    fun `during a drive only the way to the next stop is bright, and what comes after is under it`() {
        val drive = LiveDrive(kotlinx.coroutines.CoroutineScope(yabrp.android.MainThread()), { yabrp.android.YabrpClient("http://127.0.0.1:1", "") }, { null }, {})
        drive.start(PlanResponse("p", plan), demo = true)
        for (i in 0..3) place(cut - 900 + i * 25).let { drive.add(yabrp.shared.api.LiveSample(2_000.0 + i, 50.0, speed = 60.0, lat = it.lat, lon = it.lon)) }
        val scene = driveScene(drive.state.value)
        assertTrue(distanceM(scene.road.last().let { LatLon(it.first, it.second) }, place(cut)) < 5)
        assertTrue(distanceM(scene.later.first().let { LatLon(it.first, it.second) }, place(cut)) < 5)
        assertTrue(scene.parts.isEmpty())
        val goal = drive.state.value.goal()!!
        assertTrue(goal.where(), goal.metres < 1_000)
        assertTrue(scene.pins.first().big)
        assertEquals("Charge here", scene.pins.first().text)
        assertNotNull(scene.goal)
        // "Go on": the next part begins.
        drive.goOn(2)
        assertNotNull("only the stop that is on the screen", drive.state.value.goal())
        drive.goOn(1)
        assertNull(drive.state.value.status!!.chargeStop)
        val next = driveScene(drive.state.value)
        assertNull(drive.state.value.goal())
        assertTrue(next.later.isEmpty())
        assertTrue(distanceM(next.road.last().let { LatLon(it.first, it.second) }, line.last()) < 5)
    }

    @Test
    fun `before a drive neighbouring parts are apart`() {
        val parts = scene(plan).parts
        assertEquals(2, parts.size)
        assertTrue(distanceM(parts[0].last().let { LatLon(it.first, it.second) }, place(cut)) < 5)
        assertEquals("one part needs no colours", 0, scene(plan.copy(stops = listOf(plan.stops.first(), plan.stops.last().copy(distanceM = at.last())))).parts.size)
    }

    @Test
    fun `the map shows the car, the road to the charger and the charger, wherever it is`() {
        val car = at(39.0)
        for (bearing in listOf(0.0, 45.0, 180.0, 270.0)) for (places in listOf(listOf(at(39.9)), listOf(at(38.2)), listOf(at(39.0, 0.5), at(39.4, 0.9), at(39.4, 0.1)), listOf(at(39.05)))) {
            val frame = frame(car, places, bearing, 390.0, 420.0)
            val metresPerDp = Math.cos(Math.toRadians(car.lat)) * 40_075_017 / (512 * 2.0.pow(frame.zoom))
            for (place in places + car) {
                val (east, north) = yabrp.shared.geo.eastM(frame.middle, place) to yabrp.shared.geo.northM(frame.middle, place)
                val turn = Math.toRadians(bearing)
                val right = (east * Math.cos(turn) - north * Math.sin(turn)) / metresPerDp
                val up = (north * Math.cos(turn) + east * Math.sin(turn)) / metresPerDp
                assertTrue("$bearing $places: $right $up", right in -125.0..125.0 && up in -170.0..125.0)
                if (place == car) assertEquals(right to -up, frame.rightDp to frame.downDp, 1.0)
            }
        }
        assertTrue("closer when it is near", frame(car, listOf(at(39.1)), 0.0, 390.0, 500.0).zoom > frame(car, listOf(at(39.9)), 0.0, 390.0, 500.0).zoom + 1)
    }

    private fun assertEquals(a: Pair<Double, Double>, b: Pair<Double, Double>, off: Double) { assertEquals(a.first, b.first, off); assertEquals(a.second, b.second, off) }

    @Test
    fun `the road ahead is split for the map, also when there is none`() {
        assertEquals(emptyList<Any>() to emptyList<Any>(), emptyList<Pair<Double, Double>>().splitAt(3_000.0))
        val road = List(10) { at(it.toDouble()).let { place -> place.lat to place.lon } }
        assertEquals(listOf(road[0]) to emptyList<Any>(), road.take(1).splitAt(3_000.0))
        assertEquals("a short road is near as a whole", road.take(3) to emptyList<Any>(), road.take(3).splitAt(3_000.0))
        val (first, rest) = road.splitAt(3_500.0)
        assertEquals(road.take(5) to road.drop(4), first to rest)
    }

    @Test
    fun `the name of a charger is there once, and the longer one`() {
        fun name(name: String, network: String?) = chargerName(plan.stops[1].copy(name = name, charger = plan.stops[1].charger!!.copy(network = network)))
        assertEquals(listOf("McDonald's Eidsvoll", "Recharge", "Kiwi Brumunddal", "Circle K E6"), listOf(name("Recharge McDonald's Eidsvoll, Norway", "Recharge"), name("Recharge", "Recharge"), name("Kiwi Brumunddal", "Mer"), name("Circle K E6", null)))
        assertEquals("6 × 300 kW", plugsAndPower(plan.stops[1].charger!!.copy(plugs = 6, powerKw = 300.0)))
    }

    @Test
    fun `where it is, in words`() {
        fun goal(metres: Double, deg: Double?) = Goal(plan.stops[1], 1, metres, deg).where()
        assertEquals(listOf("240 m ahead", "240 m to the right", "40 m behind you", "1 km ahead to the left", "100 m"), listOf(goal(238.0, 2.0), goal(238.0, 95.0), goal(41.0, 180.0), goal(990.0, 315.0), goal(100.0, null)))
    }
}
