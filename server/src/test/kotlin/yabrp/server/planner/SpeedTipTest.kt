package yabrp.server.planner

import kotlinx.coroutines.test.runTest
import yabrp.shared.plan.Correction
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A slower car can be the faster one, because it charges less. */
class SpeedTipTest {
    /** A motorway without a limit. */
    private fun roads(kmh: Double) = object : RouteSource {
        var calls = 0
        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
            calls++
            val legs = waypoints.zipWithNext { a, b ->
                val metres = kotlin.math.abs(b.km - a.km) * 1000 + 300
                val seconds = metres / (kmh / 3.6)
                RouteLeg(metres, seconds * 1.06, seconds * 1.06, listOf(RouteStep(metres, seconds * 1.06, listOf(a, b), pace = Pace(doubleArrayOf(metres), doubleArrayOf(seconds)))))
            }
            return Route(waypoints, legs)
        }
    }

    private fun chargers(kw: Double) = FakeChargers(*Array(40) { charger("C$it", 10.0 + it * 15, kw) })
    private val heights = FakeElevations()
    private suspend fun plan(roads: RouteSource, kw: Double, km: Double = 500.0, preferences: Preferences = Preferences(), replan: Replan? = null): Plan =
        Planner(roads, heights, FakeWeather(), chargers(kw)).planned(PlanRequest(listOf(stop(0.0), stop(km, "End")), 90.0, "car", preferences = preferences), eGolf(), replan).plan

    @Test
    fun `slow charging makes a lower top speed faster, and taking the tip keeps the promise`() = runTest {
        val fast = plan(roads(140.0), kw = 22.0)
        assertEquals(PlanStatus.OK, fast.status, fast.reason)
        val tip = assertNotNull(fast.slower)
        assertTrue(tip.savedMinutes >= 5 && tip.maxSpeedKmh in 90..120, "$tip")
        assertEquals(fast.totals!!.totalMinutes - tip.savedMinutes, tip.totalMinutes, 0.01)
        val taken = plan(roads(140.0), kw = 22.0, preferences = Preferences(maxSpeedKmh = tip.maxSpeedKmh.toDouble()))
        assertTrue(taken.totals!!.totalMinutes <= tip.totalMinutes + 1, "${taken.totals} $tip")
        assertTrue(taken.slower.let { it == null || it.savedMinutes < tip.savedMinutes })
    }

    @Test
    fun `it asks for no height again, and not for a road when there is nothing to win`() = runTest {
        plan(roads(140.0), kw = 22.0)
        assertEquals(heights.calls.flatten().size, heights.calls.flatten().distinct().size)
        val slow = roads(80.0)
        assertNull(plan(slow, kw = 22.0).slower)
        val before = slow.calls
        assertTrue(before <= 4, "$before")
    }

    @Test
    fun `no tip without charging, and none for a car that drives`() = runTest {
        assertNull(plan(roads(140.0), kw = 22.0, km = 60.0).slower)
        assertNull(plan(roads(140.0), kw = 22.0, replan = Replan(Correction.NONE, null)).slower)
    }
}
