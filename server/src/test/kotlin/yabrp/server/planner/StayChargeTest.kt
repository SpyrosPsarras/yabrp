package yabrp.server.planner

import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.ChargePoint
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.StayCharge
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Charging during a stay, at a charger a short walk from a stop of the user. The car is [testCar] with 40 kW: 1 km is 0.5%,
 * 1% takes 36 seconds at a fast charger and 144 at AC. A walk of 350 m takes 5.7 minutes each way.
 */
class StayChargeTest {
    private val car = testCar.copy(dcKw = 40.0, chargeCurve = listOf(ChargePoint(0.0, 40.0), ChargePoint(100.0, 40.0)))
    private val wishes = testLimits.copy(maxChargePercent = 100.0)
    private val origin = stop(0.0, "Start")

    // The car arrives with 65%. The rest needs 80% and 15% at the end.
    private val mall = stop(50.0, "Mall").copy(stayMinutes = 65.0)
    private val end = stop(210.0, "End")
    private val mallCcs = charger("MallCCS", 50.0, 135.0, eastKm = 0.35)

    // Arrival with 25%, a charge to 55% takes 18 minutes and the overhead 5.
    private val road = charger("Road", 130.0, 150.0)

    private fun ac(name: String, eastKm: Double, count: Int = 8) =
        Charger("test:$name", name, at(50.0, eastKm), null, listOf(Connector(Plug.TYPE2, 11.0, count)), "test", "Test data", null)

    private fun trip(vararg chargers: Charger, place: Stop = mall, to: Stop = end, start: Double = 90.0, preferences: Preferences = wishes) =
        plan(origin, place, to, start = start, chargers = FakeChargers(*chargers), preferences = preferences, vehicle = car).also(::assertSafe)

    /** Every arrival keeps its minimum, also the one at a charger near a stop. */
    private fun assertSafe(plan: Plan) {
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        plan.stops.drop(1).forEach {
            assertTrue(it.validStep && it.arrivalPercent!! >= it.minimumPercent!! - 1e-6, "${it.name} ${it.arrivalPercent}")
        }
    }

    private fun walkMinutes(metres: Double) = 2 * metres * 1.3 / 80

    @Test
    fun `a long stay with a fast charger near it replaces a later charge stop`() {
        val without = trip(road)
        assertEquals(listOf("Start", "Mall", "Road", "End"), without.names)

        val with = trip(road, mallCcs)
        assertEquals(listOf("Start", "Mall", "End"), with.names)
        val stop = with.stops[1]
        assertEquals(StopKind.STOP, stop.kind)
        assertEquals(mallCcs.id, stop.charger!!.id)
        assertEquals(350, stop.walkM)
        assertEquals(65.0, stop.stayMinutes!!, 1e-6)
        assertEquals(mallCcs.position.lat, stop.lat, 1e-9)
        assertEquals(mallCcs.position.lon, stop.lon, 1e-9)
        // The car stands for the stay and the walk both ways, and charges as long as that lasts.
        assertEquals(65 + walkMinutes(350.0), stop.chargeMinutes + stop.waitMinutes, 1e-6)
        assertEquals(100.0, stop.departurePercent!!, 1e-6)
        assertEquals(0.0, with.totals!!.chargeMinutes - stop.chargeMinutes, 1e-6)
        // The stop at Road and its overhead are gone, the walk is not.
        val saved = without.stops[2].chargeMinutes + 5 - walkMinutes(350.0)
        assertEquals(saved, without.totals!!.totalMinutes - with.totals!!.totalMinutes, 0.2)
        assertEquals(listOf(mallCcs.id), stop.chargersNear.map { it.charger.id })
        // An alternative charges at the same place or not at all.
        with.alternatives.forEach { assertTrue(it.stops[1].charger?.id in setOf(null, mallCcs.id)) }
    }

    @Test
    fun `AC near the stop is enough when little energy is needed, and the shorter walk wins`() {
        val chargers = arrayOf(ac("MallAC", 0.27), charger("MallFar", 50.0, 150.0, eastKm = 0.6).let { it.copy(connectors = it.connectors.map { c -> c.copy(count = 4) }) })
        val plan = trip(*chargers, to = stop(170.0, "End"))
        val stop = plan.stops[1]
        assertEquals(listOf("Start", "Mall", "End"), plan.names)
        assertEquals(VehiclePlug.TYPE2, stop.charger!!.plug)
        assertEquals(270, stop.walkM)
        assertEquals(listOf("MallAC", "MallFar"), stop.chargersNear.map { it.charger.name })
    }

