package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import yabrp.android.YabrpClient
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import java.util.Locale
import java.util.concurrent.Executors

import kotlin.coroutines.ContinuationInterceptor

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

        val drive = LiveDrive(CoroutineScope(SupervisorJob() + coroutineContext[ContinuationInterceptor]!!), { client }, { "vw-e-golf-2019" }, {})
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

    /** At 5x, as in the demo: 8 seconds of the server are 40 seconds of the car. */
    @Test
    fun `replans while the car drives on`() = runBlocking {
        val url = System.getenv("YABRP_TEST_SERVER")
        assumeTrue("YABRP_TEST_SERVER is not set", url != null)
        val client = YabrpClient(url!!, "")
        val one = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val stops = listOf(Stop(59.9133, 10.739, "Oslo"), Stop(63.4305, 10.3951, "Trondheim"))
        val first = client.plan(PlanRequest(stops, 90.0, "vw-e-golf-2019"))
        assertEquals("${first.plan.reason}", PlanStatus.OK, first.plan.status)
        println("MOVING | at km | km/h | answer s | the car came m | first new or old turn in m | road stays the same for m | result")
        for (km in listOf(4, 12, 25, 40, 60, 75, 88, 91)) {
            val drive = LiveDrive(CoroutineScope(SupervisorJob() + one), { client }, { "vw-e-golf-2019" }, {})
            drive.start(first, demo = true)
            val car = DemoDrive(first.plan, DemoKind.NORMAL, System.currentTimeMillis() / 1000.0 - 6 * 3600, 1.0)
            suspend fun step() = withContext(one) { drive.add(car.next()!!) }
            while ((drive.state.value.status?.distanceM ?: 0.0) < km * 1000) step()
            val from = drive.state.value
            withContext(one) { drive.replan() }
            val since = System.nanoTime()
            while (drive.state.value.replanning) {
                step()
                delay(200)
            }
            val now = drive.state.value
            val seconds = (System.nanoTime() - since) / 1e9
            val new = now.plan!!.plan
            val turn = TurnGuide(new).at(now.position!!, 1.0).first
            val line = decodePolyline(new.polyline)
            val came = distanceM(from.position!!, now.position!!)
            println("MOVING | %d | %.0f | %.1f | %.0f | %.0f | %.0f | %s".format(Locale.ROOT, km, now.speedKmh, seconds, came, turn.metres, commonM(decodePolyline(first.plan.polyline), line), now.message))
            assertNotEquals("${now.message}", first.id, now.plan!!.id)
            assertTrue("the car is on the new road", line.nearest(now.position!!).distanceM < 30)
            assertTrue("the turn can still be made: $turn", turn.turn != null && turn.metres > now.speedKmh!! / 3.6 * 5)
            assertTrue("no gap in the line", line.zipWithNext(::distanceM).max() < 5_000)
            assertEquals(now.status!!.batteryPercent, now.status!!.expectedPercent, 3.0)
            // It goes on along the new road without being lost.
            withContext(one) { car.follow(new) }
            repeat(120) { step() }
            assertFalse(drive.state.value.status!!.offRoute)
            withContext(one) { drive.stop() }
        }
        one.close()
    }
}
