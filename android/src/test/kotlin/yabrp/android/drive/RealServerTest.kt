package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import yabrp.android.YabrpClient
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop

/** The phone's drive against a real yabrp server. docs/development.md says how to run it. */
class RealServerTest {
    @Test
    fun `a drive with 25 percent more use, a replan and the end`() = runBlocking {
        val url = System.getenv("YABRP_TEST_SERVER")
        assumeTrue("YABRP_TEST_SERVER is not set", url != null)
        val client = YabrpClient(url!!, "")
        val stops = listOf(Stop(59.9111, 10.7528, "Oslo"), Stop(61.1151, 10.4663, "Lillehammer"))
        val first = client.plan(PlanRequest(stops, 80.0, "vw-e-golf-2019"))
        assertEquals("${first.plan.reason}", PlanStatus.OK, first.plan.status)
        println("plan: " + first.plan.stops.joinToString { "${it.name} ${it.distanceM.toInt() / 1000} km ${it.arrivalPercent?.toInt()}%" })

        val drive = LiveDrive(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), { client }, { "vw-e-golf-2019" }, {})
        drive.start(first)
        // The server refuses samples from the future, so the car started some hours ago.
        val car = DemoDrive(first.plan, DemoKind.MORE_USE, System.currentTimeMillis() / 1000.0 - 6 * 3600)
        var samples = 0
        while (drive.state.value.notice == null) {
            drive.add(car.next() ?: break)
            if (++samples % 6 == 0) drive.flush()
        }
        val here = drive.state.value
        println("km ${here.status!!.distanceM.toInt() / 1000}, ${here.status!!.batteryPercent}%, ${here.reason}: ${here.notice?.text}")
        assertTrue(here.notice != null)
        assertTrue(here.status!!.correction.driving > 1.05)

        drive.replan()
        val new = withTimeout(120_000) { drive.state.first { !it.replanning } }
        println(new.message)
        assertNotEquals(first.id, new.plan!!.id)
        assertEquals("Lillehammer", new.plan!!.plan.stops.last().name)
        assertNull(new.notice)
        assertEquals(here.status!!.batteryPercent, new.status!!.batteryPercent, 1.0)

        car.follow(new.plan!!.plan)
        repeat(60) { drive.add(car.next()!!) }
        assertTrue(drive.state.value.status!!.distanceM > 3_000)
        drive.stop()
    }
}
