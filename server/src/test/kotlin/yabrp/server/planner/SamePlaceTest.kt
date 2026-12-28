package yabrp.server.planner

import kotlinx.coroutines.test.runTest
import yabrp.shared.plan.Correction
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** Trips that go nowhere. A route source answers them with a road of 0 metres and no points. */
class SamePlaceTest {
    private val roads = object : RouteSource {
        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
            val legs = waypoints.zipWithNext { a, b ->
                val metres = yabrp.shared.geo.distanceM(a, b)
                if (metres < 1) RouteLeg(0.0, 0.0, 0.0, emptyList()) else RouteLeg(metres, metres / 25, metres / 25, listOf(RouteStep(metres, metres / 25, listOf(a, b))))
            }
            return Route(legs.flatMap { it.steps }.flatMap { it.points }, legs)
        }
    }
    private val chargers = FakeChargers(charger("A", 30.0, 100.0))
    private suspend fun plan(vararg stops: Stop, replan: Replan? = null, start: Double = 90.0) =
        Planner(roads, FakeElevations(), FakeWeather(), chargers).planned(PlanRequest(stops.toList(), start, "car"), testCar, replan).plan

    @Test
    fun `from a place to itself, or a few metres on, is no trip`() = runTest {
        for (km in listOf(0.0, 0.02)) {
            val plan = plan(stop(0.0, "Oslo"), stop(km, "Oslo S"))
            assertEquals(PlanStatus.NOTFOUND, plan.status)
            assertEquals("Start and destination are the same place. Choose another destination", plan.reason)
        }
    }

    @Test
    fun `two stops in a row at one place are named`() = runTest {
        assertEquals("Lunch and Hamar are the same place. Remove one of them", plan(stop(0.0, "Oslo"), stop(20.0, "Lunch"), stop(20.01, "Hamar"), stop(50.0, "End")).reason)
        assertEquals("The start and Oslo are the same place. Remove one of them", plan(stop(0.0, ""), stop(0.0, "Oslo"), stop(50.0, "End")).reason)
    }

    @Test
    fun `out and back is a trip`() = runTest {
        assertEquals(PlanStatus.OK, plan(stop(0.0, "Oslo"), stop(20.0, "Lunch"), stop(0.0, "Oslo")).status)
    }

    @Test
    fun `a replan at the destination says so, and one at a charger charges there`() = runTest {
        val drive = Planner(roads, FakeElevations(), FakeWeather(), chargers).planned(PlanRequest(listOf(stop(0.0), stop(60.0, "End")), 90.0, "car"), testCar).drive
        assertEquals("You are at the destination", plan(stop(60.0, "Your position"), stop(60.0, "End"), replan = Replan(Correction.NONE, drive, 60_000.0)).reason)
        val here = plan(stop(30.0, "Your position"), stop(30.0, "A", chargeHere = true), stop(60.0, "End"), replan = Replan(Correction.NONE, drive, 30_000.0), start = 12.0)
        assertEquals(PlanStatus.OK, here.status, here.reason)
        assertNotNull(here.stops[1].charger)
        assertEquals(here.totals!!.distanceM, here.profile!!.distanceM.sum().toDouble(), 2.0)
    }

    @Test
    fun `places that differ but have the same road point are no trip either`() = runTest {
        val snapped = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions) = Route(emptyList(), waypoints.zipWithNext { _, _ -> RouteLeg(0.0, 0.0, 0.0, emptyList()) })
        }
        val plan = Planner(snapped, FakeElevations(), FakeWeather(), chargers).plan(PlanRequest(listOf(stop(0.0), stop(0.3)), 90.0, "car"), testCar)
        assertEquals("Start and destination are the same place. Choose another destination", plan.reason)
    }
}