    @Test
    fun `the charger near a stop is the first that gets there in time, then a short walk, more plugs and a slow one`() {
        val station = Charger("test:Both", "Both", at(50.0, 0.3), null, listOf(Connector(Plug.CCS2, 135.0, 2), Connector(Plug.TYPE2, 22.0, 2)), "test", "Test data", null)
        val chargers = listOf(ac("Small", 0.32, count = 2), station, ac("Many", 0.35), charger("Far", 50.0, 150.0, eastKm = 0.55))
        val place = at(50.0)
        val stay = car.stayCharging(place, null, chargers, wishes) { _, metres -> Detour(metres * DETOUR_FACTOR, metres * DETOUR_FACTOR / DETOUR_MS, metres * 0.1) }!!
        // Within 100 m the walk is the same, so the 8 plugs come first, then the slower ones.
        assertEquals(listOf("Many" to VehiclePlug.TYPE2, "Small" to VehiclePlug.TYPE2, "Both" to VehiclePlug.TYPE2, "Both" to VehiclePlug.CCS2, "Far" to VehiclePlug.CCS2),
            stay.shown.map { it.plugged.charger.name to it.plugged.plug })
        val node = Node(StopKind.STOP, "Mall", place, 0, staySeconds = 65 * 60.0, stay = stay)
        val levels = (5..100 step 5).map { it.toDouble() }
        val options = stay.options(node, 40.0, 0.0, 65 * 60.0, 10.0, levels).associate { it.level to it.twin.during!!.plugged }
        // AC at 10 kW adds about 31% in the stay and the walk, the fast plug of the station all that is left.
        assertEquals("Many", options.getValue(65.0).charger.name)
        assertEquals(VehiclePlug.CCS2, options.getValue(100.0).plug)
        assertEquals("Both", options.getValue(100.0).charger.name)
        // At the minimum the car cannot drive on to a charger. A short stay has no time, a full battery no room.
        assertTrue(stay.options(node, 10.0, 0.0, 65 * 60.0, 10.0, levels).isEmpty())
        assertTrue(stay.options(node, 40.0, 0.0, 19 * 60.0, 10.0, levels).isEmpty())
        assertTrue(stay.options(node, 100.0, 0.0, 65 * 60.0, 10.0, levels).isEmpty())
    }

    @Test
    fun `a short stay, a charger too far and one without a known power change nothing`() {
        fun plain(plan: Plan) {
            assertEquals(listOf("Start", "Mall", "Road", "End"), plan.names)
            assertNull(plan.stops[1].charger)
            assertNull(plan.stops[1].walkM)
        }
        val short = trip(road, mallCcs, place = mall.copy(stayMinutes = 10.0))
        plain(short)
        // The stop shows that it could charge with a longer stay.
        assertEquals(listOf(mallCcs.id), short.stops[1].chargersNear.map { it.charger.id })

        val far = trip(road, charger("Far", 50.0, 135.0, eastKm = 0.7))
        plain(far)
        assertTrue(far.stops[1].chargersNear.isEmpty())

        plain(trip(road, mallCcs.copy(connectors = listOf(Connector(Plug.CCS2, ASSUMED_KW, 2, powerKnown = false)))))
    }

    @Test
    fun `excluded and filtered chargers are never used near a stop`() {
        fun plain(preferences: Preferences, charger: Charger = mallCcs) {
            // Some filters leave out Road too, so the plan need not be valid.
            val plan = plan(origin, mall, end, chargers = FakeChargers(road, charger), preferences = preferences, vehicle = car)
            assertEquals(null, plan.stops[1].charger, "$preferences")
            assertTrue(plan.stops[1].chargersNear.isEmpty())
        }
        plain(wishes.copy(excludedChargers = setOf(mallCcs.id)))
        plain(wishes.copy(plugs = setOf(VehiclePlug.TYPE2)))
        plain(wishes.copy(minPlugs = 3))
        plain(wishes.copy(minChargerKw = 150.0))
        plain(wishes.copy(avoidedNetworks = setOf("mallnet")), mallCcs.copy(network = "MallNet"))
    }

