package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.R
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.LatLon
import yabrp.shared.plan.SpeedCamera
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.Turn

class CamerasTest {
    /** Cameras at 60 km and just before the charger at 100 km. */
    private val plan = roadPlan().run { copy(plan = plan.copy(cameras = listOf(60_000.0, 99_600.0).map { SpeedCamera(it, at(it / 1000).lat, at(it / 1000).lon) })) }

    private fun state(km: Double, plan: PlanResponse = this.plan): DriveState {
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        val demo = DemoDrive(plan.plan, DemoKind.NORMAL, 1_000.0)
        var here: LatLon? = null
        while (tracker.distanceM < km * 1000) demo.next()!!.let { tracker.add(it); here = LatLon(it.lat!!, it.lon!!) }
        return DriveState(plan, status = tracker.status(), position = here)
    }

    @Test
    fun `the sign comes 500 m before a camera, with one sound, and goes when the car is past it`() {
        val watch = CameraWatch(plan.plan)
        assertNull(watch.at(state(59.0), null))
        val near = state(59.7)
        val ahead = watch.at(near, null)!!
        assertEquals(60_000 - near.status!!.distanceM, ahead.metres, 1.0)
        assertTrue(ahead.sound)
        assertFalse("one sound for each camera", watch.at(near, null)!!.sound)
        assertNull(watch.at(state(60.2), null))
        val pins = driveScene(near.copy(speedKmh = 80.0), camera = ahead.camera).pins
        assertEquals(1, pins.count { it.icon == R.drawable.ic_cctv })
    }

    @Test
    fun `a turn, a charger and a battery warning come first`() {
        val near = state(59.7)
        assertNull(CameraWatch(plan.plan).at(near, NextTurn(Turn(61_000.0, "Turn right", "turn", "right"), 1_000.0)))
        assertTrue("a turn far away does not count", CameraWatch(plan.plan).at(near, NextTurn(Turn(70_000.0, "Turn right", "turn", "right"), 10_000.0)) != null)
        assertNull(CameraWatch(plan.plan).at(near.copy(notice = Notice(NoticeKind.LOW_ARRIVAL, 1.0, 1, text = "Low")), null))
        assertNull("the camera before the charger", CameraWatch(plan.plan).at(state(99.3), null))
    }

    /** A guessed part of a road has 1.4 times the metres of its line. Here 2 km more, long after the camera. */
    @Test
    fun `the sign is at its place, also when another part of the road has more metres than its line`() {
        val profile = plan.plan.profile!!
        var passed = 0
        val longer = profile.copy(distanceM = profile.distanceM.map { m -> passed += m; if (passed in 90_001..92_000) m * 2 else m })
        val extra = (longer.distanceM.sum() - profile.distanceM.sum()).toDouble()
        val trip = plan.copy(plan = plan.plan.copy(profile = longer, stops = plan.plan.stops.map { if (it.kind == StopKind.CHARGER) it.copy(distanceM = it.distanceM + extra) else it }))
        val before = state(59.7, trip)
        assertEquals(60_000 - before.status!!.distanceM, CameraWatch(trip.plan).at(before, null)!!.metres, 5.0)
        assertNull("the car is past it", CameraWatch(trip.plan).at(state(60.3, trip), null))
    }

    @Test
    fun `a car beside the planned road gets no camera of it`() {
        val near = state(59.7)
        fun beside(metres: Double) = near.copy(position = near.position!!.let { LatLon(it.lat, it.lon + metres / 111_195 / kotlin.math.cos(Math.toRadians(it.lat))) })
        for (metres in listOf(60.0, 400.0)) {
            // Also when Google or another app gives the turns, and yabrp has none.
            for (turn in listOf(null, NextTurn(null, metres))) assertNull("$metres m", CameraWatch(plan.plan).at(beside(metres), turn))
        }
        assertTrue("GPS is never exact", CameraWatch(plan.plan).at(beside(25.0), null) != null)
        assertNull("nobody knows where the car is", CameraWatch(plan.plan).at(near.copy(position = null), null))
    }
}
