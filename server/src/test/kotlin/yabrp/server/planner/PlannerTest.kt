package yabrp.server.planner

import kotlinx.serialization.json.Json
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.Plan
import yabrp.server.vehicles.catalogue
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The numbers to expect come from [testCar]: 1 km is 0.5%, 100 m of climb is 1%, 1% at 40 kW is 36 seconds. */
class PlannerTest {
    private val start = stop(0.0, "Start")
    private val end = stop(240.0, "End")

    // 240 km needs 120%, so every single stop has to add 45%. That takes A 27 min, C 21.6 min and B 10.8 min.
    private val a = charger("A", km = 120.0, kw = 40.0)
    private val b = charger("B", km = 150.0, kw = 100.0)
    private val c = charger("C", km = 130.0, kw = 50.0)

    @Test
    fun `a short trip needs no charger`() {
        val plan = plan(start, stop(100.0, "End"), chargers = FakeChargers(a, b, c))

        assertEquals(PlanStatus.OK, plan.status)
        assertEquals(listOf("Start", "End"), plan.names)
        assertEquals(40.0, plan.stops.last().arrivalPercent!!, 1e-6)
        assertEquals(100 / 110.0 * 60, plan.totals!!.totalMinutes, 1e-6)
    }

    @Test
    fun `the search finds the fastest of three chargers and keeps the others in order`() {
        val plan = plan(start, end, chargers = FakeChargers(a, b, c))

        assertEquals(PlanStatus.OK, plan.status)
        assertEquals(listOf("Start", "B", "End"), plan.names)
        val stop = plan.stops[1]
        assertEquals(StopKind.CHARGER, stop.kind)
        assertEquals(150 / 110.0 * 60, stop.driveMinutes, 1e-6)
        assertEquals(150_000.0, stop.distanceM, 1e-3)
        assertEquals(15.0, stop.arrivalPercent!!, 1e-6)
        assertEquals(60.0, stop.departurePercent!!, 1e-6)
        assertEquals(10.8, stop.chargeMinutes, 1e-6)
        assertEquals(15.0, plan.stops.last().arrivalPercent!!, 1e-6)
        assertEquals(240 / 110.0 * 60 + 10.8 + 5, plan.totals!!.totalMinutes, 1e-6)
        assertEquals(listOf(listOf("Start", "C", "End"), listOf("Start", "A", "End")), plan.alternatives.map { it.stops.map { s -> s.name } })
        assertEquals(listOf("Test data"), plan.sources)
        assertFalse(plan.estimated)
        assertContains(Json.encodeToString(Plan.serializer(), plan), """"status":"ok"""")
    }

    @Test
    fun `the battery along the line falls to each stop and rises at the charger`() {
        val battery = plan(start, end, chargers = FakeChargers(b)).battery

        assertEquals(90.0, battery.first().percent, 1e-6)
        assertEquals(listOf(15.0, 60.0), battery.filter { abs(it.distanceM - 150_000) < 1 }.map { it.percent }.distinct().map { Math.round(it * 1e6) / 1e6 })
        assertEquals(240_000.0, battery.last().distanceM, 1e-3)
        assertEquals(15.0, battery.last().percent, 1e-6)
        battery.filter { it.distanceM < 149_000 }.forEach { assertEquals(90 - it.distanceM / 2000, it.percent, 1e-6) }
    }

    @Test
    fun `the charge stop setting trades time for fewer stops`() {
        // One stop at A takes 27 min. Two at 400 kW take 2.7 min together, and one of them alone does not reach.
        val chargers = FakeChargers(a, charger("X", 60.0, 400.0), charger("Y", 180.0, 400.0))
        fun names(setting: ChargeStops) = plan(start, end, chargers = chargers, preferences = testLimits.copy(chargeStops = setting)).names

        assertEquals(listOf("Start", "X", "Y", "End"), names(ChargeStops.OPTIMAL))
        assertEquals(listOf("Start", "X", "Y", "End"), names(ChargeStops.FEWER))
        assertEquals(listOf("Start", "A", "End"), names(ChargeStops.FEWEST))
    }

    @Test
    fun `filters and networks decide which chargers count`() {
        fun first(chargers: FakeChargers, preferences: Preferences = testLimits) = plan(start, end, chargers = chargers, preferences = preferences).names[1]

        assertEquals("A", first(FakeChargers(a, charger("Wrong plug", 150.0, 100.0, plug = Plug.CHADEMO))))
        assertEquals("C", first(FakeChargers(a, c), testLimits.copy(minChargerKw = 45.0)))
        // Near equal, so the network decides.
        val near = charger("D", 140.0, 90.0, network = "Net")
        assertEquals("B", first(FakeChargers(b, near)))
        assertEquals("D", first(FakeChargers(b, near), testLimits.copy(preferredNetworks = setOf("net"))))
        assertEquals("D", first(FakeChargers(charger("B", 150.0, 100.0, network = "Bad"), near), testLimits.copy(avoidedNetworks = setOf("Bad"))))
    }

    /** B at 100 kW is best, and D is almost as good. */
    private fun chosen(now: yabrp.shared.plan.PlugsNow?, departure: java.time.Instant? = null): yabrp.shared.plan.PlanStop {
        val live = b.copy(connectors = b.connectors.map { it.copy(now = now) })
        return plan(start, end, chargers = FakeChargers(live, charger("D", 140.0, 90.0)), departure = departure).stops[1]
    }

    private fun plugs(free: Int, broken: Int = 0, minutesOld: Long = 2) = yabrp.shared.plan.PlugsNow(free, 2, broken, System.currentTimeMillis() - minutesOld * 60_000)

    @Test
    fun `a charger without a free plug loses against one that is almost as good, but only while that is news`() {
        assertEquals("B", chosen(null).name)
        // The car is there in 82 minutes. Who charges now is gone by then, but a broken charger stays broken.
        assertEquals("B", chosen(plugs(free = 0)).name)
        assertEquals("D", chosen(plugs(free = 0, broken = 2)).name)
        assertEquals("B", chosen(plugs(free = 0, broken = 2, minutesOld = 20)).name)
        assertEquals("B", chosen(plugs(free = 0, broken = 2), departure = java.time.Instant.now().plusSeconds(86_400)).name)
        assertEquals(1, chosen(plugs(free = 1)).charger!!.now!!.free)
    }

    @Test
    fun `soon after the start a full charger counts as a wait`() {
        // Both are 25 km away, and the car needs one of them now.
        val near = charger("Near", 25.0, 100.0)
        fun first(free: Int) = plan(
            start, stop(120.0, "End"), start = 40.0,
            chargers = FakeChargers(near.copy(connectors = near.connectors.map { it.copy(now = plugs(free)) }), charger("Next", 28.0, 90.0)),
        ).names[1]
        assertEquals("Near", first(free = 1))
        assertEquals("Next", first(free = 0))
    }

    @Test
    fun `alternatives are ranked by the user's preferences, not by minutes alone`() {
        // 330 km needs one stop at km 120 and one at km 230, and 90 points in all: 35 to 50 at the first, the rest at the second.
        val chargers = FakeChargers(
            charger("X", 120.0, 100.0), charger("X avoided", 120.0, 150.0, network = "Bad"),
            charger("Y", 230.0, 100.0), charger("Y slow", 230.0, 80.0),
        )
        val plan = plan(start, stop(330.0, "End"), chargers = chargers, preferences = testLimits.copy(avoidedNetworks = setOf("Bad")))

        assertEquals(listOf("X", "Y"), plan.names.drop(1).dropLast(1))
        // Y slow: 50 x 14.4 s + 40 x 18 s = 24 min. X avoided: 35 x 9.6 s + 55 x 14.4 s = 18.8 min, but it counts as 24.4.
        assertEquals(
            listOf(listOf("X", "Y slow"), listOf("X avoided", "Y"), listOf("X avoided", "Y slow")),
            plan.alternatives.map { it.stops.map { s -> s.name }.drop(1).dropLast(1) },
        )
        assertEquals(24.0, plan.alternatives[0].totals.chargeMinutes, 1e-6)
        assertEquals(18.8, plan.alternatives[1].totals.chargeMinutes, 1e-6)
    }

    @Test
    fun `every user stop is visited in the user's order, on a road that turns back`() {
        // North 60 km to the first stop, then back south past the origin.
        val chargers = FakeChargers(charger("Twice passed", 120.0, 100.0))
        val plan = plan(stop(100.0, "Start"), stop(160.0, "North"), stop(80.0, "South"), stop(0.0, "End"), chargers = chargers)

        assertEquals(PlanStatus.OK, plan.status)
        assertEquals(listOf("Start", "North", "Twice passed", "South", "End"), plan.names)
        assertEquals(listOf(null, 60.0, 40.0), plan.stops.take(3).map { it.arrivalPercent?.let { p -> Math.round(p * 1e6) / 1e6 } })
        assertEquals(60.0, plan.stops[1].departurePercent!!, 1e-6)
    }

    @Test
    fun `a stop that costs a charge is not skipped`() {
        // Start to end alone is 20 km. The stop makes it 220 km.
        val plan = plan(start, stop(120.0, "Far"), stop(20.0, "End"), chargers = FakeChargers(b, a))

        assertEquals(PlanStatus.OK, plan.status)
        assertTrue(plan.names.filter { it != "A" } == listOf("Start", "Far", "End"), "${plan.names}")
    }

    @Test
    fun `a stop to charge at charges, any other stop does not`() {
        fun middle(chargeHere: Boolean) =
            plan(start, stop(120.0, "Lunch", chargeHere), stop(140.0, "End"), chargers = FakeChargers(a)).stops[1]

        val lunch = middle(chargeHere = false)
        assertEquals(lunch.arrivalPercent, lunch.departurePercent)
        assertEquals(0.0, lunch.chargeMinutes)

        val charging = middle(chargeHere = true)
        assertEquals(StopKind.STOP, charging.kind)
        assertEquals("test:A", assertNotNull(charging.charger).id)
        assertEquals(30.0, charging.arrivalPercent!!, 1e-6)
        assertEquals(35.0, charging.departurePercent!!, 1e-6)
        assertEquals(3.0, charging.chargeMinutes, 1e-6)
    }

    @Test
    fun `a stop to charge at needs a charger the car can use`() {
        val plan = plan(start, stop(100.0, "Lunch", chargeHere = true), end, chargers = FakeChargers(a))

        assertEquals(PlanStatus.NOTFOUND, plan.status)
        assertContains(plan.reason!!, "Lunch")
    }

    @Test
    fun `a climb that empties the battery fails the leg although the descent restores it`() {
        // At the top, km 20, the battery is 36 - 10 - climb. At the end it is 36 - 20 = 16 again.
        fun over(heightM: Double) = plan(
            start, stop(40.0, "End"), start = 36.0,
            elevations = FakeElevations { heightM * (1 - abs(it.km - 20) / 20) },
            preferences = testLimits.copy(minArrivalChargerPercent = 11.0),
        )

        assertEquals(PlanStatus.OK, over(1200.0).status)

        val plan = over(1560.0)
        assertEquals(PlanStatus.INVALID, plan.status)
        assertEquals(16.0, plan.stops.last().arrivalPercent!!, 1e-6)
        assertFalse(plan.stops.last().validStep)
        assertEquals(10.4, plan.battery.minOf { it.percent }, 0.2)
        assertNotNull(plan.reason)
    }

    @Test
    fun `energy above 100 percent is lost`() {
        // 12 km down 900 m gives 9 - 6 points, but there is room for 2. Then 10 flat km.
        val plan = plan(start, stop(22.0, "End"), start = 98.0, elevations = FakeElevations { maxOf(0.0, 900 * (1 - it.km / 12)) })

        assertEquals(95.0, plan.stops.last().arrivalPercent!!, 1e-6)
        assertEquals(100.0, plan.battery.maxOf { it.percent }, 1e-9)
    }

    @Test
    fun `a start below the minimum finds nothing and asks no source`() {
        val routes = FakeRoutes()
        val plan = plan(start, end, start = 4.0, routes = routes)

        assertEquals(PlanStatus.NOTFOUND, plan.status)
        assertEquals("Start battery 4% is below your minimum 10%", plan.reason)
        assertEquals(0, routes.calls.size)
    }

    @Test
    fun `no charger in range shows the best try and names the gap`() {
        val far = stop(400.0, "End")
        val routes = FakeRoutes()
        val plan = plan(start, far, chargers = FakeChargers(b), routes = routes)

        assertEquals(PlanStatus.INVALID, plan.status)
        assertEquals("No charger within range between km 150 and 400", plan.reason)
        assertEquals(listOf("Start" to true, "B" to true, "End" to false), plan.stops.map { it.name to it.validStep })
        assertTrue(plan.estimated)
        assertTrue(plan.polyline.isNotEmpty())
        assertEquals(0.0, plan.battery.minOf { it.percent })
        assertEquals(1, routes.calls.size)

        assertEquals("No charger within range between km 0 and 400", plan(start, far).reason)
    }

    @Test
    fun `a plan that breaks does not end with a stop that saves nothing`() {
        // The socket is a bit nearer to the destination, but the road is as long as before.
        val fast = charger("Fast", 150.0, 200.0)
        val slow = charger("Slow", 157.0, 4.0, plug = Plug.TYPE2)

        val plan = plan(start, stop(400.0, "End"), chargers = FakeChargers(fast, slow))

        assertEquals(PlanStatus.INVALID, plan.status)
        assertEquals(listOf("Start", "Fast", "End"), plan.names)
    }

    @Test
    fun `a slow socket counts only when there is no other way`() {
        val slow = charger("Slow", 150.0, 11.0, plug = Plug.TYPE2)
        // A socket on the road would save this detour of 14 km for a charge of 2%.
        val end = stop(154.0, "End")
        val fast = charger("Fast", 150.0, 50.0, eastKm = 4.9)

        assertEquals(listOf("Start", "Fast", "End"), plan(start, end, chargers = FakeChargers(slow, fast)).names)
        assertEquals(listOf("Start", "Slow", "End"), plan(start, end, chargers = FakeChargers(slow)).names)
        assertEquals(listOf("Start", "Slow", "End"), plan(start, end, chargers = FakeChargers(slow, fast), vehicle = testCar.copy(plugs = setOf(VehiclePlug.TYPE2))).names)
    }

    @Test
    fun `the advice for a gap is tried first`() {
        fun reason(km: Double, start: Double, preferences: Preferences = Preferences()) =
            plan(this.start, stop(km, "End"), start = start, chargers = FakeChargers(b), preferences = preferences).reason!!

        // 150 km to B take 75%, so a start with 80% misses it by 5%.
        assertEquals(
            "No charger within range between km 0 and 150. It works with a full battery at the start, a minimum arrival of 5% or a top speed of 80 km/h",
            reason(240.0, start = 80.0),
        )
        assertEquals(
            "No charger within range between km 0 and 240. It works with every charger power, plug and size",
            reason(240.0, start = 90.0, preferences = Preferences(minChargerKw = 300.0, maxSpeedKmh = 100.0)),
        )
        assertEquals("No charger within range between km 150 and 900", reason(900.0, start = 90.0))
    }

    @Test
    fun `a country without charger data is named and gets no advice`() {
        val chargers = object : ChargerSource {
            override suspend fun near(line: List<LatLon>, distanceM: Double) = listOf(b)
            override suspend fun missing(line: List<LatLon>) = "No data for the north yet".takeIf { line.any { it.km > 200 } }
        }

        val broken = plan(start, stop(400.0, "End"), chargers = chargers)
        assertEquals(PlanStatus.INVALID, broken.status)
        assertEquals("No data for the north yet", broken.reason)

        // It works anyway, but another plan could be better.
        val fine = plan(start, end, chargers = chargers)
        assertEquals(PlanStatus.OK, fine.status)
        assertEquals("No data for the north yet", fine.note)
        assertNull(plan(start, stop(190.0, "End"), chargers = chargers).note)
    }

    @Test
    fun `a failing verify raises the charge before it drops the charger`() {
        // The real road from B is 10 km longer.
        val routes = FakeRoutes { call, from, to -> abs(to.km - from.km) + if (call > 0 && abs(from.km - 150) < 0.1) 10 else 0 }
        val plan = plan(start, end, chargers = FakeChargers(b, charger("C", 130.0, 60.0)), routes = routes)

        assertEquals(PlanStatus.OK, plan.status)
        assertEquals(listOf("Start", "B", "End"), plan.names)
        assertEquals(65.0, plan.stops[1].departurePercent!!, 1e-6)
        assertEquals(15.0, plan.stops[2].arrivalPercent!!, 1e-6)
        assertEquals(250_000.0, plan.totals!!.distanceM, 1e-3)
        assertEquals(3, routes.calls.size)
    }

    @Test
    fun `what looks faster than a checked plan is checked too`() {
        // B is best on estimates. Its real road is 10 km longer, so C next door wins.
        val routes = FakeRoutes { call, from, to -> abs(to.km - from.km) + if (call > 0 && abs(from.km - 150) < 0.1) 10 else 0 }
        val plan = plan(start, end, chargers = FakeChargers(b, charger("C", 130.0, 95.0)), routes = routes)

        assertEquals(listOf("Start", "C", "End"), plan.names)
        assertEquals(4, routes.calls.size)
        assertTrue(plan.alternatives.all { it.totals.totalMinutes >= plan.totals!!.totalMinutes })
    }

    @Test
    fun `a charger is dropped when no charge makes its leg pass`() {
        val routes = FakeRoutes { call, from, to -> abs(to.km - from.km) + if (call > 0 && abs(from.km - 150) < 0.1) 50 else 0 }
        val plan = plan(start, end, chargers = FakeChargers(b, c), routes = routes)

        assertEquals(PlanStatus.OK, plan.status)
        assertEquals(listOf("Start", "C", "End"), plan.names)
        assertEquals(3, routes.calls.size)
    }

    @Test
    fun `a plan that fails after the last verify is invalid, with the real numbers`() {
        // The road from B grows by 20 km with every call: 110, 130, 150 km.
        val routes = FakeRoutes { call, from, to -> abs(to.km - from.km) + if (abs(from.km - 150) < 0.1) 20 * call else 0 }
        val plan = plan(start, end, chargers = FakeChargers(b), routes = routes)

        assertEquals(PlanStatus.INVALID, plan.status)
        assertEquals(4, routes.calls.size)
        assertEquals(listOf(true, true, false), plan.stops.map { it.validStep })
        assertEquals(80.0, plan.stops[1].departurePercent!!, 1e-6)
        assertEquals(5.0, plan.stops[2].arrivalPercent!!, 1e-6)
        assertFalse(plan.estimated)
        assertContains(plan.reason!!, "between km 150 and 300")
    }

    @Test
    fun `a failing verify with no way out is invalid`() {
        val routes = FakeRoutes { call, from, to -> abs(to.km - from.km) + if (call > 0 && abs(from.km - 150) < 0.1) 50 else 0 }
        val plan = plan(start, end, chargers = FakeChargers(b), routes = routes)

        assertEquals(PlanStatus.INVALID, plan.status)
        assertEquals(2, routes.calls.size)
        assertFalse(plan.stops.last().validStep)
    }

    @Test
    fun `an arrival more than 3 points under its estimate is verified again`() {
        fun calls(extraKm: Int): Int {
            val routes = FakeRoutes { call, from, to -> abs(to.km - from.km) + if (call > 0) extraKm else 0 }
            val plan = plan(start, stop(100.0, "End"), routes = routes)
            assertEquals(PlanStatus.OK, plan.status)
            assertEquals(40 - extraKm / 2.0, plan.stops.last().arrivalPercent!!, 1e-6)
            return routes.calls.size
        }
        assertEquals(2, calls(extraKm = 5))
        assertEquals(3, calls(extraKm = 7))
    }

    @Test
    fun `verify splits more than 25 waypoints into calls that join up`() {
        val stops = List(27) { stop(it * 240.0 / 26, "S$it") }
        val routes = FakeRoutes()
        val plan = plan(*stops.toTypedArray(), chargers = FakeChargers(b), routes = routes)

        assertEquals(PlanStatus.OK, plan.status)
        assertEquals(stops.map { it.label }, plan.names - "B")
        val (_, first, second) = routes.calls
        assertEquals(listOf(27, 2), listOf(first.size, second.size))
        assertEquals(first.last(), second.first())
        assertEquals(plan.stops.map { LatLon(it.lat, it.lon) }, first + second.drop(1))
        assertEquals(3, routes.calls.size)
    }

    @Test
    fun `an alternative counts the estimated way to its charger`() {
        // 2 km from the road is 2.8 km each way at 50 km/h.
        val plan = plan(start, end, chargers = FakeChargers(b, charger("Off road", 130.0, 50.0, eastKm = 2.0)))
        val alternative = plan.alternatives.single()

        assertEquals("Off road", alternative.stops[1].name)
        assertEquals(245_600.0, alternative.totals.distanceM, 10.0)
        assertEquals(240 / 110.0 * 60 + 5.6 / 50 * 60, alternative.totals.driveMinutes, 0.02)
        val slowKm = 0.5 * (0.4 + 0.6 * (50 / 110.0) * (50 / 110.0))
        assertEquals(90 - 65 - 2.8 * slowKm, alternative.stops[1].arrivalPercent!!, 0.01)
    }

    @Test
    fun `verify asks elevation only for new road and uses it`() {
        val onRoad = FakeElevations()
        plan(start, end, chargers = FakeChargers(b), elevations = onRoad)
        assertEquals(1, onRoad.calls.size)

        // The way to the charger climbs 100 m, which is 1 point.
        val hill = FakeElevations { 50 * it.eastKm }
        val plan = plan(start, end, chargers = FakeChargers(charger("Hill", 150.0, 100.0, eastKm = 2.0)), elevations = hill)
        assertEquals(2, hill.calls.size)
        assertTrue(hill.calls[1].all { it.eastKm > 0.049 })
        assertEquals(90 - 75 - 1.0, plan.stops[1].arrivalPercent!!, 0.06)
    }

    @Test
    fun `a tunnel costs no climb`() {
        val mountain = FakeElevations { if (it.km in 40.0..46.0) 1000.0 else 0.0 }
        val plan = plan(start, stop(100.0, "End"), elevations = mountain)

        assertEquals(40.0, plan.stops.last().arrivalPercent!!, 1e-6)
        // Without a climb, km 43 is at 90 - 21.5.
        assertEquals(68.5, plan.battery.minBy { abs(it.distanceM - 43_000) }.percent, 0.1)
    }

    @Test
    fun `a plan asks for about 512 heights per 400 km, with every detour and retry`() {
        // Each charger is 4 km beside the road. Every call finds a longer way, so verify runs three times.
        val routes = object : RouteSource {
            var calls = 0
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
                val legs = waypoints.zipWithNext { a, b ->
                    val line = listOf(a, at(a.km), at(b.km), b).distinct()
                    val metres = line.zipWithNext(::distanceM).sum() + 5000 * calls
                    RouteLeg(metres, metres / KMH_110, metres / KMH_110, listOf(RouteStep(metres, metres / KMH_110, line)))
                }
                calls++
                return Route(legs.flatMap { leg -> leg.steps.flatMap { it.points } }, legs)
            }
        }
        val chargers = List(20) { charger("C$it", 20.0 + it * 18, 100.0, eastKm = 4.0) }
        val heights = FakeElevations()
        plan(start, stop(400.0, "End"), chargers = FakeChargers(*chargers.toTypedArray()), routes = routes, elevations = heights)

        assertEquals(4, routes.calls)
        assertTrue(heights.calls.first().size <= 512, "${heights.calls.map { it.size }}")
        assertTrue(heights.calls.drop(1).all { it.size <= 60 }, "${heights.calls.map { it.size }}")
    }

