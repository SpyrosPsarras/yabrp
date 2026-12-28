package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Test
import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason
import yabrp.shared.api.LiveSample

/** A wrong true here sends a request to a car that may be parked, locked and charging, and its alarm can go off. */
class OneMoreTryTest {
    private var oneMore = OneMoreTry()
    private var utc = 1_000.0
    private fun held(reason: StopReason = StopReason.UNREACHABLE) = DongleState.Stopped(reason)

    private fun fix(state: DongleState, km: Double, kmh: Double?, accuracy: Float? = 8f, after: Double = 5.0): Boolean {
        utc += after
        return at(km).let { oneMore.now(state, LiveSample(utc, speed = kmh, lat = it.lat, lon = it.lon), accuracy) }
    }

    /** How often it tries while the car drives from km to km at 72 km/h, with a fix every 5 seconds. */
    private fun drive(state: DongleState, from: Double, to: Double, kmh: Double? = 72.0, accuracy: Float? = 8f) =
        generateSequence(from) { it + 0.1 }.takeWhile { it <= to + 1e-9 }.count { fix(state, it, kmh, accuracy) }

    @Test
    fun `it tries once, 1 km away, when the dongle was held`() {
        for (reason in listOf(StopReason.UNREACHABLE, StopReason.OTHER_DEVICE)) {
            oneMore = OneMoreTry()
            val state = held(reason)
            assertEquals(0, drive(state, 0.0, 0.9))
            assertEquals(1, drive(state, 1.0, 1.4))
        }
    }

    @Test
    fun `when that try fails too, it gives up`() {
        assertEquals(1, drive(held(), 0.0, 1.5))
        assertEquals(0, drive(DongleState.Checking, 1.6, 1.7))
        assertEquals(0, drive(held(), 1.8, 50.0))
    }

    @Test
    fun `after the dongle worked, the next place gets a try of its own`() {
        assertEquals(1, drive(held(), 0.0, 1.5))
        assertEquals(0, drive(DongleState.Reading, 1.6, 30.0))
        assertEquals(1, drive(held(StopReason.OTHER_DEVICE), 30.0, 33.0))
    }

    @Test
    fun `a car that is off, charging or stopped by the driver gets no try`() {
        for (reason in StopReason.entries - StopReason.UNREACHABLE - StopReason.OTHER_DEVICE) assertEquals(reason.name, 0, drive(held(reason), 0.0, 5.0))
    }

    @Test
    fun `GPS that wanders next to a parked car is not driving`() {
        for (swing in listOf(0.015, 0.034, 0.1, 0.4, 1.5)) for (kmh in listOf(0.0, null, 40.0)) {
            oneMore = OneMoreTry()
            val state = held()
            assertEquals("$swing km, $kmh km/h", 0, (0 until 500).count { fix(state, if (it % 2 == 0) 0.0 else swing, kmh) })
        }
    }

    @Test
    fun `one jump to another place, and a drift without speed, are not driving`() {
        val state = held()
        assertEquals(0, (0 until 50).count { fix(state, 0.0, 0.0) })
        assertEquals("a position that jumps 3 km and stays there", 0, (0 until 50).count { fix(state, 3.0, 0.0) })
        assertEquals("a slow drift", 0, (0 until 500).count { fix(state, 3.0 + it * 0.01, 0.0) })
    }

    @Test
    fun `bad or missing accuracy, no speed, and holes between the fixes do not count`() {
        assertEquals(0, drive(held(), 0.0, 5.0, accuracy = 150f))
        assertEquals(0, drive(held(), 0.0, 5.0, accuracy = null))
        assertEquals(0, drive(held(), 0.0, 5.0, kmh = null))
        val state = held()
        assertEquals("one fix a minute", 0, (0 until 30).count { fix(state, it * 1.0, 60.0, after = 60.0) })
    }

    @Test
    fun `a car that has just parked gets no try, also when it is far away`() {
        val state = held()
        assertEquals(0, drive(state, 0.0, 0.9))
        // The last hundred metres are slow, and then it stands.
        assertEquals(0, (1..40).count { fix(state, 0.9 + minOf(it, 20) * 0.006, if (it < 20) 4.0 else 0.0) })
    }
}
