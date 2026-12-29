package yabrp.shared.live

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopVisit
import yabrp.shared.plan.Correction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Single cases that a review found. [RandomDrivesTest] checks the rules behind them. */
class ChargeStopRulesTest {
    private fun TripTracker.low() = status().notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }
    private fun TripTracker.feed(utc: Double, km: Double?, soc: Double?, speed: Double? = null, charging: Int? = null, parked: Int? = null) {
        val place = km?.let { at(it) }
        add(LiveSample(utc, soc, lat = place?.lat, lon = place?.lon, speed = speed, isCharging = charging, isParked = parked))
    }

    @Test
    fun `six percent warning survives waiting and leaving without charge`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 15.0)
        t.add(c.sample())
        c.drive(20.0)
        assertTrue(t.low())
        c.stand(3.0, 0.0)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
        assertTrue(t.low(), "${t.status()}")
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        c.drive(21.0)
        assertTrue(t.low(), "${t.status()}")
    }

    @Test
    fun `slow cumulative charge is detected`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        c.stand(40.0, -6.0)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
    }

    @Test
    fun `restart with wrong factor does not invent charge`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0), Correction(1.6, 1.0, 0.9), known = null)
        repeat(10) { t.feed(1000.0 + it * 5, 30.0 + it * .1, 55.0, 90.0) }
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    @Test
    fun `no gps at ninety does not prove standing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 20.0, 18.0, 90.0)
        repeat(40) { t.feed(1005.0 + it * 5, null, 18.0, 90.0) }
        assertEquals(StopVisit.OPEN, t.status().visits[1])
    }

    @Test
    fun `warning must not vanish for final five hundred metres`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p, known = mapOf(1 to StopVisit.SKIPPED))
        t.feed(1000.0, 59.0, 0.2, 90.0)
        assertTrue(t.low(), "before last 500m ${t.status()}")
        t.feed(1024.0, 59.6, 0.1, 90.0)
        assertTrue(t.low(), "in last 500m ${t.status()}")
    }

    @Test
    fun `late values from one charge cannot resolve next nearby visit`() {
        val base = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val second = at(20.8)
        val p = base.copy(stops = listOf(base.stops[0], base.stops[1], base.stops[1].copy(name = "Second", lat = second.lat, lon = second.lon, distanceM = 800.0), base.stops[2].copy(distanceM = 39_200.0)))
        val t = TripTracker(p)
        t.feed(1000.0, 19.0, 20.0, 90.0)
        t.feed(1040.0, 20.0, 20.0, 0.0, charging = 1)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
        // Only charger 1 was used. The battery report catches up after departure.
        t.feed(1045.0, 20.125, 20.0, 90.0)
        t.feed(1050.0, 20.250, 20.0, 90.0)
        t.feed(1055.0, 20.375, 20.0, 90.0)
        t.feed(1060.0, 20.500, 24.0, 90.0)
        t.feed(1065.0, 20.625, 26.0, 90.0)
        t.feed(1070.0, 20.750, 26.0, 90.0)
        t.feed(1075.0, 20.875, 26.0, 90.0)
        t.feed(1080.0, 21.0, 26.0, 90.0)
        assertEquals(StopVisit.OPEN, t.status().visits[2], "${t.status()}")
    }

    @Test
    fun `too short charge with fresh gps warns as soon as car leaves`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        c.stand(15.0, -10.0)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
        assertFalse(t.low())
        c.drive(20.5)
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        assertTrue(t.low(), "left half a kilometre ago with a short charge ${t.status()}")
    }

    @Test
    fun `leaving charger at ninety without gps must start low warning`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        assertFalse(t.low())
        c.stand(3.0, 0.0)
        assertFalse(t.low(), "new warnings deliberately wait at charger")
        repeat(36) { t.feed(c.utc + 5.0 * (it + 1), null, 18.0 - it * 0.05, 90.0) }
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        assertTrue(t.low(), "moving at 90 for three minutes ${t.status()}")
    }

    @Test
    fun `leaving charger at ninety with frozen gps must start low warning`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        c.stand(3.0, 0.0)
        repeat(36) { t.feed(c.utc + 5.0 * (it + 1), 20.0, 18.0 - it * 0.05, 90.0) }
        assertTrue(t.low(), "moving at 90 for three minutes ${t.status()}")
    }

    @Test
    fun `restoring states must recompute warning`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0), known = null)
        t.feed(1000.0, 19.9, 18.0, 90.0)
        assertFalse(t.low())
        t.take(mapOf(1 to StopVisit.UNSURE))
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        assertTrue(t.low(), "${t.status()}")
    }

    @Test
    fun `parked flag with high speed must not prove standing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 20.0, 18.0, speed = 90.0, parked = 1)
        assertEquals(StopVisit.OPEN, t.status().visits[1])
    }

    @Test
    fun `old status json without visits remains readable`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        val json = Json { ignoreUnknownKeys = true }
        val old = JsonObject(json.encodeToJsonElement(LiveStatus.serializer(), t.status()).jsonObject.filterKeys { it != "visits" })
        assertEquals(emptyMap(), json.decodeFromJsonElement(LiveStatus.serializer(), old).visits)
    }

    @Test
    fun `a no-charge answer is not asked again while continuing`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        t.feed(1000.0, 20.0, null)
        repeat(40) { t.feed(1005.0 + it * 5, 20.0, null) }
        t.feed(1210.0, 20.6, null)
        assertEquals(1, t.unseenCharge)
        t.answer(false)
        assertNull(t.unseenCharge)
        repeat(20) {
            t.feed(1215.0 + it * 5, 20.7 + it * .1, null, 60.0)
            assertNull(t.unseenCharge, "must ask once for this visit")
        }
    }

    @Test
    fun `the question stays while the car waits half a kilometre away`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        repeat(40) { t.feed(1000.0 + it * 5, 20.0, null) }
        t.feed(1205.0, 20.51, null)
        assertEquals(1, t.unseenCharge)
        t.feed(1210.0, 20.49, null)
        assertEquals(1, t.unseenCharge)
    }

    @Test
    fun `reading that starts late in a charge is believed at the second value`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 34.0))
        t.feed(1000.0, 20.0, 26.0, 0.0)
        t.feed(1010.0, 20.0, 62.0, 0.0, charging = 1)
        t.feed(1020.0, 20.0, 62.0, 0.0, charging = 1)
        assertEquals(62.0, t.status().batteryPercent, 0.1)
    }

    @Test
    fun `one wrong value during a charge is not believed`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 34.0))
        t.feed(1000.0, 19.9, 26.0, 60.0)
        t.feed(1010.0, 20.0, 26.0, 0.0, charging = 1)
        t.feed(1020.0, 20.0, 90.0, 0.0, charging = 1)
        t.feed(1030.0, 20.0, 26.0, 0.0, charging = 1)
        assertEquals(26.0, t.status().batteryPercent, 1.0)
    }

    @Test
    fun `old positions for ten kilometres teach nothing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0), known = mapOf(1 to StopVisit.SKIPPED))
        fun soc(km: Double) = 40.0 - km / 2
        repeat(200) { t.feed(1000.0 + it * 5, it * 0.125, soc(it * 0.125)) }
        val before = t.status().correction.driving
        // The phone repeats one position for 6 km, then it has none for 4 km.
        repeat(48) { t.feed(2000.0 + it * 5, 24.875, soc(24.875 + it * 0.125)) }
        repeat(32) { t.feed(2240.0 + it * 5, null, soc(30.875 + it * 0.125)) }
        repeat(8) { t.feed(2400.0 + it * 5, 34.875 + it * 0.125, soc(34.875 + it * 0.125)) }
        assertEquals(before, t.status().correction.driving, 0.03)
    }

    @Test
    fun `the first typed value of a tracker that starts on the way teaches nothing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0), known = mapOf(1 to StopVisit.SKIPPED))
        // The car left with 34 and not with the 40 of the plan.
        repeat(40) { t.feed(1000.0 + it * 5, 30.0 + it * 0.125, null, 90.0) }
        t.add(LiveSample(1200.0, 16.5, source = "manual"))
        assertEquals(1.0, t.status().correction.driving, 0.001)
    }

    @Test
    fun `a typed value without a position teaches nothing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0), known = mapOf(1 to StopVisit.SKIPPED))
        repeat(80) { t.feed(1000.0 + it * 5, it * 0.125, null, 90.0) }
        // 6 km later
        t.add(LiveSample(1635.0, 32.0, source = "manual"))
        assertEquals(1.0, t.status().correction.driving, 0.001)
    }
}