    @Test
    fun `the plan credits every source it used`() {
        val routes = object : RouteSource by FakeRoutes() { override val credit = "Roads" }
        val heights = object : ElevationSource by FakeElevations() { override val credit = "Heights" }
        val weather = object : WeatherSource by FakeWeather() { override val credit = "Weather" }
        val broken = object : WeatherSource {
            override val credit = "Weather"
            override suspend fun weather(points: List<LatLon>, times: List<java.time.Instant>) = throw SourceException("WEATHER_UNAVAILABLE", "down")
        }
        val short = stop(100.0, "End")

        // The search looked at the charger data, also when the trip needs no charge.
        assertEquals(
            listOf("Roads", "Heights", "Weather", "Test data"),
            plan(start, short, chargers = FakeChargers(b), routes = routes, elevations = heights, weather = weather).sources,
        )
        assertEquals(listOf("Roads", "Heights", Climate.CREDIT), plan(start, short, routes = routes, elevations = heights, weather = broken).sources)
    }

    @Test
    fun `traffic, the speed factor and the speed limit all slow the car`() {
        // Half the speed is a quarter of the air drag: 0.275% per km.
        val short = stop(100.0, "End")
        for (plan in listOf(
            plan(start, short, routes = FakeRoutes(traffic = 2.0)),
            plan(start, short, preferences = testLimits.copy(speedPercent = 50.0)),
            plan(start, short, preferences = testLimits.copy(maxSpeedKmh = 55.0)),
        )) {
            assertEquals(90 - 27.5, plan.stops.last().arrivalPercent!!, 1e-6)
            assertEquals(100 / 55.0 * 60, plan.totals!!.driveMinutes, 1e-6)
        }
    }

