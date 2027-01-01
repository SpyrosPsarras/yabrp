package yabrp.android.drive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopForecast
import yabrp.shared.plan.Correction
import yabrp.shared.plan.StopKind
import yabrp.shared.api.StopVisit

/** The short Ignore of a low battery, rule by rule (review A, V2). */
class HeldLowTest {
    private val place = { stop: Int? -> listOf("Start", "Charger A", "End").getOrNull(stop ?: -1) }

    private fun notice(kind: NoticeKind = NoticeKind.LOW_ARRIVAL, since: Double = 1_000.0, stop: Int = 1) = Notice(kind, since, stop, 8.0, 17.0, 10.0, text = "low")

    private fun status(arrival: Double = 8.0, lowest: Double = arrival, battery: Double = 50.0, vararg notices: Notice = arrayOf(notice()), charged: Boolean = false) = LiveStatus(
        utc = 1_000.0, batteryPercent = battery, batteryLive = true, batteryAgeS = 0, expectedPercent = 50.0, distanceM = 60_000.0, offRoute = false,
        correction = Correction(), stops = listOf(StopForecast(1, StopKind.CHARGER, "Charger A", 40_000.0, arrival, 17.0, 10.0, lowest), StopForecast(2, StopKind.DESTINATION, "End", 90_000.0, 40.0, 40.0, 10.0, 40.0)),
        why = null, notices = notices.toList(), replan = false, visits = if (charged) mapOf(0 to StopVisit.CHARGED) else emptyMap(),
    )

    private val tap = status()
    private val held = HeldLow.of(notice(), tap, 1_000.0, 0.0, 0, place)!!

    private fun lasts(now: LiveStatus, seconds: Double = 60.0, metres: Double = 1_000.0, charges: Int = 0) = held.next(now, 1_000.0 + seconds, metres, charges, place) != null

    @Test
    fun `the same stop under another start, kind low at the tap, not worse, is held`() {
        val again = notice(since = 1_060.0)
        assertTrue(held.holds(again, status(7.0, notices = arrayOf(again)), place))
        assertTrue(lasts(status(7.0, notices = arrayOf(again))))
    }

    @Test
    fun `another stop is not held`() {
        val end = notice(stop = 2)
        assertFalse(held.holds(end, status(notices = arrayOf(end)), place))
    }

    @Test
    fun `a kind that was not low at the tap is not held`() {
        val way = notice(NoticeKind.LOW_ON_THE_WAY)
        assertFalse(held.holds(way, status(notices = arrayOf(way)), place))
        val both = HeldLow.of(notice(), status(notices = arrayOf(notice(), way)), 1_000.0, 0.0, 0, place)!!
        assertTrue("it was low at the tap too", both.holds(way, status(notices = arrayOf(way)), place))
    }

    @Test
    fun `2 points worse at the arrival or at the lowest point ends it, for good`() {
        assertFalse(held.holds(notice(), status(5.9), place))
        assertFalse(held.holds(notice(), status(8.0, lowest = 5.9), place))
        assertFalse(lasts(status(5.9)))
        assertTrue(lasts(status(6.1)))
    }

    @Test
    fun `5 minutes, 5 km, a charge or 3 points more battery end it`() {
        assertFalse(lasts(tap, seconds = 301.0))
        assertFalse(lasts(tap, metres = 5_001.0))
        assertFalse(lasts(tap, charges = 1))
        assertFalse(lasts(status(battery = 53.0)))
        assertTrue(lasts(status(battery = 52.9)))
        assertTrue(lasts(tap, seconds = 299.0, metres = 4_999.0))
    }

    @Test
    fun `only a low battery is held`() {
        assertNull(HeldLow.of(notice(NoticeKind.SURPLUS), tap, 1_000.0, 0.0, 0, place))
        assertNotNull(HeldLow.of(notice(NoticeKind.LOW_ON_THE_WAY), status(notices = arrayOf(notice(NoticeKind.LOW_ON_THE_WAY))), 1_000.0, 0.0, 0, place))
    }
}
