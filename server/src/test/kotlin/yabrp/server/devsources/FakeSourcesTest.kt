package yabrp.server.devsources

import kotlinx.coroutines.runBlocking
import yabrp.server.planner.LatLon
import yabrp.server.planner.turns
import java.time.Instant
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FakeSourcesTest {
    private val waypoints = listOf(LatLon(59.9111, 10.7528), LatLon(61.1151, 10.4663), LatLon(63.4305, 10.3951))

    @Test
    fun `a fake road is connected, longer than the straight line, and adds up`() {
        val route = runBlocking { FakeRoutes.route(waypoints) }

        assertEquals(2, route.legs.size)
        assertEquals(waypoints.first(), route.points.first())
        assertEquals(waypoints.last(), route.points.last())
        for ((leg, ends) in route.legs zip waypoints.zipWithNext()) {
            val straight = distanceM(ends.first, ends.second)
            assertTrue(leg.distanceM > straight && leg.distanceM < 1.5 * straight)
            assertEquals(leg.distanceM, leg.steps.sumOf { it.distanceM }, absoluteTolerance = 0.01)
            assertEquals(leg.staticDurationS, leg.steps.sumOf { it.staticDurationS }, absoluteTolerance = 0.01)
            assertEquals(ends.first, leg.steps.first().points.first())
            assertEquals(ends.second, leg.steps.last().points.last())
            for ((a, b) in leg.steps.zipWithNext()) assertEquals(a.points.last(), b.points.first())
        }
    }

    @Test
    fun `each fake leg has a few turns, and the plan arrives at each stop`() {
        val route = runBlocking { FakeRoutes.route(waypoints) }
        for (leg in route.legs) {
            assertEquals(listOf("depart", "turn", "turn", "roundabout"), leg.steps.mapNotNull { it.turn?.type })
        }
        val turns = turns(route, listOf("Lillehammer", "Trondheim"))
        assertEquals(listOf("depart", "turn", "turn", "roundabout", "arrive", "depart", "turn", "turn", "roundabout", "arrive"), turns.map { it.type })
        assertEquals(turns.map { it.lineM }.sorted(), turns.map { it.lineM })
        assertEquals(route.points.zipWithNext(::distanceM).sum(), turns.last().lineM, absoluteTolerance = 1.0)
    }

    @Test
    fun `a ferry of the walks is off by default, and with it a leg takes the ship or goes round a fjord`() {
        assertEquals(null, FakeRoutes.ferry)
        val ends = listOf(LatLon(62.9, 10.5), LatLon(63.4305, 10.3951))
        val plain = runBlocking { FakeRoutes.route(ends) }
        val line = plain.points
        FakeRoutes.ferry = line[line.size * 6 / 10] to line[line.size * 8 / 10]
        try {
            val by = runBlocking { FakeRoutes.route(ends) }
            val round = runBlocking { FakeRoutes.route(ends, yabrp.server.planner.RouteOptions(avoidFerries = true)) }
            val ship = by.legs.single().steps.single { it.ferry }
            assertEquals("Made-up ferry", ship.name)
            assertEquals(listOf(line[line.size * 6 / 10], line[line.size * 8 / 10]), ship.points)
            assertTrue(round.legs.single().steps.none { it.ferry })
            assertTrue(round.legs.single().distanceM > plain.legs.single().distanceM, "the road round the fjord is longer")
            assertEquals(ends.last(), round.points.last())
            for (route in listOf(by, round)) for ((a, b) in route.legs.single().steps.zipWithNext()) assertEquals(a.points.last(), b.points.first())
        } finally {
            FakeRoutes.ferry = null
        }
        assertEquals(plain, runBlocking { FakeRoutes.route(ends) })
    }

    @Test
    fun `the same trip gives the same road`() {
        assertEquals(runBlocking { FakeRoutes.route(waypoints) }, runBlocking { FakeRoutes.route(waypoints) })
    }

    @Test
    fun `the fake hills go up and down, no steeper than a road`() {
        val points = runBlocking { FakeRoutes.route(waypoints) }.points
        val heights = runBlocking { FakeElevation.elevations(points) }

        assertTrue(heights.min() >= 0 && heights.max() - heights.min() > 200)
        for (i in 1 until points.size) {
            val slope = abs(heights[i] - heights[i - 1]) / distanceM(points[i - 1], points[i])
            assertTrue(slope < 0.1, "slope $slope")
        }
    }

    @Test
    fun `fake weather and places need no network`() {
        assertEquals(3, runBlocking { FakeWeather.weather(waypoints, waypoints.map { Instant.EPOCH }) }.size)
        assertEquals("Trondheim (fake)", runBlocking { FakePlaces.search("trond") }.single().address)
        assertEquals(emptyList(), runBlocking { FakePlaces.search("atlantis") })
    }
}
