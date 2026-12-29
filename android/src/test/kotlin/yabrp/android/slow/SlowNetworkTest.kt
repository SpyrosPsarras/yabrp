package yabrp.android.slow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.Calls
import yabrp.android.MainThread
import yabrp.android.YabrpClient
import yabrp.android.drive.DemoDrive
import yabrp.android.drive.DemoKind
import yabrp.android.drive.LiveDrive
import yabrp.android.drive.at
import yabrp.android.drive.kmOf
import yabrp.android.drive.roadPlan
import yabrp.android.network
import yabrp.shared.api.LiveSample
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.encodePolyline
import java.util.concurrent.CountDownLatch

/** The drive on a slow line, where answers take long and come in another order than they were asked. Short enough for CI. */
class SlowNetworkTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val main = MainThread()
    private var gates = mutableMapOf<String, CountDownLatch>()
    private fun gate(why: String) = synchronized(gates) { gates.getOrPut(why) { CountDownLatch(1) } }

    /** A new road 3 km east of the plan, from where the car asks. Each kind of question waits for its gate. */
    private val backend = Backend { asked ->
        val why = asked.line.substringAfter("why=", "").substringBefore(' ')
        if ("/replan" !in asked.line) return@Backend Reply(404, """{"code":"NOT_FOUND","message":"x"}""")
        main.wake()
        gate(why).await()
        val from = json.decodeFromString<ReplanRequest>(asked.body)
        val beside = encodePolyline(List(60) { at(kmOf(from.lat) - 1 + it, eastKm = 3.0) })
        Reply(200, json.encodeToString(roadPlan(chargerKm = 60, endKm = 120, start = from.batteryPercent, fromKm = kmOf(from.lat)).run { copy(id = "p-$why", plan = plan.copy(polyline = beside)) }))
    }
    private val line = Line(backend.port, Nets.N2)
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(line.url, "") }, { "e-golf" }, {}) { 5_000.0 }
    private val state get() = drive.state.value

    init {
        network = Calls
    }

    @After
    fun close() {
        gates.values.forEach { it.countDown() }
        line.close()
        backend.close()
    }

    private fun offRoad(fromKm: Double, utc: Double) {
        for (i in 0..2) drive.add(at(fromKm + i, eastKm = 3.0).let { LiveSample(utc + i * 5, 80.0, lat = it.lat, lon = it.lon) })
    }

    @Test
    fun `a new road that comes while the driver's replan is on its way does not block the next ones`() {
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        offRoad(21.0, 3_000.0)
        main.until({ state.rerouting && backend.asked.size == 1 }) { state }
        drive.replan()
        main.until({ backend.asked.size == 2 }) { state }
        gate("off_road").countDown()
        main.until({ state.plan?.id == "p-off_road" }) { state }
        gate("replan").countDown()
        main.idle()
        assertEquals("p-off_road", state.plan?.id)
        assertFalse("still planning: $state", state.replanning)
        // Replan works again.
        drive.replan()
        main.idle()
        assertTrue(backend.asked.count { "why=replan" in it.line } > 1)
    }
}
