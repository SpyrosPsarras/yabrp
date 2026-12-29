package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Test
import yabrp.shared.geo.LatLon

class PausesTest {
    private val pauses = Pauses()
    private val low = Situation(20.0, 0)

    @Test
    fun `the first question goes out at once, and each answer that brought nothing doubles the pause up to 15 minutes`() {
        assertEquals(0.0, pauses.nextAt("low", low), 0.0)
        var time = 1_000.0
        val waits = List(7) {
            pauses.missed("low", time, low)
            val next = pauses.nextAt("low", low)
            (next - time).also { time = next }
        }
        assertEquals(listOf(60.0, 120.0, 240.0, 480.0, 900.0, 900.0, 900.0), waits)
    }

    @Test
    fun `something real asks again at once`() {
        fun waits(now: Situation, reason: String = "low"): Double {
            pauses.wake()
            pauses.missed("low", 1_000.0, low)
            pauses.missed("low", 1_060.0, low)
            return pauses.nextAt(reason, now)
        }
        assertEquals("3 points more battery", 0.0, waits(low.copy(batteryPercent = 23.0)), 0.0)
        assertEquals("a charge", 0.0, waits(low.copy(charges = 1)), 0.0)
        assertEquals("another reason", 0.0, waits(low, "road"), 0.0)
        assertEquals("less battery helps nothing", 1_180.0, waits(low.copy(batteryPercent = 10.0)), 0.0)
        assertEquals("2 points are no news", 1_180.0, waits(low.copy(batteryPercent = 22.0)), 0.0)
        pauses.wake()
        assertEquals("a tap or the network back", 0.0, pauses.nextAt("low", low), 0.0)
    }

    @Test
    fun `another reason starts at one minute`() {
        pauses.missed("low", 1_000.0, low)
        pauses.missed("low", 1_060.0, low)
        pauses.missed("surplus", 1_200.0, low)
        assertEquals(1_260.0, pauses.nextAt("surplus", low), 0.0)
    }

    @Test
    fun `while the car drives a new road waits at most 90 s and 2 km, and only a car that stands waits longer`() {
        val road = Pauses(awayM = 1_000.0, longestS = 90.0, farthestM = 2_000.0)
        val drives = Situation(20.0, 0, LatLon(60.0, 10.0), moving = true)
        // Five refusals: the pause is 15 minutes now, and its way 16 km.
        for (time in listOf(1_000.0, 1_010.0, 1_020.0, 1_030.0, 1_040.0)) road.missed("road", time, drives)
        assertEquals(1_130.0, road.nextAt("road", drives), 0.0)
        assertEquals(1_940.0, road.nextAt("road", drives.copy(moving = false)), 0.0)
        assertEquals("2 km on", 0.0, road.nextAt("road", drives.copy(at = LatLon(60.0 + 2.1 / 111.2, 10.0))), 0.0)
    }
}