    @Test
    fun `a ferry costs no energy and the plan says that it takes one`() {
        val ferry = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions) = Route(
                waypoints,
                listOf(RouteLeg(100_000.0, 3600.0, 3600.0, listOf(RouteStep(100_000.0, 3600.0, waypoints, ferry = true, name = "Here - There", boardingS = 1200.0)))),
            )
        }
        val plan = plan(start, stop(100.0, "End"), routes = ferry, preferences = testLimits.copy(maxSpeedKmh = 50.0))

        assertEquals(90.0, plan.stops.last().arrivalPercent!!, 1e-6)
        assertEquals(60.0, plan.totals!!.driveMinutes, 1e-6)
        assertContains(plan.note!!, "ferry Here - There")
        val step = plan.stops.last().ferries.single()
        assertEquals(listOf(40.0, 20.0, 90.0, 0.0), listOf(step.crossingMinutes, step.boardingMinutes, step.batteryPercent, step.afterM).map { Math.round(it * 1e6) / 1e6 })
        // The car is off, also in the cold.
        val cold = plan(start, stop(100.0, "End"), routes = ferry, weather = FakeWeather(Weather(-10.0, 0.0, 0.0, 0.0)), vehicle = eGolf())
        assertEquals(90.0, cold.stops.last().arrivalPercent!!, 1e-6)
    }

    /** The road is 400 km. A ferry from km 40 to km 360 takes 200 minutes, so the car drives 80 km. */
    private class Sea(private val ferryMinutes: Double = 200.0) : RouteSource {
        val roads = FakeRoutes()
        val asked = mutableListOf<RouteOptions>()

        override suspend fun ferries(waypoints: List<LatLon>) = listOf(FerryGuess("A - B", 80_000.0, 80_000 / KMH_110 + ferryMinutes * 60))

        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
            asked += options
            if (options.ferry == null) return roads.route(waypoints, options)
            val legs = waypoints.zipWithNext { a, b ->
                fun road(from: LatLon, to: LatLon) = ((to.km - from.km) * 1000).let { RouteStep(it, it / KMH_110, listOf(from, to)) }
                val steps = if (a.km < 40 && b.km > 360) {
                    listOf(road(a, at(40.0)), RouteStep(320_000.0, ferryMinutes * 60, listOf(at(40.0), at(360.0)), true, "A - B"), road(at(360.0), b))
                } else {
                    listOf(road(a, b))
                }
                val seconds = steps.sumOf { it.staticDurationS }
                RouteLeg(steps.sumOf { it.distanceM }, seconds, seconds, steps)
            }
            return Route(legs.flatMap { leg -> leg.steps.flatMap { it.points } }, legs)
        }
    }

    // 1% at 40 kW is 36 seconds, so the road needs 220 minutes of driving and more than an hour of charging.
    private val slowCar = testCar.copy(dcKw = 40.0)
    private val shore = FakeChargers(*Array(9) { charger("C$it", 40.0 * it + 20, 40.0) })

    @Test
    fun `a ferry that saves charging wins although the road is less driving`() {
        // 80 km of driving and the ferry take 244 minutes, the road 218 without the charging.
        val plan = plan(start, stop(400.0, "End"), chargers = shore, vehicle = slowCar, routes = Sea())

        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertEquals(listOf("Start", "End"), plan.names)
        val ferry = plan.stops.last().ferries.single()
        assertEquals("A - B", ferry.name)
        assertEquals(40_000.0, ferry.afterM, 200.0)
        assertEquals(70.0, ferry.batteryPercent, 0.2)
        assertEquals(50.0, plan.stops.last().arrivalPercent!!, 0.2)

        val road = plan.alternatives.first()
        assertEquals("Without ferry", road.name)
        assertContains(plan.note!!, "ferry A - B")
        assertNull(road.note)
        assertFalse(road.estimated)
        assertTrue(road.polyline!!.isNotEmpty())
        assertTrue(road.stops.none { it.ferries.isNotEmpty() })
        assertTrue(road.totals.totalMinutes > plan.totals!!.totalMinutes)
    }

    @Test
    fun `a ferry that is a bit slower is an alternative, a far slower one is not`() {
        val near = plan(start, stop(400.0, "End"), chargers = shore, vehicle = slowCar, routes = Sea(ferryMinutes = 280.0))
        assertTrue(near.stops.none { it.ferries.isNotEmpty() })
        assertEquals("With the ferry A - B", near.alternatives.first().name)

        val far = plan(start, stop(400.0, "End"), chargers = shore, vehicle = slowCar, routes = Sea(ferryMinutes = 900.0))
        assertTrue(far.alternatives.all { it.name == null })
    }

    @Test
    fun `without ferries nobody asks for one`() {
        val sea = Sea()
        val plan = plan(start, stop(400.0, "End"), chargers = shore, routes = sea, preferences = testLimits.copy(avoidFerries = true))

        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertTrue(sea.asked.all { it.avoidFerries && it.ferry == null })
        assertTrue(plan.alternatives.all { it.name == null })
    }

    @Test
    fun `weather is asked for at most 20 points at the time of passing`() {
        val weather = FakeWeather(Weather(20.0, KMH_110, windFromDeg = 0.0, rainMmPerHour = 0.0))
        val plan = plan(start, stop(50.0, "End"), weather = weather)

        // Head wind at the speed of the car: 4 times the air drag.
        assertEquals(90 - 25 * (0.4 + 0.6 * 4), plan.stops.last().arrivalPercent!!, 1e-3)
        assertTrue(plan.weatherIncluded)
        val (points, times) = weather.calls.single()
        assertEquals(20, points.size)
        assertEquals(50 / 110.0 * 3600, java.time.Duration.between(times.first(), times.last()).toMillis() / 1000.0, 1.0)
    }

    @Test
    fun `the weather of a long trip is that of the hour of passing, with the charging before it`() {
        val weather = FakeWeather()
        val plan = plan(start, stop(400.0, "End"), chargers = shore, vehicle = slowCar, weather = weather)

        val times = weather.calls.single().second
        val asked = java.time.Duration.between(times.first(), times.last()).seconds / 60.0
        val driving = 400 / 110.0 * 60
        // The battery has 90%, the road takes 200%: 110% more at 36 seconds each.
        assertEquals(driving + 66, asked, 1.0)
        assertTrue(abs(plan.totals!!.totalMinutes - asked) < 45)
        // No charge is needed in the first 180 km.
        assertEquals(driving / 19, java.time.Duration.between(times[0], times[1]).seconds / 60.0, 0.1)
    }

    @Test
    fun `failing weather does not stop the plan`() {
        val broken = object : WeatherSource {
            override suspend fun weather(points: List<LatLon>, times: List<java.time.Instant>) = throw SourceException("WEATHER_UNAVAILABLE", "down")
        }
        val plan = plan(start, stop(100.0, "End"), weather = broken)

        assertEquals(PlanStatus.OK, plan.status)
        assertFalse(plan.weatherIncluded)
        // At 20 °C without wind it is 40%.
        assertTrue(plan.stops.last().arrivalPercent!! < 38, "${plan.stops.last()}")
        assertContains(plan.note!!, "no weather forecast")
        assertContains(plan.sources.joinToString(), "NOAA")
    }

    @Test
    fun `without a forecast the weather is that of the place and the month, on the cold side`() {
        assertEquals(listOf(-5, 13), listOf(12, 7).map { Climate.meanC(LatLon(59.9, 10.8), it) })
        assertEquals(12, Climate.meanC(LatLon(38.0, 23.7), 12))
        // The table starts at Greenwich and goes east.
        assertEquals(Climate.meanC(LatLon(51.5, 0.0), 1), Climate.meanC(LatLon(51.5, -0.1), 1))
        assertTrue(Climate.meanC(LatLon(39.7, -105.0), 1) in -15..5)

        val road = Track(listOf(at(0.0), at(100.0)), doubleArrayOf(0.0, 100_000.0), doubleArrayOf(0.0, 100_000.0), doubleArrayOf(0.0, 3600.0), booleanArrayOf(false), listOf(1))
        val (_, weather) = Climate.along(road, java.time.Instant.parse("2026-12-26T12:00:00Z")).first()
        assertEquals(-8.0, weather.temperatureC)
        assertEquals(0.0, weather.windFromDeg, 1e-6)
    }

    @Test
    fun `any other failing source gives its error code`() {
        val chargers = object : ChargerSource {
            override suspend fun near(line: List<LatLon>, distanceM: Double) = throw SourceException("CHARGER_DATA_EMPTY", "No charger data")
        }
        val plan = plan(start, end, chargers = chargers)

        assertEquals(PlanStatus.ERROR, plan.status)
        assertEquals("CHARGER_DATA_EMPTY", plan.code)
        assertEquals("No charger data", plan.reason)
        assertEquals("GOOGLE_NO_ROUTE", plan(start, end, routes = FakeRoutes { _, _, _ -> throw SourceException("GOOGLE_NO_ROUTE", "none") }).code)
    }

    @Test
    fun `the avoid options reach the route source on every call`() {
        val routes = FakeRoutes()
        plan(start, end, chargers = FakeChargers(b), routes = routes, preferences = testLimits.copy(avoidTolls = true, avoidFerries = true))

        assertEquals(List(2) { RouteOptions(null, avoidTolls = true, avoidHighways = false, avoidFerries = true) }, routes.options)
    }

    @Test
    fun `the polyline follows Google's format`() {
        // The example of Google's format description.
        val points = listOf(LatLon(38.5, -120.2), LatLon(40.7, -120.95), LatLon(43.252, -126.453))
        assertEquals("_p~iF~ps|U_ulLnnqC_mqNvxq`@", encodePolyline(points))
    }

    @Test
    fun `a charger without a known power is only for the driver who picks it, and counts with 50 kW`() {
        fun kind(known: Boolean) = charger("A", 120.0, 50.0).let { it.copy(connectors = it.connectors.map { plug -> plug.copy(powerKnown = known) }) }
        val end = stop(230.0, "End")
        assertEquals(PlanStatus.INVALID, plan(stop(0.0, "Start"), end, chargers = FakeChargers(kind(known = false))).status)

        fun picked(known: Boolean) = plan(stop(0.0, "Start"), stop(120.0, "A", chargeHere = true), end, chargers = FakeChargers(kind(known)))
        val (guess, real) = picked(false) to picked(true)
        assertEquals(PlanStatus.OK, guess.status, guess.reason)
        assertEquals(real.totals, guess.totals)
        assertEquals(listOf(false, true), listOf(guess, real).map { it.stops[1].charger!!.powerKnown })
    }

    @Test
    fun `a known fast plug goes before one without a power`() {
        val both = charger("A", 120.0, 40.0).let { it.copy(connectors = it.connectors + Connector(Plug.CHADEMO, 50.0, 1, powerKnown = false)) }
        val car = catalogue.first().let { it.copy(plugs = it.plugs + VehiclePlug.CHADEMO) }
        assertEquals(40.0, car.plug(both, 0.0, emptySet(), unknown = true)!!.powerKw)
    }
}
