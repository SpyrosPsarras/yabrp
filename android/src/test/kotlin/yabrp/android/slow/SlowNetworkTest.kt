package yabrp.android.slow

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import yabrp.android.networkChanged
import yabrp.android.slowNetwork
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanWhy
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
        onAsked()
        main.wake()
        gate(why).await()
        val from = json.decodeFromString<ReplanRequest>(asked.body)
        val beside = encodePolyline(List(60) { at(kmOf(from.lat) - 1 + it, eastKm = 3.0) })
        Reply(200, json.encodeToString(roadPlan(chargerKm = 60, endKm = 120, start = from.batteryPercent, fromKm = kmOf(from.lat)).run { copy(id = "p-$why", plan = plan.copy(polyline = beside)) }))
    }
    private var onAsked = {}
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

    /** N5: the answer is on its way when the phone moves to another network, and the old connection goes silent without a reset. */
    @Test
    fun `a new road after a missed turn comes at once when the phone changes its network`() {
        gate("off_road").countDown()
        networkChanged("network A")
        onAsked = {
            onAsked = {}
            line.move(Nets.N2)
            networkChanged("network B")
        }
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        offRoad(21.0, 3_000.0)
        // Without the change of network this waits for the read timeout of 180 s, and fails after the 120 s of MainThread.
        main.until({ state.plan?.id == "p-off_road" }) { state }
        assertEquals(2, backend.asked.count { "off_road" in it.line })
        assertEquals(0, state.noRoad)
        networkChanged(null)
    }

    /** One fast answer must not make the next new plan begin so close that a slow line brings it too late. */
    @Test
    fun `after a fast answer the next new plan still begins far enough ahead`() {
        gate("replan").countDown()
        drive.start(roadPlan())
        for (i in 0..12) drive.add(at(10.0 + i * 0.139).let { LiveSample(3_000.0 + i * 5, 80.0, speed = 100.0, lat = it.lat, lon = it.lon) })
        drive.replan()
        main.idle()
        drive.add(at(12.0).let { LiveSample(3_070.0, 80.0, speed = 100.0, lat = it.lat, lon = it.lon) })
        drive.replan()
        main.idle()
        val ahead = backend.asked.filter { "why=replan" in it.line }.map { json.decodeFromString<ReplanRequest>(it.body).aheadM }
        // 29 s at 100 km/h, as before the first answer. A lead learned from that instant answer would be 20 s, 556 m.
        assertTrue("$ahead", ahead.size >= 2 && ahead.last() >= 800.0)
    }

    /** The app drops a plan that a newer one replaced. Its download must not go on and take the slow line from the new one. */
    @Test
    fun `a dropped plan lets go of the line`() {
        val client = YabrpClient(line.url, "")
        val job = CoroutineScope(SupervisorJob() + main).launch { runCatching { client.replan("p1", ReplanRequest(60.0, 10.0, 80.0), PlanWhy.REPLAN) } }
        main.until({ backend.asked.isNotEmpty() }) { backend.asked }
        assertTrue(line.links.any { it.open })
        job.cancel()
        // The server still holds its answer. Without a disconnect the connection waits for it.
        val closed = (1..300).any { main.run(); Thread.sleep(100); line.links.none { it.open } }
        gate("replan").countDown()
        assertTrue("the dropped call still holds its connection", closed)
    }

    /** The drive goes on with what it has, and a small sign says why nothing new comes. */
    @Test
    fun `a call that waits long shows the slow sign, and its answer ends it`() {
        val client = YabrpClient(line.url, "")
        runBlocking {
            val call = CoroutineScope(Dispatchers.IO).async { runCatching { client.replan("p1", ReplanRequest(60.0, 10.0, 80.0), PlanWhy.REPLAN) } }
            withTimeout(60_000) { slowNetwork.first { it } }
            gate("replan").countDown()
            assertTrue(call.await().isSuccess)
            withTimeout(60_000) { slowNetwork.first { !it } }
        }
    }
}
