package yabrp.server.planner

import kotlinx.coroutines.runBlocking
import yabrp.shared.plan.PlanRequest
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A flat road through a hill from km 20 to 28. The hill climbs 10%, so nothing in the terrain tells that there is a tunnel. */
class TunnelHeightsTest {
    private val kmLat = at(1.0).lat - at(0.0).lat

    private fun heights(tunnels: Tunnels?): List<Int> = runBlocking {
        val hill = object : ElevationSource {
            override suspend fun elevations(points: List<LatLon>) = points.map { (400 - abs((it.lat - at(0.0).lat) / kmLat - 24) * 100).coerceAtLeast(0.0) }
            override suspend fun tunnels(line: List<LatLon>, along: List<Double>) = tunnels
        }
        val plan = Planner(FakeRoutes(), hill, FakeWeather(), FakeChargers()).plan(PlanRequest(listOf(stop(0.0, "A"), stop(60.0, "B")), 90.0, "vw-e-golf-2019"), eGolf())
        plan.profile!!.heightM
    }

    @Test
    fun `the road goes straight through a tunnel`() {
        assertTrue(heights(null).max() > 350)
        assertEquals(0, heights(Tunnels(listOf(20_000.0..28_000.0), complete = true)).max())
        // A country without data yet does not hide the tunnels of its neighbour.
        assertEquals(0, heights(Tunnels(listOf(20_000.0..28_000.0), complete = false)).max())
    }

    @Test
    fun `where all tunnels are known, the terrain is the road`() {
        assertTrue(heights(Tunnels(emptyList(), complete = true)).max() > 350)
    }
}
