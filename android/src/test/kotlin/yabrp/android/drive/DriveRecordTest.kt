package yabrp.android.drive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.againstPlan
import yabrp.android.againstText
import yabrp.android.signed
import yabrp.shared.api.PlanResponse
import yabrp.shared.live.TripTracker

class DriveRecordTest {
    private var ms = 1_000_000L
    private val recorder = DriveRecorder { ms }

    /** Drives [plan] up to [km], and writes it down like the app. */
    private fun drive(plan: PlanResponse, km: Double, demo: Boolean = false): DriveState {
        val tracker = TripTracker(plan.plan)
        val car = DemoDrive(plan.plan, DemoKind.NORMAL, 1_000.0)
        var state = DriveState(plan, demo)
        while (tracker.distanceM < km * 1000) {
            val sample = car.next() ?: break
            tracker.add(sample)
            ms += 5_000
            state = state.copy(status = tracker.status(), speedKmh = sample.speed)
            recorder.add(state)
        }
        return state
    }

    @Test
    fun `a drive with a charge stop`() {
        val end = drive(roadPlan(chargerKm = 100, endKm = 180), 179.5)
        val record = recorder.finish()!!
        assertEquals("Start", record.from)
        assertEquals("End", record.to)
        assertEquals(179_500.0, record.metres, 500.0)
        assertEquals(90.0, record.startPercent, 1.0)
        val charge = record.charges.single()
        assertEquals("Charger A", charge.name)
        assertEquals(80.0, charge.toPercent, 2.0)
        // The road takes 0.47% for each km.
        assertEquals(180 * 0.46875, record.usedKwh / record.batteryKwh * 100, 3.0)
        assertTrue(record.live)
        assertTrue("${record.points.size}", record.points.size in 30..130)
        assertEquals(record.points.map { it.metres }.sorted(), record.points.map { it.metres })
        assertEquals(record.points.size + 1, csv(record).lines().size)
        // What the plan expected, for the line of the plan in the history.
        assertEquals(90.0, record.points.first().expected!!, 1.0)
        assertEquals(end.status!!.expectedPercent, record.points.last().expected!!, 1e-9)
        assertNull("the next drive starts empty", recorder.finish())
    }

    @Test
    fun `the end against the plan`() {
        fun record(vararg points: DrivePoint) = DriveRecord(0, 1, "A", "B", 1_000.0, 90.0, 80.0, batteryKwh = 32.0, live = true, points = points.toList())
        assertNull(againstPlan(record(DrivePoint(0, 0.0, 90.0))))
        val below = againstPlan(record(DrivePoint(0, 0.0, 90.0, expected = 90.0), DrivePoint(1, 1_000.0, 80.0, expected = 83.2)))!!
        assertEquals("−3%" to "At the end 3 points below the plan", signed(below) to againstText(below))
        val above = againstPlan(record(DrivePoint(1, 1_000.0, 80.0, expected = 79.0)))!!
        assertEquals("+1%" to "At the end 1 point above the plan", signed(above) to againstText(above))
    }

    @Test
    fun `a new plan on the way goes on with the same drive`() {
        drive(roadPlan(), 50.0)
        drive(roadPlan(start = 66.0).copy(id = "p2"), 20.0)
        assertEquals(70_000.0, recorder.finish()!!.metres, 500.0)
    }

    @Test
    fun `a demo and a drive around the car park leave nothing`() {
        drive(roadPlan(), 20.0, demo = true)
        assertNull(recorder.finish())
        drive(roadPlan(), 0.5)
        assertNull(recorder.finish())
    }
}
