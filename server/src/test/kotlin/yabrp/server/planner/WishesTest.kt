package yabrp.server.planner

import kotlinx.coroutines.runBlocking
import yabrp.shared.plan.FixedWeather
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/** What the user wants at one stop or of one charger. 1 km is 0.5%, 1% at 40 kW is 36 seconds. */
class WishesTest {
    private val start = stop(0.0, "Start")
    private val end = stop(240.0, "End")
    private val b = charger("B", km = 150.0, kw = 100.0)
    private val c = charger("C", km = 130.0, kw = 50.0)

    @Test
    fun `it charges to the wish and not to what is best`() {
        val plan = plan(start, stop(150.0, "B").copy(chargeHere = true, chargeToPercent = 75.0), end, chargers = FakeChargers(b))
        assertEquals(75.0, plan.stops[1].departurePercent!!, 1e-6)
        assertEquals(30.0, plan.stops[2].arrivalPercent!!, 1e-6)
    }

    @Test
    fun `it charges earlier to arrive with the battery that a stop wants`() {
        val hut = stop(150.0, "Hut")
        assertEquals(listOf("Start", "Hut"), plan(start, hut).names)
        val plan = plan(start, hut.copy(minArrivalPercent = 40.0), stop(160.0, "End"), chargers = FakeChargers(charger("X", 100.0, 100.0)))
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertEquals(listOf("Start", "X", "Hut", "End"), plan.names)
        assertTrue(plan.stops[2].arrivalPercent!! >= 40.0 - 1e-6)
        assertEquals(40.0, plan.stops[2].minimumPercent)
    }

    @Test
    fun `a stop can allow less than the rest of the trip`() {
        // 170 km leave 5%, and the trip wants 10%.
        val lake = stop(170.0, "Lake").copy(chargeHere = true)
        val there = FakeChargers(charger("Lake", 170.0, 100.0))
        assertEquals(PlanStatus.INVALID, plan(start, lake, stop(200.0, "End"), chargers = there).status)
        assertEquals(PlanStatus.OK, plan(start, lake.copy(minArrivalPercent = 5.0), stop(200.0, "End"), chargers = there).status)
    }

    @Test
    fun `a stay counts in the total, and charging in that time costs nothing`() {
        val lunch = plan(start, stop(50.0, "Lunch").copy(stayMinutes = 45.0), stop(100.0, "End"))
        assertEquals(45.0, lunch.stops[1].waitMinutes, 1e-6)
        assertEquals(lunch.totals!!.driveMinutes + 45, lunch.totals!!.totalMinutes, 1e-6)

        val charging = plan(start, stop(150.0, "B").copy(chargeHere = true, stayMinutes = 45.0), end, chargers = FakeChargers(b))
        assertEquals(charging.totals!!.driveMinutes + 45, charging.totals!!.totalMinutes, 1e-6)
        assertEquals(45.0, charging.stops[1].run { chargeMinutes + waitMinutes } + 5, 1e-6)
    }

    @Test
    fun `it waits until the time to leave, and not when that has passed`() {
        val began = Instant.parse("2026-06-01T08:00:00Z")
        fun plan(leave: Instant): Plan = runBlocking {
            val stops = listOf(start, stop(55.0, "Mill").copy(leaveAt = leave), stop(100.0, "End"))
            Planner(FakeRoutes(), FakeElevations(), FakeWeather(), FakeChargers()).plan(PlanRequest(stops, 90.0, testCar.id, began, testLimits), testCar)
        }
        // 55 km take half an hour.
        assertEquals(150.0, plan(began + 3.hours).stops[1].waitMinutes, 1e-3)
        assertEquals(0.0, plan(began - 3.hours).stops[1].waitMinutes, 1e-3)
    }

    @Test
    fun `chargers that the user left out, and small ones, are not used`() {
        fun first(chargers: FakeChargers, change: yabrp.shared.plan.Preferences) = plan(start, end, chargers = chargers, preferences = change).names[1]
        assertEquals("B", first(FakeChargers(b, c), testLimits))
        assertEquals("C", first(FakeChargers(b, c), testLimits.copy(excludedChargers = setOf(b.id))))
        val large = c.copy(connectors = c.connectors.map { it.copy(count = 4) })
        assertEquals("C", first(FakeChargers(b, large), testLimits.copy(minPlugs = 4)))
        assertEquals(4, plan(start, end, chargers = FakeChargers(large)).stops[1].charger!!.plugs)
        assertContains(plan(start, end, chargers = FakeChargers(b), preferences = testLimits.copy(excludedChargers = setOf(b.id))).reason!!, "the chargers that you left out")
    }

    @Test
    fun `a favourite is worth a few minutes`() {
        // B is 10 minutes faster than C.
        val chargers = FakeChargers(b, c.copy(network = "Mine"))
        assertEquals("B", plan(start, end, chargers = chargers, preferences = testLimits.copy(preferredNetworks = setOf("Mine"))).names[1])
        assertEquals("C", plan(start, end, chargers = chargers, preferences = testLimits.copy(favoriteNetworks = setOf("mine"))).names[1])
    }

    @Test
    fun `the totals say how much energy the drive needs`() {
        assertEquals(20_000.0, plan(start, stop(100.0, "End")).totals!!.energyWh, 1.0)
        assertEquals(48_000.0, plan(start, end, chargers = FakeChargers(b)).totals!!.energyWh, 1.0)
    }

    @Test
    fun `typed weather replaces the forecast`() {
        val weather = FakeWeather()
        fun arrival(wish: FixedWeather?) = plan(start, stop(100.0, "End"), weather = weather, preferences = testLimits.copy(weather = wish)).stops.last().arrivalPercent!!
        assertEquals(arrival(null), arrival(FixedWeather(20.0)), 1e-6)
        assertEquals(1, weather.calls.size)
        assertTrue(arrival(FixedWeather(20.0, headWindMs = 8.0)) < arrival(null) - 5)
        assertTrue(arrival(FixedWeather(20.0, headWindMs = -8.0)) > arrival(null) + 5)
        assertTrue(arrival(FixedWeather(20.0, rain = true)) < arrival(null))
        assertContains(plan(start, stop(100.0, "End"), preferences = testLimits.copy(weather = FixedWeather(0.0))).note!!, "weather that you typed")
    }

    @Test
    fun `a month gives the usual weather of the road, without a forecast`() {
        val weather = FakeWeather()
        fun plan(month: Int) = plan(start, stop(100.0, "End"), weather = weather, preferences = testLimits.copy(month = month))
        // 60°N: about -6 °C in January and 13 °C in July.
        assertTrue(plan(1).stops.last().arrivalPercent!! < plan(7).stops.last().arrivalPercent!! - 1)
        assertEquals(0, weather.calls.size)
        assertContains(plan(1).note!!, "usual weather of January")
    }

}
