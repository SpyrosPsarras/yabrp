package yabrp.server.planner

import kotlinx.coroutines.test.runTest
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.Stop
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A road north with a ferry from km 60 to km 100, 2 hours with 30 minutes of boarding. The road around it is 200 km longer. */
class FerryReplanTest {
    private val asked = mutableListOf<RouteOptions>()
    private val roads = object : RouteSource {
        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
            asked += options
            val legs = waypoints.zipWithNext { a, b ->
                fun road(from: Double, to: Double, longer: Double = 0.0) =
                    ((to - from + longer) * 1000).let { RouteStep(it, it / KMH_110, listOf(at(from), at(to))) }.takeIf { to > from }
                val (from, to) = max(a.km, 60.0) to min(b.km, 100.0)
                val steps = when {
                    to <= from -> listOfNotNull(road(a.km, b.km))
                    options.avoidFerries -> listOfNotNull(road(a.km, b.km, longer = 200.0 * (to - from) / 40))
                    else -> listOfNotNull(
                        road(a.km, from), RouteStep(40_000.0, 7200.0, listOf(at(60.0), at(100.0)), ferry = true, name = "A - B", boardingS = 1800.0), road(to, b.km),
                    )
                }
                val seconds = steps.sumOf { it.staticDurationS }
                RouteLeg(steps.sumOf { it.distanceM }, seconds, seconds, steps)
            }
            return Route(waypoints, legs)
        }
    }
    private val noRoads = object : RouteSource {
        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route = throw SourceException("SOURCE_UNAVAILABLE", "down")
    }
    private val chargers = FakeChargers(charger("West", 40.0, 100.0), charger("Around", 80.0, 100.0), charger("East", 130.0, 100.0), charger("Far", 220.0, 100.0))

    private suspend fun planned(fromKm: Double, start: Double, replan: Replan? = null, routes: RouteSource = roads, preferences: Preferences = Preferences(), heights: ElevationSource = FakeElevations(), weather: WeatherSource = FakeWeather()) =
        Planner(routes, heights, weather, chargers).planned(PlanRequest(listOf(stop(fromKm), stop(300.0, "End")), start, "car", preferences = preferences), testCar, replan)

    private fun EnergyProfile.wh() = airWh.sum() + rollWh.sum() + hillWh.sum() + heatWh.sum()

    @Test
    fun `a replan before the crossing still takes the ferry, with and without a road source`() = runTest {
        val first = planned(0.0, 90.0)
        assertEquals("A - B", first.plan.stops.flatMap { it.ferries }.single().name)
        for (routes in listOf(roads, noRoads)) {
            val plan = planned(30.0, 75.0, Replan(Correction.NONE, first.drive, 30_000.0), routes).plan
            assertEquals(PlanStatus.OK, plan.status, plan.reason)
            val ferry = plan.stops.flatMap { it.ferries }.single()
            assertEquals("A - B", ferry.name)
            assertEquals(30.0, ferry.boardingMinutes, 0.01)
            assertEquals(90.0, ferry.crossingMinutes, 0.01)
            assertEquals(40_000.0, ferry.distanceM, 1.0)
            assertEquals(routes === noRoads, plan.estimated)
            assertContains(plan.note!!, "ferry")
        }
    }

    @Test
    fun `a replan after the crossing does not go back on board`() = runTest {
        val first = planned(0.0, 90.0)
        for (routes in listOf(roads, noRoads)) {
            val plan = planned(100.5, 60.0, Replan(Correction.NONE, first.drive, 100_500.0), routes).plan
            assertEquals(PlanStatus.OK, plan.status, plan.reason)
            assertEquals(emptyList(), plan.stops.flatMap { it.ferries })
            assertEquals(199_500.0, plan.totals!!.distanceM, 1000.0)
        }
    }

    @Test
    fun `a replan keeps avoiding ferries`() = runTest {
        val dry = Preferences(avoidFerries = true)
        val first = planned(0.0, 90.0, preferences = dry)
        asked.clear()
        for (routes in listOf(roads, noRoads)) {
            val plan = planned(30.0, 75.0, Replan(Correction.NONE, first.drive, 30_000.0), routes, dry).plan
            assertEquals(PlanStatus.OK, plan.status, plan.reason)
            assertEquals(emptyList(), plan.stops.flatMap { it.ferries })
        }
        assertTrue(asked.isNotEmpty() && asked.all { it.avoidFerries })
    }

    @Test
    fun `the sea has no missing heights and no energy`() = runTest {
        val noHeights = object : ElevationSource {
            override suspend fun elevations(points: List<LatLon>): List<Double> = throw SourceException("SOURCE_UNAVAILABLE", "down")
        }
        val plan = planned(0.0, 90.0, heights = noHeights).plan
        assertContains(plan.note!!, "Heights are missing for 260 km")
    }

    @Test
    fun `careful weather and careful hills together are a bad day, not an absurd one`() = runTest {
        val nothing = object : ElevationSource {
            override suspend fun elevations(points: List<LatLon>): List<Double> = throw SourceException("SOURCE_UNAVAILABLE", "down")
        }
        val noWeather = object : WeatherSource {
            override suspend fun weather(points: List<LatLon>, times: List<java.time.Instant>): List<Weather> = throw SourceException("WEATHER_UNAVAILABLE", "down")
        }
        val december = kotlin.time.Instant.parse("2026-12-26T09:00:00Z")
        suspend fun whPerKm(kmh: Double, heights: ElevationSource, weather: WeatherSource): Double {
            val request = PlanRequest(listOf(stop(0.0), stop(50.0, "End")), 90.0, "car", december, Preferences(maxSpeedKmh = kmh))
            val plan = Planner(FakeRoutes(), heights, weather, chargers).planned(request, eGolf()).plan
            return plan.profile!!.wh() / 50.0
        }
        val mean = Climate.meanC(at(25.0), 12).toDouble()
        for (kmh in listOf(80.0, 110.0)) {
            val usual = whPerKm(kmh, FakeElevations(), FakeWeather(Weather(mean, 0.0, 0.0, 0.0)))
            val weather = whPerKm(kmh, FakeElevations(), noWeather)
            val hills = whPerKm(kmh, nothing, FakeWeather(Weather(mean, 0.0, 0.0, 0.0)))
            val both = whPerKm(kmh, nothing, noWeather)
            println("CAREFUL $kmh km/h, $mean °C: usual %.0f, careful weather %.0f, careful hills %.0f, both %.0f Wh/km".format(usual, weather, hills, both))
            assertTrue(both > max(weather, hills) - 1 && both < usual * 1.25, "$usual $weather $hills $both")
            assertTrue(abs(both - usual - kotlin.math.hypot(weather - usual, hills - usual)) < 5, "$usual $weather $hills $both")
        }
    }
}
