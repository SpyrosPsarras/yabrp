package yabrp.server.planner

import kotlinx.coroutines.runBlocking
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Correction
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A car on the road at 60 km, with a low battery and no charger ahead. 1 km takes 0.5%. */
class ChargerBehindTest {
    /** Only the chargers near the line, as the real store. */
    private class NearChargers(vararg val all: Charger) : ChargerSource {
        val asked = mutableListOf<Pair<Int, Double>>()
        override suspend fun near(line: List<LatLon>, distanceM: Double): List<Charger> {
            asked += line.size to distanceM
            return all.filter { charger -> (if (line.size == 1) distanceM(line[0], charger.position) else line.nearest(charger.position).distanceM) <= distanceM }
        }
    }

    /** Back is only possible over an exit [exitKm] further on. */
    private fun motorway(exitKm: Double) = FakeRoutes { _, a, b -> if (b.km < a.km - 0.05) abs(b.km - a.km) + 2 * exitKm else abs(b.km - a.km) }

    private fun drive(percent: Double, chargers: NearChargers, routes: FakeRoutes = FakeRoutes(), replan: Boolean = true, excluded: Set<String> = emptySet()): Plan = runBlocking {
        val preferences = testLimits.copy(excludedChargers = excluded)
        val stops = listOf(Stop(at(60.0).lat, at(60.0).lon, "Your position"), stop(200.0, "End"))
        Planner(routes, FakeElevations(), FakeWeather(), chargers)
            .planned(PlanRequest(stops, percent, testCar.id, preferences = preferences), testCar, if (replan) Replan(Correction.NONE, null) else null).plan
    }

    private val behind = charger("Behind", 52.0, 50.0)
    private val ahead = charger("Ahead", 125.0, 50.0)

    @Test
    fun `the only charger is 8 km behind the car, and the plan goes there with the usual reserve`() {
        val plan = drive(20.0, NearChargers(behind, ahead))
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertEquals("Behind", plan.stops[1].name)
        assertEquals(16.0, plan.stops[1].arrivalPercent!!, 0.6)
        assertEquals("End", plan.stops.last().name)
    }

    @Test
    fun `below the reserve it goes there too, and says so`() {
        for ((percent, arrives) in listOf(9.0 to 5.0, 5.5 to 1.5, 2.8 to null)) {
            val near = charger("Behind", if (arrives == null) 58.0 else 52.0, 50.0)
            val plan = drive(percent, NearChargers(near, ahead))
            assertEquals(PlanStatus.OK, plan.status, "$percent%: ${plan.reason}")
            assertEquals("Behind", plan.stops[1].name)
            arrives?.let { assertEquals(it, plan.stops[1].arrivalPercent!!, 0.6) }
            assertTrue(plan.stops[1].arrivalPercent!! > 0)
            assertTrue("You arrive at Behind with" in plan.note!!, plan.note)
        }
    }

    @Test
    fun `beyond the reach there is none, and only then the plan says so`() {
        val plan = drive(3.5, NearChargers(behind, ahead))
        assertTrue(plan.status != PlanStatus.OK)
        assertTrue("also around you" in plan.reason!!, plan.reason)
    }

    @Test
    fun `on a motorway the true way back over the exit counts`() {
        // 8 km back are 20 km of road, 10%.
        val far = drive(12.0, NearChargers(behind, ahead), motorway(6.0))
        assertEquals("Behind", far.stops[1].name, far.reason)
        assertEquals(2.0, far.stops[1].arrivalPercent!!, 0.6)
        assertTrue(drive(9.0, NearChargers(behind, ahead), motorway(6.0)).status != PlanStatus.OK)
        // One further away in a straight line can be the nearer one by road.
        val beside = charger("Beside", 60.0, 50.0).let { it.copy(position = LatLon(it.position.lat, it.position.lon + 0.16)) }
        val roads = FakeRoutes { _, a, b -> if (b.lon > a.lon + 0.1 || a.lon > b.lon + 0.1) 9.0 + abs(b.km - a.km) else if (b.km < a.km - 0.05) abs(b.km - a.km) + 12 else abs(b.km - a.km) }
        assertEquals("Beside", drive(12.0, NearChargers(behind, beside, ahead), roads).stops[1].name)
    }

    @Test
    fun `what the driver does not want stays out, and a plan that works asks for nothing more`() {
        assertTrue(drive(20.0, NearChargers(behind, ahead), excluded = setOf(behind.id)).status != PlanStatus.OK)
        val chargers = NearChargers(behind, charger("Soon", 75.0, 50.0), charger("Later", 130.0, 50.0))
        val routes = FakeRoutes()
        assertEquals("Soon", drive(30.0, chargers, routes).stops[1].name)
        assertTrue(chargers.asked.none { (points) -> points == 1 }, "no search around the car")
        assertTrue(routes.calls.none { call -> call.any { abs(it.km - 52) < 1 } })
        // At home there is time to charge first.
        val home = NearChargers(behind, ahead)
        assertTrue(drive(20.0, home, replan = false).status != PlanStatus.OK)
        assertTrue(home.asked.none { (points) -> points == 1 })
    }
}
