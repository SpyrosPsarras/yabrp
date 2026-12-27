package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import yabrp.android.obd.DongleState
import yabrp.android.obd.StopReason
import yabrp.shared.api.LiveSample

class OneMoreTryTest {
    private val oneMore = OneMoreTry()
    private fun fix(km: Double) = at(km).let { LiveSample(1.0, lat = it.lat, lon = it.lon) }

    /** How often it tries while the car drives from km to km. */
    private fun drive(state: DongleState, from: Double, to: Double) = generateSequence(from) { it + 0.1 }.takeWhile { it <= to }.count { oneMore.now(state, fix(it)) }
    private fun held(reason: StopReason = StopReason.UNREACHABLE) = DongleState.Stopped(reason)

    @Test
    fun `it tries once after 1 km when the dongle was held`() {
        for (reason in listOf(StopReason.UNREACHABLE, StopReason.OTHER_DEVICE)) {
            val oneMore = OneMoreTry()
            val state = held(reason)
            assertEquals(0, (0..9).count { oneMore.now(state, fix(it * 0.1)) })
            assertEquals(1, (10..12).count { oneMore.now(state, fix(it * 0.1)) })
        }
    }

    @Test
    fun `when that try fails too, it gives up`() {
        assertEquals(1, drive(held(), 0.0, 1.5))
        assertEquals(0, drive(DongleState.Checking, 1.5, 1.6))
        assertEquals(0, drive(held(), 1.6, 50.0))
    }

    @Test
    fun `after the dongle worked, the next place gets a try of its own`() {
        assertEquals(1, drive(held(), 0.0, 1.5))
        assertEquals(0, drive(DongleState.Reading, 1.5, 30.0))
        assertEquals(1, drive(held(StopReason.OTHER_DEVICE), 30.0, 33.0))
    }

    @Test
    fun `a car that is off, charging or stopped by the driver gets no try`() {
        for (reason in StopReason.entries - StopReason.UNREACHABLE - StopReason.OTHER_DEVICE) assertEquals(reason.name, 0, drive(held(reason), 0.0, 5.0))
    }

    @Test
    fun `GPS that swings in a garage is not driving`() {
        val state = held()
        repeat(2_000) { assertFalse(oneMore.now(state, fix(if (it % 2 == 0) 0.0 else 0.015))) }
    }
}
