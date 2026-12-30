package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.cuts
import yabrp.android.frame
import yabrp.android.from
import yabrp.android.scene
import yabrp.android.splitAt
import yabrp.android.under
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.Turn
import kotlin.math.pow

/** An invented place: the road leaves the main road, passes the charger behind a fence, leads around to it, and goes out the same way, or [through] to the main road. */
fun inAndOut(through: Boolean = false): PlanResponse {
    // In km: north on the main road, then east past the charger, around, and back to it.
    val road = (0..38).map { it.toDouble() to 0.0 } + listOf(39.0 to 0.0, 39.0 to 0.3, 39.0 to 0.6, 39.3 to 0.6)
    val spur = listOf(39.3 to 0.4, 39.12 to 0.4)
    val out = if (through) listOf(39.12 to 0.2, 39.3 to 0.0) else listOf(spur.first()) + road.drop(39).reversed()
    val line = road + spur + out + (40..80).map { it.toDouble() to 0.0 }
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
    private val cut = cuts(line, plan.stops, plan.turns)[1]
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
        assertEquals("in the car too", listOf("Bear right", "Turn right", "E 6"), listOf(Turn(0.0, "Bear right toward the charger Net", "turn"), Turn(0.0, "Turn right. The charger Net is 100 metres after it", "turn"), Turn(0.0, "x", "turn", road = "E 6")).map { yabrp.android.cue(it) })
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
    fun `while the car glides to its new place, the line stays whole and starts under it`() {
        // Around a car park, in metres to the north and to the east of the newest place.
        fun spot(north: Int, east: Int) = at(north / 1000.0, east / 1000.0)
        val road = listOf(spot(0, 0), spot(2, 12), spot(1, 19), spot(-12, 33), spot(-36, 20), spot(-48, 40)).map { it.lat to it.lon }
        val late = spot(-47, -24)
        assertTrue("the last corner is nearer than the start of the line", distanceM(late, spot(-36, 20)) < distanceM(late, spot(0, 0)))
        assertEquals(listOf(late.lat to late.lon) + road, road.under(late, spot(0, 0)))
        assertEquals("there it is the road itself", road, road.under(spot(0, 0), spot(0, 0)))
        assertEquals("beside the road no line leads to the car", road, road.under(spot(-20, 0), spot(-20, 0)))
        // At 100x the arrow is some hundred metres further than the last position, and nothing of the line may stay behind it.
        val long = List(30) { at(it * 0.1).let { place -> place.lat to place.lon } }
        val arrow = at(0.55)
        assertEquals("as on a real drive", long, long.under(arrow, at(0.0)))
        val cut = long.under(arrow, at(0.0), anywhere = true)
        assertEquals(arrow.lat, cut.first().first, 1e-6)
        assertEquals("the rest of the road", long.drop(6), cut.drop(1))
        assertEquals("no line across the map from an old place", road, road.under(spot(-150, -90), spot(0, 0)))
        assertEquals("further on it is shorter", road.size - 1, road.under(spot(2, 14), spot(2, 14)).size)
    }

    @Test
    fun `without a new scene the line still follows the car, far along the road and around corners`() {
        // 400 m north, 200 m east, 200 m north.
        val road = listOf(at(0.0), at(0.1), at(0.2), at(0.3), at(0.4), at(0.4, 0.1), at(0.4, 0.2), at(0.5, 0.2), at(0.6, 0.2)).map { it.lat to it.lon }
        var near = road
        for (metres in 0..760 step 10) {
            val km = metres / 1000.0
            val car = if (km < 0.4) at(km) else if (km < 0.6) at(0.4, km - 0.4) else at(km - 0.2, 0.2)
            val line = near.under(car, at(9.0)) // It always glides.
            assertTrue("$metres: starts at ${line.first()}", distanceM(line.first().let { LatLon(it.first, it.second) }, car) < 2)
            val length = line.zipWithNext { a, b -> distanceM(LatLon(a.first, a.second), LatLon(b.first, b.second)) }.sum()
            assertEquals("$metres: no way back", 800.0 - metres, length, 8.0)
            near = near.from(car, anywhere = false) ?: near
        }
    }

    /** The demo gives an exact position each second. The map does the same as here: a new scene when its key changes, and between two of them a shorter line. */
    private fun holes(plan: yabrp.shared.plan.Plan, kind: DemoKind): List<String> {
        val live = LiveDrive(kotlinx.coroutines.CoroutineScope(yabrp.android.MainThread()), { yabrp.android.YabrpClient("http://127.0.0.1:1", "") }, { null }, {})
        live.start(PlanResponse("p", plan), demo = true)
        val demo = DemoDrive(plan, kind, 2_000.0)
        val stop = plan.stops[1].let { LatLon(it.lat, it.lon) }
        var key: List<Any?>? = null
        var near = emptyList<Pair<Double, Double>>()
        var stood = false
        var after = 0
        val holes = mutableListOf<String>()
        while (after < 180) {
            val state = live.state.value
            val away = state.position?.let { distanceM(it, stop) } ?: 1e6
            val sample = demo.next(if (away > 3_000 && !stood || state.atCharger) 5.0 else 1.0) ?: break
            live.add(sample)
            val now = live.state.value
            if (now.sceneKey() != key) {
                key = now.sceneKey()
                near = driveScene(now).road.splitAt(3_000.0).first
            }
            if (now.atCharger || plan.stops[1].charger == null && away < 100) stood = true
            if (now.atCharger || (now.speedKmh ?: 0.0) < 5) continue
            if (stood) after++
            val car = LatLon(sample.lat!!, sample.lon!!)
            val line = near.takeIf { it.size > 1 }?.under(car, car).orEmpty()
            val metres = line.zipWithNext { a, b -> distanceM(LatLon(a.first, a.second), LatLon(b.first, b.second)) }.sum()
            val gap = line.firstOrNull()?.let { distanceM(LatLon(it.first, it.second), car) }
            if (gap == null || gap > 5 || metres < 1 && stood) holes += "${if (stood) "$after s after the stop" else "before"}: gap $gap, line $metres m, next ${now.ahead.firstOrNull()?.index}, passed ${now.passed}, open ${now.status?.chargeStop}"
            near = near.takeIf { it.size > 1 }?.from(car, anywhere = false) ?: near
        }
        assertTrue("the car was there and drove on", stood && after > 100)
        return holes
    }

    /** One more place of the user, [metres] after the charger. */
    private fun yabrp.shared.plan.Plan.withPlace(metres: Double): yabrp.shared.plan.Plan {
        val line = decodePolyline(polyline)
        val here = cuts(line, stops, turns)[1] + metres
        val along = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
        val i = along.indexOfLast { it <= here }
        val part = (here - along[i]) / (along[i + 1] - along[i])
        val place = stops[1].copy(kind = yabrp.shared.plan.StopKind.STOP, name = "Place", lat = line[i].lat + (line[i + 1].lat - line[i].lat) * part, lon = line[i].lon + (line[i + 1].lon - line[i].lon) * part, distanceM = metres, driveMinutes = 0.1, arrivalPercent = 80.0, departurePercent = 80.0, chargeMinutes = 0.0, charger = null)
        val at = turns.indexOfFirst { it.type == "depart" } + 1
        return copy(stops = listOf(stops[0], stops[1], place, stops[2].copy(distanceM = stops[2].distanceM - metres)), turns = turns.take(at) + Turn(here, "Arrive at Place", "arrive") + Turn(here, "Drive", "depart") + turns.drop(at))
    }

    @Test
    fun `the line starts at the car also after a place without a charge`() {
        val plain = inAndOut(through = true).plan.run { copy(stops = stops.mapIndexed { i, it -> if (i == 1) it.copy(kind = yabrp.shared.plan.StopKind.STOP, name = "Shop", chargeMinutes = 0.0, charger = null) else it }) }
        val found = holes(plain, DemoKind.NORMAL).map { "shop, $it" } + holes(inAndOut(through = true).plan.withPlace(45.0), DemoKind.NORMAL).map { "place after the charger, $it" }
        assertTrue("${found.size} holes:\n" + found.joinToString("\n"), found.isEmpty())
    }

    @Test
    fun `the line starts at the car in each second, before a charge and after it`() {
        fun charge(plan: yabrp.shared.plan.Plan, minutes: Double) = plan.copy(stops = plan.stops.mapIndexed { i, it -> if (i == 1) it.copy(chargeMinutes = minutes) else it })
        val found = listOf(false, true).flatMap { through -> listOf(30.0, 1.0).flatMap { minutes -> DemoKind.entries.flatMap { kind ->
            holes(charge(inAndOut(through).plan, minutes), kind).map { "${if (through) "through" else "back"}, $minutes min, $kind, $it" }
        } } }
        assertTrue("${found.size} holes:\n" + found.joinToString("\n"), found.isEmpty())
    }

    @Test
    fun `during a drive there is only the way to the next stop, and then the next one`() {
        val drive = LiveDrive(kotlinx.coroutines.CoroutineScope(yabrp.android.MainThread()), { yabrp.android.YabrpClient("http://127.0.0.1:1", "") }, { null }, {})
        drive.start(PlanResponse("p", plan), demo = true)
        for (i in 0..3) place(cut - 900 + i * 25).let { drive.add(yabrp.shared.api.LiveSample(2_000.0 + i, 50.0, speed = 60.0, lat = it.lat, lon = it.lon)) }
        val scene = driveScene(drive.state.value)
        assertTrue(distanceM(scene.road.last().let { LatLon(it.first, it.second) }, place(cut)) < 5)
        assertTrue("a ring where the road ends", distanceM(scene.end!!.let { LatLon(it.first, it.second) }, place(cut)) < 5)
        assertTrue("it ends at the charger, so there is nothing to walk", scene.walk.isEmpty())
        assertTrue(scene.parts.isEmpty())
        val goal = drive.state.value.goal()!!
        assertTrue(goal.where(), goal.metres < 1_000)
        assertTrue(scene.pins.first().big)
        assertEquals("no minutes and no words on the map", listOf(""), scene.pins.map { it.text })
        assertNotNull(scene.goal)
        // "Go on": the next part begins.
        drive.goOn(2)
        assertNotNull("only the stop that is on the screen", drive.state.value.goal())
        drive.goOn(1)
        assertNull(drive.state.value.status!!.chargeStop)
        val next = driveScene(drive.state.value)
        assertNull(drive.state.value.goal())
        assertTrue(distanceM(next.road.last().let { LatLon(it.first, it.second) }, line.last()) < 5)
    }

    @Test
    fun `the way out may pass the charger again, and the cut stays at the arrival`() {
        // Out of the charger, around a block, and past it again on the other side of the road.
        val points = listOf(at(0.0), at(5.0), at(5.0, 0.2), at(5.1, 0.2), at(5.1, 0.0), at(5.0, 0.0), at(4.9, 0.0), at(20.0, 0.1))
        val metres = points.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
        val base = roadPlan(chargerKm = 5, endKm = 20).plan
        val stops = base.stops.mapIndexed { i, it -> if (i == 1) it.copy(lat = at(5.0).lat, lon = at(5.0, 0.01).lon, distanceM = metres[1]) else if (i == 2) it.copy(distanceM = metres.last() - metres[1]) else it }
        val turns = listOf(Turn(metres[1], "Arrive at A", "arrive"), Turn(metres.last(), "Arrive at End", "arrive"))
        assertEquals(metres[1], cuts(points, stops, turns)[1], 1.0)
        assertEquals("also from an old server without turns", metres[1], cuts(points, stops, emptyList())[1], 60.0)
    }

    @Test
    fun `a charger beside the road has a dotted way to it`() {
        val beside = plan.copy(stops = plan.stops.mapIndexed { i, it -> if (i == 1) it.copy(lon = it.lon + 0.0015) else it })
        val drive = LiveDrive(kotlinx.coroutines.CoroutineScope(yabrp.android.MainThread()), { yabrp.android.YabrpClient("http://127.0.0.1:1", "") }, { null }, {})
        drive.start(PlanResponse("p", beside), demo = true)
        for (i in 0..3) place(cut - 900 + i * 25).let { drive.add(yabrp.shared.api.LiveSample(2_000.0 + i, 50.0, speed = 60.0, lat = it.lat, lon = it.lon)) }
        val scene = driveScene(drive.state.value)
        assertEquals(scene.end, scene.walk.first())
        assertEquals(scene.pins.single().let { it.lat to it.lon }, scene.walk.last())
    }

    /** The case of the second real charge stop: the charger in 280 m, and a ramp of the next part in 430 m. */
    @Test
    fun `the ramp behind the charger is not on the card, not in the voice and not a second turn`() {
        val points = (0..40).map { at(it * 0.1) }
        val metres = points.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
        val stopM = metres[20]
        val stops = roadPlan(chargerKm = 2, endKm = 4).plan.stops.mapIndexed { i, it -> if (i == 0) it else points[i * 20].let { place -> it.copy(lat = place.lat, lon = place.lon, distanceM = 2_000.0) } }
        val lanes = listOf(yabrp.shared.plan.TurnLane(listOf("straight"), false), yabrp.shared.plan.TurnLane(listOf("slight right"), true))
        val ramp = Turn(stopM + 150, "Take the ramp on the right", "on ramp", "slight right", lanes = lanes)
        val plan = roadPlan().plan.copy(stops = stops, polyline = encodePolyline(points), turns = listOf(Turn(stopM, "Arrive at Charger A", "arrive"), Turn(stopM, "Drive", "depart"), ramp, Turn(metres.last(), "Arrive at End", "arrive")))
        val guide = TurnGuide(plan)
        for (left in 1_000 downTo 0 step 20) {
            val (next, words) = guide.at(at((2_000.0 - left) / 1_000), 5_000.0 - left, stop = 1)
            assertEquals("$left", "arrive", next.turn!!.type)
            assertEquals(left.toDouble(), next.metres, 25.0)
            assertTrue(next.turn.lanes.isEmpty() && next.then?.type.let { it == null || it == "arrive" })
            assertFalse("ramp" in words.orEmpty())
        }
        val state = roadPlan().let { DriveState(it.copy(plan = plan)) }
        val near = guide.at(at(1.72), 9_000.0, stop = 1).first
        assertTrue(ongoingText(state, null, near).first, "ramp" !in ongoingText(state, null, near).first && ongoingText(state, null, near).first.startsWith("2"))
        assertEquals("Charger A", "Charger A", plan.stops[1].name)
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
    fun `the line starts at the car, also where the road goes over itself`() {
        fun pair(place: LatLon) = place.lat to place.lon
        // 200 m into a dead end, back, and on.
        val road = listOf(at(0.0), at(0.1), at(0.2), at(0.1), at(0.0), at(0.0, 1.0)).map(::pair)
        assertEquals("on the way in", 6, road.from(at(0.05))!!.size)
        val turned = road.from(at(0.05))!!.from(at(0.1))!!.from(at(0.15))!!.from(at(0.2))!!
        assertTrue("on the way back", turned.from(at(0.15))!!.size <= 5)
        assertEquals("after a gap", 2, road.from(at(0.0, 0.7))!!.size)
        assertEquals(null, road.from(at(0.0, 2.0)))
        // A car park: 40 m east, 15 m north, and 40 m back west. In the bend the car is as near to the way back as to its own.
        val lot = listOf(at(0.0), at(0.0, 0.04), at(0.015, 0.04), at(0.015, 0.0), at(0.5, 0.0)).map(::pair)
        for (metres in 0..30 step 2) assertEquals("$metres", 5, lot.from(at(0.008, metres / 1000.0))!!.size)
    }

    @Test
    fun `the name of a charger is there once, and the longer one`() {
        fun name(name: String, network: String?) = chargerName(plan.stops[1].copy(name = name, charger = plan.stops[1].charger!!.copy(network = network)))
        assertEquals(listOf("McDonald's Eidsvoll", "Recharge", "Kiwi Brumunddal", "Circle K E6"), listOf(name("Recharge McDonald's Eidsvoll, Norway", "Recharge"), name("Recharge", "Recharge"), name("Kiwi Brumunddal", "Mer"), name("Circle K E6", null)))
        assertEquals("the driver looks for the sign of the network", "Ionity Dal", name("Ionity Dal", "Ionity"))
        assertEquals("6 × 300 kW", plugsAndPower(plan.stops[1].charger!!.copy(plugs = 6, powerKw = 300.0)))
    }

    @Test
    fun `where it is, in words`() {
        fun goal(metres: Double, deg: Double?) = Goal(plan.stops[1], 1, metres, deg).where()
        assertEquals(listOf("240 m ahead", "240 m to the right", "40 m behind you", "1 km ahead to the left", "100 m"), listOf(goal(238.0, 2.0), goal(238.0, 95.0), goal(41.0, 180.0), goal(990.0, 315.0), goal(100.0, null)))
    }
}
