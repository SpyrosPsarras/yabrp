package yabrp.shared.live

import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** After a missed exit: 8 km on, round, and back on the other side of the same road. The way back passes the car near its end. */
class StartOfPlanTest {
    private fun back(km: Double) = at(km, 0.02)
    private val plan = plan(chargerKm = 12, endKm = 20, start = 40.0).let { plan ->
        fun place(i: Int, at: LatLon) = plan.stops[i].copy(lat = at.lat, lon = at.lon)
        plan.copy(polyline = encodePolyline(listOf(at(0.0), at(8.0), back(8.0), back(-4.0))), stops = listOf(plan.stops[0], place(1, back(4.0)), place(2, back(-4.0))))
    }

    /** Drives north at 90 km/h with a position each 5 seconds. The first one is at [fromKm] of the plan. */
    private fun follow(fromKm: Double) {
        val t = TripTracker(plan)
        repeat(30) {
            val km = fromKm + it * 0.125
            val place = at(km)
            t.add(LiveSample(1000.0 + it * 5, 40.0 - (km - fromKm) / 2, lat = place.lat, lon = place.lon + if (it % 2 == 0) 0.0002 else -0.0001, speed = 90.0))
            val status = t.status()
            assertEquals(maxOf(0.0, km), status.distanceM / 1000, 0.15, "at $km km")
            assertEquals(StopVisit.OPEN, status.visits[1], "at $km km")
            assertTrue(!status.pastChargeStop && !status.offRoute && status.notices.none { n -> n.kind == NoticeKind.LOW_ARRIVAL }, "at $km km $status")
        }
    }

    @Test
    fun `a plan that starts at the car begins at its beginning`() = follow(0.0)

    @Test
    fun `so does one that starts where the car is 20 seconds later`() = follow(-0.5)

    @Test
    fun `and one that starts farther ahead`() = follow(-1.5)

    @Test
    fun `and one whose answer took long`() = follow(0.7)

    @Test
    fun `a phone that comes back near the end finds its place there`() {
        val t = TripTracker(plan)
        repeat(12) { i -> back(1.0 - i * 0.125).let { t.add(LiveSample(1000.0 + i * 5, 32.0, lat = it.lat, lon = it.lon, speed = 90.0)) } }
        assertEquals(15.4, t.status().distanceM / 1000, 1.0)
    }

    /** Seed 83374: no position for minutes after the new plan, and then the car waits. */
    @Test
    fun `a car that is found long after the start is where it is seen`() {
        val t = TripTracker(plan)
        t.add(LiveSample(1000.0, 40.0))
        repeat(12) { i -> back(-0.8).let { t.add(LiveSample(1900.0 + i * 5, 31.0, lat = it.lat, lon = it.lon, speed = 0.0)) } }
        assertEquals(16.8, t.status().distanceM / 1000, 0.3)
    }
}