    @Test
    fun `no means no, and a charger the user chose is used`() {
        val no = trip(road, mallCcs, place = mall.copy(chargeNear = ChargeNear()))
        assertEquals(listOf("Start", "Mall", "Road", "End"), no.names)
        assertNull(no.stops[1].charger)
        assertEquals(listOf(mallCcs.id), no.stops[1].chargersNear.map { it.charger.id })

        // Nothing is needed on this short trip, and the user still wants to charge at the slow one.
        val slow = ac("MallAC", 0.27)
        val chosen = trip(mallCcs, slow, place = mall.copy(chargeNear = ChargeNear(slow.id)), to = stop(100.0, "End"))
        assertEquals(slow.id, chosen.stops[1].charger!!.id)
        assertTrue(chosen.stops[1].chargeMinutes > 0)
        val automatic = trip(mallCcs, slow, to = stop(100.0, "End"))
        assertNull(automatic.stops[1].charger)
    }

    @Test
    fun `a battery that needs nothing or is full stays at a plain stop`() {
        val short = trip(mallCcs, to = stop(120.0, "End"))
        assertNull(short.stops[1].charger)
        assertEquals(65.0, short.stops[1].waitMinutes, 1e-6)

        // Above the maximum charge already, so the car charges at Road.
        val near = charger("Near", 10.0, 135.0, eastKm = 0.35)
        val full = trip(road, near, place = stop(10.0, "Mall").copy(stayMinutes = 65.0), to = stop(185.0, "End"), start = 95.0, preferences = testLimits)
        assertEquals(listOf("Start", "Mall", "Road", "End"), full.names)
        assertNull(full.stops[1].charger)
    }

    @Test
    fun `two stays in one trip both charge`() {
        val first = stop(50.0, "First").copy(stayMinutes = 65.0)
        val second = stop(200.0, "Second").copy(stayMinutes = 60.0)
        val chargers = FakeChargers(charger("A", 50.0, 135.0, eastKm = 0.3), charger("B", 200.0, 135.0, eastKm = -0.3))
        val plan = plan(origin, first, second, stop(360.0, "End"), chargers = chargers, preferences = wishes, vehicle = car).also(::assertSafe)
        assertEquals(listOf("Start", "First", "Second", "End"), plan.names)
        assertEquals(listOf("test:A", "test:B"), plan.stops.subList(1, 3).map { it.charger!!.id })
        assertEquals(listOf(300, 300), plan.stops.subList(1, 3).map { it.walkM })
    }

    @Test
    fun `always charges as full as the stay allows, also when the trip needs nothing`() {
        val slow = ac("MallAC", 0.27)
        val short = stop(100.0, "End")
        assertNull(trip(slow, to = short).stops[1].charger)
        for (plan in listOf(trip(slow, place = mall.copy(stayCharge = StayCharge.ALWAYS), to = short), trip(slow, to = short, preferences = wishes.copy(stayCharge = StayCharge.ALWAYS)))) {
            assertEquals(slow.id, plan.stops[1].charger!!.id)
            // 65 minutes and the walk at 144 seconds for 1%.
            assertEquals(65 + (65 + walkMinutes(270.0)) * 60 / 144, plan.stops[1].departurePercent!!, 1.1)
            assertEquals(65.0, plan.stops[1].stayMinutes!!, 1e-6)
        }
        val full = trip(slow, place = mall.copy(stayCharge = StayCharge.ALWAYS, stayMinutes = 600.0), to = short)
        assertEquals(100.0, full.stops[1].departurePercent!!, 1e-6)
    }

    @Test
    fun `always without a stay makes the charge the stay`() {
        val always = stop(50.0, "Mall").copy(stayCharge = StayCharge.ALWAYS)
        // The slow one is nearer, but the driver waits for this charge.
        val plan = trip(ac("MallAC", 0.27), mallCcs, place = always, to = stop(100.0, "End"))
        val stop = plan.stops[1]
        assertEquals(mallCcs.id, stop.charger!!.id)
        assertEquals(20.0, stop.chargeMinutes, 3.5)
        assertEquals(stop.chargeMinutes + stop.waitMinutes, stop.stayMinutes!!, 1e-6)
        // When the rest needs more, it charges more there and not at another stop.
        val long = trip(road, mallCcs, place = always)
        assertEquals(listOf("Start", "Mall", "End"), long.names)
        // Nothing near, nothing changes.
        assertNull(trip(road, place = always).stops[1].charger)
        assertNull(trip(road, place = always).stops[1].stayMinutes)
    }

