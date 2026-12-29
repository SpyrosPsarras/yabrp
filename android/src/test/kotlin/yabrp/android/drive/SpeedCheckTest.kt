package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/** Whether the speed of the phone fits to the way that it says. */
class SpeedCheckTest {
    /** Drives with [speeds] in m/s, one for each step of [stepS]. The phone says [told], and its places are off by some metres. */
    private fun drive(speeds: List<Double>, stepS: Double, jumpAt: Int = -1, seed: Int = 1, told: (Int, Double) -> Double): List<Double?> {
        val check = SpeedCheck()
        val noise = Random(seed)
        var metres = 0.0
        return speeds.mapIndexed { i, speed ->
            metres += (speed + speeds.getOrElse(i - 1) { speed }) / 2 * stepS
            check.believed((i * stepS * 1000).toLong(), at((metres + noise.nextDouble(-3.0, 3.0) + if (i == jumpAt) 60 else 0) / 1000), told(i, speed))
        }
    }

    @Test
    fun `a speed far from the way is not believed, too high and too low`() {
        for (step in listOf(1.0, 2.0, 5.0)) {
            val steady = List(20) { 100 / 3.6 }
            assertEquals("180 for a car at 100, every $step s", List(19) { null }, drive(steady, step) { _, _ -> 180 / 3.6 }.drop(1))
        }
        assertEquals("0 for a car at 100", List(13) { null }, drive(List(20) { 100 / 3.6 }, 1.0) { _, _ -> 0.0 }.drop(7))
        assertNull("one wrong value", drive(List(20) { 25.0 }, 1.0) { i, speed -> if (i == 10) 50.0 else speed }[10])
    }

    @Test
    fun `what a car can do is believed`() {
        val steady = List(20) { 27.0 }
        val brakes = List(8) { 33.0 } + (1..4).map { 33.0 - it * 8 } + List(8) { 0.0 }
        val starts = List(5) { 0.0 } + (1..8).map { it * 4.0 } + List(8) { 32.0 }
        for (speeds in listOf(steady, brakes, starts)) for (step in listOf(1.0)) for (seed in 1..50)
            assertEquals("$speeds", speeds, drive(speeds, step, seed = seed) { _, speed -> speed })
        assertEquals("one place that jumped", steady, drive(steady, 1.0, jumpAt = 10) { _, speed -> speed })
        assertEquals("the end of a tunnel, 2 km further on", 0.0, SpeedCheck().run { believed(0, at(0.0), 27.0); believed(5_000, at(2.0), 0.0) }!!, 0.0)
        assertEquals("the first one, and one after a long pause", listOf(27.0, 0.0), SpeedCheck().run { listOf(believed(0, at(0.0), 27.0), believed(60_000, at(5.0), 0.0)) })
    }
}
