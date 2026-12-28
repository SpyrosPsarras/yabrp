package yabrp.server.planner

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class BatteryWalkTest {
    /** Each number is what one segment takes from a battery of 100 Wh, so Wh and % are the same. */
    private fun leg(vararg wh: Double, wayOut: Double = 0.0, wayIn: Double = 0.0): Leg {
        val points = List(wh.size + 1) { LatLon(60.0 + it * 0.001, 10.0) }
        val steps = DoubleArray(wh.size + 1) { it.toDouble() }
        val road = Road(points, steps, steps, listOf(wh.size), wh)
        return Leg(road, 0, wh.size, 100.0, Detour(0.0, 0.0, wayOut), Detour(0.0, 0.0, wayIn))
    }

    @Test
    fun `the battery never goes above 100 percent on a long descent`() {
        val walk = leg(*DoubleArray(10) { -1.0 }, 2.0).walk(95.0)
        assertEquals(98.0, walk.end, 1e-9)
        assertEquals(95.0, walk.lowest, 1e-9)
    }

    @Test
    fun `a climb shows its lowest point although the descent restores the battery`() {
        val walk = leg(20.0, 25.0, -30.0).walk(50.0)
        assertEquals(5.0, walk.lowest, 1e-9)
        assertEquals(35.0, walk.end, 1e-9)
    }

    @Test
    fun `the way to and from a charger counts`() {
        val walk = leg(10.0, wayOut = 2.0, wayIn = 3.0).walk(50.0)
        assertEquals(35.0, walk.end, 1e-9)
        assertEquals(35.0, walk.lowest, 1e-9)
    }

    @Test
    fun `the fast path gives the same as walking every segment`() {
        val random = Random(7)
        repeat(2000) {
            val wh = DoubleArray(random.nextInt(1, 60)) { random.nextDouble(-6.0, 7.0) }
            val wayOut = random.nextDouble(3.0)
            val wayIn = random.nextDouble(3.0)
            val from = random.nextInt(wh.size)
            val to = random.nextInt(from, wh.size) + 1
            val start = random.nextDouble(10.0, 100.0)
            val whole = leg(*wh)
            val walk = Leg(whole.road, from, to, 100.0, Detour(0.0, 0.0, wayOut), Detour(0.0, 0.0, wayIn)).walk(start)

            var battery = start
            var lowest = start
            for (use in listOf(wayOut) + wh.slice(from until to) + wayIn) {
                battery = minOf(100.0, battery - use)
                lowest = minOf(lowest, battery)
            }
            assertEquals(battery, walk.end, 1e-9)
            assertEquals(lowest, walk.lowest, 1e-9)
        }
    }
}
