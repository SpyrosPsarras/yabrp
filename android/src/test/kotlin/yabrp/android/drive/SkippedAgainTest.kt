package yabrp.android.drive

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.Calls
import yabrp.android.MainThread
import yabrp.android.YabrpClient
import yabrp.android.json
import yabrp.android.network
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.encodePolyline
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The driver skips the charger at 40 km. The battery is low, so the next plan has it again, and it comes while the question for a new road
 * is still on its way.
 */
class SkippedAgainTest {
    private val main = MainThread()
    private val roads = CountDownLatch(1)
    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { call ->
            val body = call.requestBody.readBytes().decodeToString()
            val asks = call.requestURI.query.orEmpty()
            val plan = if ("replan" !in call.requestURI.path) null
                else if (asks.endsWith("why=replan")) json.decodeFromString<ReplanRequest>(body).let { back(kmOf(it.lat), it.batteryPercent) }
                else if ("why=low" in asks) null
                else null.also { roads.await(20, TimeUnit.SECONDS) }
            val text = (plan?.let { json.encodeToString(it) } ?: """{"code":"SOURCE_UNAVAILABLE","message":"x"}""").toByteArray()
            call.sendResponseHeaders(if (plan == null) 503 else 200, text.size.toLong())
            call.responseBody.use { it.write(text) }
        }
        start()
        network = Calls
    }

    @After
    fun close() { roads.countDown(); server.stop(0); threads.shutdown() }

    private fun back(km: Double, percent: Double): PlanResponse {
        val made = roadPlan(chargerKm = 4, endKm = 84, start = percent, fromKm = km)
        val stops = made.plan.stops.mapIndexed { i, stop -> if (i == 0) stop else at(if (i == 1) 40.0 else 120.0).let { stop.copy(lat = it.lat, lon = it.lon) } }
        return made.copy(id = "again", plan = made.plan.copy(polyline = encodePolyline(listOf(at(km), at(km + 0.5)) + (0..80).map { at(40.0 + it) }), stops = stops))
    }

    private fun drive() = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient("http://127.0.0.1:${server.address.port}", "") }, { "e-golf" }, {}) { utc }
    private var utc = 1_000.0

    /** True when the card was there on the way. */
    private fun LiveDrive.go(from: Double, to: Double): Boolean {
        var card = false
        for (i in 1..((to - from) * 20).toInt()) {
            utc += 2
            add(at(from + i * 0.05).let { LiveSample(utc, 30.0, speed = 90.0, lat = it.lat, lon = it.lon) })
            main.run()
            card = card || state.value.status?.passedChargeStop != null
        }
        return card
    }

    private fun again(skips: Boolean, restarts: Boolean = false): Boolean {
        var drive = drive()
        drive.start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
        assertTrue("the card is there", drive.go(35.0, 42.9))
        assertTrue("a new road is on its way", drive.state.value.rerouting)
        if (skips) {
            drive.goOnWithout()
            assertNull(drive.state.value.status!!.passedChargeStop)
        }
        drive.replan()
        main.until({ !drive.state.value.replanning }) { drive.state.value.copy(plan = null) }
        assertEquals("the new plan has it again", "again", drive.state.value.plan!!.id)
        if (restarts) drive.state.value.let { state ->
            val kept = json.encodeToString(KeptDrive(state.plan!!.id, 0, state.passed, state.status!!.visits, passedChargers = drive.passedChargers, skippedChargers = drive.skippedChargers))
            drive = drive()
            drive.start(state.plan!!, kept = json.decodeFromString<KeptDrive>(kept))
            assertNotNull(drive.state.value.plan)
        }
        return drive.go(42.9, 50.0)
    }

    @Test
    fun `the card does not come again for a skipped charger, whatever plan he drives`() = assertEquals(false, again(skips = true))

    @Test
    fun `nor after the app was ended`() = assertEquals(false, again(skips = true, restarts = true))

    @Test
    fun `without a tap on Skip it comes for the new plan too`() = assertEquals(true, again(skips = false))

    /** The next exit is 4 km further on, so the car is on this road for some time, also when the answer comes late. */
    private fun overTheExit(km: Double, percent: Double) = back(km, percent).run { copy(plan = plan.copy(polyline = encodePolyline(listOf(at(km), at(km + 4)) + (0..80).map { at(40.0 + it) }))) }

    /**
     * The server answers the question for a way back only when [late] says so. True when the phone drives back to the charger at 40 km then.
     * What the phone asks after that is in [next].
     */
    private fun backAfter(toKm: Double, next: MutableList<ReplanRequest>): Boolean {
        val answers = CountDownLatch(1)
        val late = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/") { call ->
                val body = call.requestBody.readBytes().decodeToString()
                val request = if ("why=past_charger" in call.requestURI.query.orEmpty()) json.decodeFromString<ReplanRequest>(body) else null
                val first = request != null && next.isEmpty()
                request?.let(next::add)
                if (first) answers.await(20, TimeUnit.SECONDS)
                val plan = if (request == null) null else if (first) overTheExit(kmOf(request.lat), request.batteryPercent) else roadPlan(chargerKm = 20, endKm = 77, start = request.batteryPercent, fromKm = kmOf(request.lat)).copy(id = "on")
                val text = (plan?.let { json.encodeToString(it) } ?: """{"code":"SOURCE_UNAVAILABLE","message":"x"}""").toByteArray()
                call.sendResponseHeaders(if (plan == null) 503 else 200, text.size.toLong())
                call.responseBody.use { it.write(text) }
            }
            start()
        }
        try {
            val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient("http://127.0.0.1:${late.address.port}", "") }, { "e-golf" }, {}) { utc }
            drive.start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
            drive.go(35.0, toKm)
            assertTrue("the way back is asked for", drive.state.value.rerouting)
            answers.countDown()
            main.until({ !drive.state.value.rerouting && drive.state.value.plan!!.id != "p1" }) { drive.state.value.copy(plan = null) }
            return drive.state.value.plan!!.id == "again"
        } finally {
            answers.countDown()
            late.stop(0)
        }
    }

    @Test
    fun `a way back that comes when the car is far past the charger is not taken, and the trip goes on without it`() {
        val asked = mutableListOf<ReplanRequest>()
        assertEquals(false, backAfter(42.9, asked))
        assertNull("nothing leads back any more", asked.last().via)
    }

    @Test
    fun `one that comes in time is taken`() = assertEquals(true, backAfter(40.9, mutableListOf()))
}
