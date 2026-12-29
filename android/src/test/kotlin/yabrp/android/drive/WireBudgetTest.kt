package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a drive may cost the mobile data and the radio of a phone (docs/measuring.md). The bytes of one call are in the WireBudgetTest of the server. */
class WireBudgetTest {
    @Test
    fun `the samples of a drive go out at most 120 times an hour, with at most 6 positions each`() {
        assertTrue("calls an hour", 3_600_000 / FLUSH_MS <= 120)
        assertTrue("positions a call", FLUSH_MS / EVERY_MS <= 6)
    }

    @Test
    fun `a battery test needs longer for a small current and a coarse counter`() {
        // 1 mAh steps at 300 mA, the screen on: 16 minutes. At 20 mA, the screen off: 4 hours.
        assertEquals(16.0, neededMinutes(1_000, 300.0), 0.01)
        assertEquals(240.0, neededMinutes(1_000, 20.0), 0.01)
    }
}
