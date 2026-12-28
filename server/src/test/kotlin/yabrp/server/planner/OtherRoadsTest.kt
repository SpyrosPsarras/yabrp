package yabrp.server.planner

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OtherRoadsTest {
    /** North for 100 km. Between km 20 and km 80 the road can lie [east] km further east. */
    private fun road(east: Double, minutes: Double) = (0..200).map { i ->
        val km = i / 2.0
        LatLon(60 + km / 111.2, 10 + if (km > 20 && km < 80) east / 55.6 else 0.0)
    }.let { points -> Route(points, listOf(RouteLeg(100_000.0 + east * 2_000, minutes * 60, minutes * 60, emptyList()))) }

    @Test
    fun `another road has its fork and a place that leads over it`() {
        val other = otherRoad(road(0.0, 70.0), road(15.0, 82.0))!!
        assertEquals(82.0, other.minutes, 0.01)
        assertEquals(20_000.0, other.forkM, 1_000.0)
        assertTrue(other.via.lon > 10.2, "${other.via}")
        assertTrue(other.via.lat in 60.18..60.72, "${other.via}")
    }

    @Test
    fun `two ways out of a city that meet again are not the fork`() {
        val main = road(0.0, 70.0)
        val other = road(15.0, 82.0).run { copy(points = points.mapIndexed { i, p -> if (i in 2..6) LatLon(p.lat, 10.01) else p }) }
        assertEquals(20_000.0, otherRoad(main, other)!!.forkM, 1_000.0)
    }

    @Test
    fun `nearly the same road is no choice`() {
        assertNull(otherRoad(road(0.0, 70.0), road(0.0, 70.0)))
        assertNull(otherRoad(road(0.0, 70.0), road(0.8, 71.0)))
    }
}
