package yabrp.server.planner

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import yabrp.shared.plan.AuxPoint
import yabrp.shared.plan.Correction
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.Stop
import java.time.Instant
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A driver with a low battery needs an answer, also when a source does not give one. */
class MissingSourcesTest {
    private val down = SourceException("SOURCE_UNAVAILABLE", "At its limit")
    private val noHeights = object : ElevationSource {
        override suspend fun elevations(points: List<LatLon>): List<Double> = throw down
    }
    private val noRoads = object : RouteSource {
        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route = throw down
    }
    private val noWeather = object : WeatherSource {
        override suspend fun weather(points: List<LatLon>, times: List<Instant>): List<Weather> = throw down
    }
    private val chargers = FakeChargers(charger("A", 100.0, 100.0, eastKm = 1.0), charger("B", 130.0, 100.0))
    private val car = testCar.copy(auxTable = listOf(AuxPoint(0.0, 2.0), AuxPoint(20.0, 0.0)))

    private suspend fun planned(
        from: Stop, routes: RouteSource = FakeRoutes(), heights: ElevationSource = FakeElevations { it.km }, weather: WeatherSource = FakeWeather(),
        start: Double = 90.0, replan: Replan? = null, preferences: Preferences = Preferences(), to: Double = 220.0,
    ) = Planner(routes, heights, weather, chargers).planned(PlanRequest(listOf(from, stop(to, "End")), start, "car", preferences = preferences), car, replan)

    @Test
    fun `without heights a first plan counts 7 m of climb for each km and says so`() = runTest {
        val plan = planned(stop(0.0), heights = noHeights, to = 50.0).plan
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        // 50 km are 25%, and 350 m are 3.5%.
        assertEquals(90 - 25 - 3.5, plan.stops.last().arrivalPercent!!, 0.01)
        assertContains(plan.note!!, "Heights are missing for 50 km")
        assertContains(plan.note!!, "7 m")
        assertNotNull(plan.profile)
    }

    @Test
    fun `a replan uses the heights of the running plan and guesses only the new road`() = runTest {
        val first = planned(stop(0.0))
        val rest = planned(stop(50.0), heights = noHeights, start = 40.0, replan = Replan(Correction.NONE, first.drive))
        assertEquals(PlanStatus.OK, rest.plan.status, rest.plan.reason)
        assertTrue(rest.plan.note?.contains("170 km") != true, rest.plan.note)
        assertEquals(50.0, rest.plan.profile!!.heightM.first().toDouble(), 1.0)
        // A guess is no knowledge: the next replan asks again.
        val guessed = planned(stop(0.0), heights = noHeights)
        val asked = FakeElevations()
        assertNull(planned(stop(50.0), heights = asked, replan = Replan(Correction.NONE, guessed.drive)).plan.note)
        assertTrue(asked.calls.isNotEmpty())
    }

    @Test
    fun `without roads a replan follows the running plan`() = runTest {
        val first = planned(stop(0.0))
        val here = at(50.0, eastKm = 2.0).let { Stop(it.lat, it.lon) }
        val rest = planned(here, routes = noRoads, start = 45.0, replan = Replan(Correction.NONE, first.drive, 50_000.0))
        assertEquals(PlanStatus.OK, rest.plan.status, rest.plan.reason)
        assertTrue(rest.plan.estimated)
        assertContains(rest.plan.note!!, "road")
        assertTrue(rest.plan.stops.any { it.charger != null })
        // 170 km, 2 km back to the road and at most 2 km for a charger, each 1.4 times as long.
        assertTrue(rest.plan.totals!!.distanceM in 172_700.0..176_500.0, "${rest.plan.totals}")
        assertNotNull(rest.plan.profile)
        assertNotNull(rest.drive)
    }

    @Test
    fun `the speed settings do not count twice on the known road`() = runTest {
        val slow = Preferences(speedPercent = 80.0, maxSpeedKmh = 85.0)
        val first = planned(stop(0.0), preferences = slow)
        val rest = planned(stop(50.0), routes = noRoads, preferences = slow, replan = Replan(Correction.NONE, first.drive, 50_000.0))
        val kmh = rest.plan.stops.last().let { it.distanceM / 1000 / it.driveMinutes * 60 }
        assertTrue(abs(kmh - 85) < 1.5, "$kmh")
    }

    @Test
    fun `without the way to the chargers a first plan is a marked guess`() = runTest {
        val world = FakeRoutes()
        val once = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions) = if (world.calls.isEmpty()) world.route(waypoints, options) else throw down
        }
        val plan = planned(stop(0.0), routes = once).plan
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertTrue(plan.estimated)
        assertContains(plan.note!!, "road")
        assertNotNull(plan.profile)
    }

    @Test
    fun `without any road there is no first plan`() = runTest {
        assertEquals(PlanStatus.ERROR, planned(stop(0.0), routes = noRoads).plan.status)
    }

    @Test
    fun `without weather a replan uses the forecast of the running plan`() = runTest {
        val windy = FakeWeather(Weather(20.0, 10.0, 0.0, 0.0))
        val first = planned(stop(0.0), weather = windy)
        val with = planned(stop(150.0), weather = windy, replan = Replan(Correction.NONE, first.drive)).plan
        val without = planned(stop(150.0), weather = noWeather, replan = Replan(Correction.NONE, first.drive)).plan
        assertEquals(with.stops.last().arrivalPercent!!, without.stops.last().arrivalPercent!!, 0.01)
        assertContains(without.note!!, "forecast of the running plan")
    }

    @Test
    fun `a replan goes below the minimum when only the real road shows that nothing else is in reach`() = runTest {
        // The estimates arrive with 10%, the real roads are 5% longer. There are more chargers than tries.
        val longer = FakeRoutes { call, a, b -> abs(b.km - a.km) * if (call == 0) 1.0 else 1.05 }
        val near = FakeChargers(*Array(6) { charger("C$it", 39.0 + it * 0.2, 100.0) })
        val request = PlanRequest(listOf(stop(0.0), stop(100.0, "End")), 30.2, "car")
        suspend fun plan(replan: Replan?) = Planner(longer.also { it.calls.clear() }, FakeElevations(), FakeWeather(), near).planned(request, car, replan).plan
        assertEquals(PlanStatus.INVALID, plan(null).status)
        val rest = plan(Replan(Correction.NONE, null))
        assertEquals(PlanStatus.OK, rest.status, rest.reason)
        assertTrue(rest.stops[1].arrivalPercent!! in 9.0..9.8, "${rest.stops[1]}")
        assertContains(rest.note!!, "below your 10%")
    }

    @Test
    fun `a low replan takes the charger that keeps the most battery, not the fastest one`() = runTest {
        val two = FakeChargers(charger("Near", 41.0, 50.0), charger("Far", 53.0, 1000.0))
        val request = PlanRequest(listOf(stop(0.0), stop(100.0, "End")), 30.0, "car")
        val plan = Planner(FakeRoutes(), FakeElevations(), FakeWeather(), two).planned(request, car, Replan(Correction.NONE, null)).plan
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertEquals("Near", plan.stops[1].name)
        assertEquals(9.5, plan.stops[1].arrivalPercent!!, 0.01)
    }

    @Test
    fun `a replan waits 10 seconds for a source, not longer`() = runTest {
        val first = planned(stop(0.0))
        val silent = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route = awaitCancellation()
        }
        val rest = planned(stop(50.0), routes = silent, replan = Replan(Correction.NONE, first.drive, 50_000.0)).plan
        assertEquals(PlanStatus.OK, rest.status, rest.reason)
        assertEquals(10_000, testScheduler.currentTime)
    }
}
