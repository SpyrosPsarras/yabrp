package yabrp.server.planner

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RoadHeightsTest {
    /** A sample every 800 m. */
    private fun fixed(vararg terrain: Double) = roadHeights(terrain.indices.map { it * 800.0 }, terrain.toList())

    private fun climb(heights: List<Double>) = heights.zipWithNext { a, b -> maxOf(0.0, b - a) }.sum()

    @Test
    fun `a tunnel gets a straight line, not the mountain above it`() {
        assertEquals(listOf(260.0, 270.0, 280.0, 290.0, 300.0, 310.0), fixed(260.0, 270.0, 1000.0, 1300.0, 300.0, 310.0))
    }

    @Test
    fun `a bridge gets a straight line, not the valley below it`() {
        assertEquals(listOf(200.0, 200.0, 200.0, 200.0, 200.0), fixed(200.0, 200.0, 60.0, 200.0, 200.0))
    }

    @Test
    fun `a climb of 7 percent stays as it is`() {
        val pass = List(40) { 56.0 * minOf(it, 39 - it) }

        assertEquals(pass, fixed(*pass.toDoubleArray()))
    }

    @Test
    fun `a road that is steeper for a while still gets to the top`() {
        // 10% for 4 km, then the plateau.
        val heights = fixed(*DoubleArray(40) { 80.0 * minOf(it, 5) })

        assertEquals(400.0, heights.last())
        assertEquals(400.0, climb(heights), 1e-9)
    }

    @Test
    fun `a short trip up a steep hill climbs all of it`() {
        assertEquals(listOf(0.0, 80.0, 160.0, 240.0), fixed(0.0, 80.0, 160.0, 240.0))
        assertEquals(listOf(500.0), roadHeights(listOf(0.0), listOf(500.0)))
    }

    /**
     * The E6 past Kvam in Gudbrandsdalen, a height every 800 m from km 262.4. The tunnel starts after km 264.8.
     * Heights from the Copernicus DEM through Open-Meteo, CC BY 4.0.
     */
    @Test
    fun `the tunnel at Kvam no longer climbs hundreds of metres`() {
        val terrain = doubleArrayOf(301.0, 319.0, 321.0, 343.0, 615.0, 969.0, 961.0, 548.0, 248.0, 259.0, 269.0, 273.0, 262.0, 253.0)
        val road = fixed(*terrain)

        assertTrue(climb(terrain.toList()) > 650, "${climb(terrain.toList())}")
        assertTrue(climb(road) < 120, "${climb(road)} in $road")
        assertTrue(road.zipWithNext().all { (a, b) -> abs(b - a) <= 64 + 1e-9 }, "$road")
    }
}