    @Test
    fun `the stop says more than the setting, and a chosen charger more than both`() {
        val never = wishes.copy(stayCharge = StayCharge.NEVER)
        assertNull(trip(road, mallCcs, preferences = never).stops[1].charger)
        assertEquals(mallCcs.id, trip(road, mallCcs, preferences = never, place = mall.copy(stayCharge = StayCharge.HELPS)).stops[1].charger!!.id)
        assertEquals(mallCcs.id, trip(road, mallCcs, preferences = never, place = mall.copy(chargeNear = ChargeNear(mallCcs.id))).stops[1].charger!!.id)
        val always = wishes.copy(stayCharge = StayCharge.ALWAYS)
        assertNull(trip(road, mallCcs, preferences = always, place = mall.copy(stayCharge = StayCharge.NEVER)).stops[1].charger)
        // What older apps and saved trips say.
        assertNull(trip(road, mallCcs, preferences = always, place = mall.copy(chargeNear = ChargeNear())).stops[1].charger)
    }

    @Test
    fun `the limit of the stop counts during a stay, also above the one of the road`() {
        val eighty = wishes.copy(maxChargePercent = 80.0)
        val night = mall.copy(stayMinutes = 600.0)
        // The rest of 165 km needs 83% and 15% at the end.
        val far = stop(215.0, "End")
        val limited = trip(road, ac("MallAC", 0.05), place = night, to = far, preferences = eighty)
        assertEquals(80.0, limited.stops[1].departurePercent!!, 1e-6)
        assertEquals(listOf("Start", "Mall", "Road", "End"), limited.names)
        val free = trip(road, ac("MallAC", 0.05), place = night.copy(chargeToPercent = 100.0), to = far, preferences = eighty)
        assertEquals(100.0, free.stops[1].departurePercent!!, 1e-6)
        assertEquals(listOf("Start", "Mall", "End"), free.names)
        val less = trip(road, ac("MallAC", 0.05), place = night.copy(chargeToPercent = 70.0), to = far)
        assertEquals(70.0, less.stops[1].departurePercent!!, 1e-6)
    }

    @Test
    fun `the limit of the stop reaches always and a chosen charger too, and a short stay goes as far as it can`() {
        val eighty = wishes.copy(maxChargePercent = 80.0)
        val slow = ac("MallAC", 0.05)
        val ways = listOf<(Stop) -> Stop>({ it.copy(stayCharge = StayCharge.ALWAYS) }, { it.copy(chargeNear = ChargeNear(slow.id)) })
        for (way in ways) for (most in listOf(90.0, 100.0)) {
            fun leaves(minutes: Double) = trip(slow, mallCcs, place = way(mall.copy(stayMinutes = minutes, chargeToPercent = most)), to = stop(100.0, "End"), preferences = eighty).stops[1].also { assertEquals(slow.id, it.charger!!.id) }.departurePercent!!
            assertEquals(most, leaves(600.0), 1e-6)
            // 30 minutes at 144 seconds for 1%, from 65%.
            assertEquals(65 + 30 * 60 / 144.0, leaves(30.0), 1.1)
        }
    }

    @Test
    fun `a stop says when a higher limit there saves a charge stop`() {
        val eighty = wishes.copy(maxChargePercent = 80.0)
        val night = mall.copy(stayMinutes = 600.0)
        val slow = ac("MallAC", 0.05)
        // A hint keeps some battery in reserve, because nobody has checked its roads yet.
        val far = stop(205.0, "End")
        val hint = trip(road, slow, place = night, to = far, preferences = eighty).stops[1].stayHint!!
        assertEquals(100.0, hint.chargeToPercent)
        assertEquals(1, hint.stops)
        assertNull(hint.stayMinutes)
        // The lower limit when it is enough.
        assertEquals(90.0, trip(road, slow, place = night, to = stop(185.0, "End"), preferences = eighty).stops[1].stayHint!!.chargeToPercent)
        // He chose the limit himself, or there is nothing to save.
        assertNull(trip(road, slow, place = night.copy(chargeToPercent = 80.0), to = far, preferences = eighty).stops[1].stayHint)
        assertNull(trip(road, slow, place = night, to = far).stops[1].stayHint)
    }

    @Test
    fun `a stop without a stay says when a charge there saves the next charge stop`() {
        val lunch = stop(50.0, "Mall")
        val plan = trip(road, mallCcs, place = lunch)
        assertEquals(listOf("Start", "Mall", "Road", "End"), plan.names)
        val hint = plan.stops[1].stayHint!!
        assertEquals(1, hint.stops)
        val done = trip(road, mallCcs, place = lunch.copy(stayCharge = StayCharge.ALWAYS))
        assertEquals(listOf("Start", "Mall", "End"), done.names)
        assertEquals(done.stops[1].stayMinutes!!, hint.stayMinutes!!, 2.0)
        assertEquals(plan.totals!!.totalMinutes - done.totals!!.totalMinutes, hint.minutes, 3.0)
        assertNull(trip(road, mallCcs, place = lunch.copy(stayCharge = StayCharge.NEVER)).stops[1].stayHint)
        assertNull(trip(road, place = lunch).stops[1].stayHint)
    }

