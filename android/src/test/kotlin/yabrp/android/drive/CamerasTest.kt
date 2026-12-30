package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.R
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.plan.SpeedCamera
import yabrp.shared.plan.Turn

class CamerasTest {
    /** Cameras at 60 km and just before the charger at 100 km. */
    private val plan = roadPlan().run { copy(plan = plan.copy(cameras = listOf(60_000.0, 99_600.0).map { SpeedCamera(it, at(it / 1000).lat, at(it / 1000).lon) })) }

    private fun state(km: Double): DriveState {
        val tracker = yabrp.shared.live.TripTracker(plan.plan)
        val demo = DemoDrive(plan.plan, DemoKind.NORMAL, 1_000.0)
        while (tracker.distanceM < km * 1000) tracker.add(demo.next()!!)
        return DriveState(plan, status = tracker.status())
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
}