    /** The driver taps it, so it must be true. The ways to the chargers are longer than the guess here, for each one differently. */
    @Test
    fun `a hint keeps its word`() {
        val random = Random(11)
        var hints = 0
        var kept = 0
        val routes = FakeRoutes(traffic = 1.05) { _, a, b -> abs(a.km - b.km) + (1.5 + 0.2 * sin((a.km + b.km) * 7)) * (abs(a.eastKm) + abs(b.eastKm)) }
        repeat(150) { round ->
            val km = random.nextDouble(250.0, 800.0)
            val at = random.nextDouble(40.0, km - 40)
            val chargers = Array(random.nextInt(8, 30)) { charger("C$it", random.nextDouble(km), listOf(50.0, 150.0).random(random), eastKm = random.nextDouble(-2.0, 2.0)) } +
                Array(random.nextInt(1, 4)) { i -> charger("N$i", at, listOf(50.0, 150.0).random(random), eastKm = random.nextDouble(0.05, 0.55)) }
            val place = stop(at, "Place").copy(stayMinutes = listOf(null, 600.0).random(random))
            fun go(place: Stop) = plan(origin, place, stop(km, "End"), start = 90.0, chargers = FakeChargers(*chargers), routes = routes, preferences = wishes.copy(maxChargePercent = 80.0), vehicle = car)
            val before = go(place)
            if (before.status != PlanStatus.OK) return@repeat
            val hint = before.stops.single { it.name == "Place" }.stayHint ?: return@repeat
            hints++
            val after = go(if (hint.stayMinutes == null) place.copy(chargeToPercent = hint.chargeToPercent) else place.copy(stayCharge = StayCharge.ALWAYS))
            assertSafe(after)
            fun onRoad(plan: Plan) = plan.stops.count { it.kind == StopKind.CHARGER }
            val text = "round $round $hint: ${before.names} ${before.totals!!.totalMinutes} and ${after.names} ${after.totals!!.totalMinutes}"
            if (onRoad(after) < onRoad(before)) kept++
            assertTrue(after.totals!!.totalMinutes < before.totals!!.totalMinutes + 3, text)
        }
        assertTrue(hints > 20 && kept >= hints * 0.94, "$kept of $hints")
    }

    /** The promise to the driver: the time at a stop is his anyway, so charging there never costs him any. */
    @Test
    fun `charging during a stay never makes a plan slower, and never means more charging on the road`() {
        val random = Random(7)
        var helped = 0
        repeat(150) { round ->
            val km = random.nextDouble(200.0, 700.0)
            val at = random.nextDouble(30.0, km - 30)
            val chargers = Array(random.nextInt(4, 25)) { charger("C$it", random.nextDouble(km), listOf(50.0, 150.0).random(random), eastKm = random.nextDouble(-2.0, 2.0)) } +
                Array(random.nextInt(1, 4)) { i -> if (random.nextBoolean()) charger("N$i", at, 50.0, eastKm = random.nextDouble(0.1, 0.55)) else ac("N$i", random.nextDouble(0.1, 0.55)).copy(position = at(at, random.nextDouble(0.1, 0.55))) }
            val place = stop(at, "Place").copy(stayMinutes = listOf(25.0, 60.0, 180.0, 600.0).random(random))
            val limits = wishes.copy(maxChargePercent = listOf(80.0, 100.0).random(random))
            fun go(how: StayCharge) = plan(origin, place.copy(stayCharge = how), stop(km, "End"), start = 90.0, chargers = FakeChargers(*chargers), preferences = limits, vehicle = car)
            val never = go(StayCharge.NEVER)
            if (never.status != PlanStatus.OK) return@repeat
            val helps = go(StayCharge.HELPS)
            assertSafe(helps)
            val text = "round $round: ${never.names} ${never.totals!!.totalMinutes} and ${helps.names} ${helps.totals!!.totalMinutes}"
            assertTrue(helps.totals!!.totalMinutes <= never.totals!!.totalMinutes + 0.5, text)
            val near = helps.stops.single { it.name == "Place" }
            if (near.charger == null) return@repeat
            helped++
            fun onRoad(plan: Plan) = plan.stops.filter { it.kind == StopKind.CHARGER }.sumOf { it.chargeMinutes }
            assertTrue(onRoad(helps) < onRoad(never), text)
        }
        assertTrue(helped > 40, "$helped")
    }
}
