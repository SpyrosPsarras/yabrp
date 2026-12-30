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
import yabrp.android.waitingLong
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.encodePolyline
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** The drive on a slow line, where answers take long and come in another order than they were asked. Short enough for CI. */
class SlowNetworkTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val main = MainThread()
    private var gates = mutableMapOf<String, CountDownLatch>()
    /** New roads and Replan wait for their gate. Anything else, such as a question about a low battery, gets its answer at once. */
    private fun gate(why: String) = synchronized(gates) { gates.getOrPut(why) { CountDownLatch(if (why == "off_road" || why == "replan") 1 else 0) } }

    /** A new road 3 km east of the plan, from where the car asks. Each kind of question waits for its gate. */
    private val backend = Backend { asked ->
        val why = asked.line.substringAfter("why=", "").substringBefore(' ')
        if ("/replan" !in asked.line) return@Backend Reply(404, """{"code":"NOT_FOUND","message":"x"}""")
        onAsked()
        main.wake()
        gate(why).await()
        val from = json.decodeFromString<ReplanRequest>(asked.body)
        val beside = encodePolyline(road(from))
        Reply(200, json.encodeToString(roadPlan(chargerKm = 60, endKm = 120, start = from.batteryPercent, fromKm = kmOf(from.lat)).run { copy(id = "p-$why", plan = plan.copy(polyline = beside)) }))
    }
    private var onAsked = {}

    /** The road of each new plan: here a road 3 km east of the plan, from 1 km behind where the car asks, to the north. */
    private var road: (ReplanRequest) -> List<yabrp.shared.geo.LatLon> = { from -> List(60) { at(kmOf(from.lat) - 1 + it, eastKm = 3.0) } }

    /** How far east of the road of the plan a place is. */
    private fun eastKmOf(lon: Double) = (lon - 10) * 111.19492664455873 / 2
    private val line = Line(backend.port, Nets.N2)
    /** Where the app sends its calls. A closed port is a phone without any network. */
    private var url = line.url
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, {}) { 5_000.0 }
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
        // Calls that other tests left waiting count too, so this one counts its own.
        val before = waitingLong.value
        runBlocking {
            val call = CoroutineScope(Dispatchers.IO).async { runCatching { client.replan("p1", ReplanRequest(60.0, 10.0, 80.0), PlanWhy.REPLAN) } }
            withTimeout(60_000) { waitingLong.first { it > before } }
            assertTrue(slowNetwork.first())
            gate("replan").countDown()
            assertTrue(call.await().isSuccess)
            withTimeout(60_000) { waitingLong.first { it <= before } }
        }
    }

    private val offRoad get() = backend.asked.count { "why=off_road" in it.line }

    /** On N3 the car takes a side road at km 20, a real road to the east. The new road begins where the car asks and goes on along it. */
    @Test
    fun `a missed turn onto a real road on N3 gets its new road at once`() {
        line.net = Nets.N3
        gate("off_road").countDown()
        road = { from -> List(40) { at(kmOf(from.lat), eastKm = eastKmOf(from.lon) + it * 0.25) } }
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        var i = 0
        while (state.plan?.id != "p-off_road" && i < 40) {
            drive.add(at(20.0, eastKm = 0.139 * ++i).let { LiveSample(3_000.0 + i * 5, 80.0, speed = 100.0, lat = it.lat, lon = it.lon) })
            main.idle()
        }
        assertEquals("p-off_road", state.plan?.id)
        assertTrue("$offRoad questions", offRoad <= 2)
    }

    /**
     * The car drives across a field, beside any road, so the new road from there does not fit. Then it reaches that road. It asks again
     * at once, and not after the rest of the pause.
     */
    @Test
    fun `after the field the car asks again as soon as it is on the road that did not fit`() {
        gate("off_road").countDown()
        val reached = fieldThenRoad()
        assertEquals("p-off_road", state.plan?.id)
        assertTrue("the new road came ${adoptedAt - reached} s after the car reached it", adoptedAt - reached <= 15)
    }

    private var adoptedAt = Double.MAX_VALUE

    /** North-east across a field to the road 3 km east, then north on it. The time at which the car reached the road. */
    private fun fieldThenRoad(): Double {
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        var utc = 3_000.0
        var reached = Double.MAX_VALUE
        for (i in 1..80) {
            utc += 5
            val east = minOf(3.0, i * 0.098)
            if (east >= 3.0 && reached == Double.MAX_VALUE) reached = utc
            val north = 20 + i * if (east < 3.0) 0.098 else 0.139
            drive.add(at(north, eastKm = east).let { LiveSample(utc, 80.0, speed = 100.0, lat = it.lat, lon = it.lon) })
            main.idle()
            if (state.plan?.id == "p-off_road") {
                adoptedAt = utc
                break
            }
        }
        return reached
    }

    /** A detour beside any road for 20 minutes at [kmh]: how many new roads it asks for. None ever fits, because each lies 20 km east of the car. */
    private fun fieldQuestions(kmh: Double): Int {
        gate("off_road").countDown()
        road = { from -> List(60) { at(kmOf(from.lat) - 1 + it, eastKm = eastKmOf(from.lon) + 20) } }
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        val stepKm = kmh / 3.6 * 5 / 1000 / Math.sqrt(2.0)
        for (i in 1..240) {
            drive.add(at(20 + i * stepKm, eastKm = i * stepKm).let { LiveSample(3_000.0 + i * 5, 80.0, speed = kmh, lat = it.lat, lon = it.lon) })
            main.idle()
        }
        println("SLOW-COUNT field at $kmh km/h: $offRoad questions at east km " + backend.asked.filter { "why=off_road" in it.line }.map { "%.1f".format(eastKmOf(json.decodeFromString<ReplanRequest>(it.body).lon)) })
        return offRoad
    }

    /** In town a detour beside any road: how often it asks. */
    @Test
    fun `a detour in town beside any road, counted`() {
        val asked = fieldQuestions(50.0)
        assertTrue("$asked questions", asked <= FIELD_QUESTIONS_50)
    }

    /** The same on a fast road. */
    @Test
    fun `a fast detour beside any road, counted`() {
        val asked = fieldQuestions(100.0)
        assertTrue("$asked questions", asked <= FIELD_QUESTIONS_100)
    }

    /**
     * Wrong roads: the car drives east, and each new road leads west, back to the plan. Once the car is 5 km east it is on a real road to
     * the goal, a road to the north, and that is what the server answers there. [minutes] of driving east at most. The time from joining
     * that road until its new road was taken, or null.
     */
    private fun wrongRoads(minutes: Int, joinEastKm: Double = 5.0): Double? {
        gate("off_road").countDown()
        road = { from ->
            val east = eastKmOf(from.lon)
            if (east >= joinEastKm - 0.05) List(60) { at(kmOf(from.lat) - 0.2 + it, eastKm = joinEastKm) } else List(30) { at(kmOf(from.lat), eastKm = east - it * 0.3) }
        }
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        var utc = 3_000.0
        var joined: Double? = null
        for (i in 1..minutes * 12) {
            utc += 5
            val east = minOf(joinEastKm, i * 0.139)
            if (east >= joinEastKm && joined == null) joined = utc
            val north = 20 + if (east < joinEastKm) 0.0 else (utc - joined!!) / 5 * 0.139
            drive.add(at(north, eastKm = east).let { LiveSample(utc, 80.0, speed = 100.0, lat = it.lat, lon = it.lon) })
            main.idle()
            if (joined != null && state.plan?.plan?.polyline?.let { yabrp.shared.geo.decodePolyline(it).first() }?.let { eastKmOf(it.lon) > joinEastKm - 0.1 } == true) return utc - joined
        }
        return null
    }

    /** Four roads that the car took and left, then the real one: its turns come within 90 s, also on N3. */
    @Test
    fun `after four wrong roads the real road comes within 90 s on N3`() {
        line.net = Nets.N3
        val after = wrongRoads(minutes = 10, joinEastKm = 6.5)
        println("SLOW-COUNT wrong roads: ${offRoad - 1} wrong roads before the real road, which came $after s after joining it")
        assertTrue("${offRoad - 1} wrong roads", offRoad - 1 >= 4)
        assertTrue("the real road came $after s after joining it", after != null && after <= 90)
    }

    /** What 20 minutes of wrong roads at 100 km/h cost: each new road is taken and left again. */
    @Test
    fun `20 minutes of wrong roads, counted`() {
        wrongRoads(minutes = 20, joinEastKm = 1_000.0)
        println("SLOW-COUNT 20 minutes of wrong roads at 100 km/h: $offRoad questions")
        assertTrue("$offRoad questions", offRoad <= WRONG_ROADS_20_MIN)
    }

    /**
     * As the walk on the emulated phone: on N3 the answer of a new road is cut after its first bytes, and for 25 s nothing gets through.
     * Android tells nothing. The cut throws UNREACHABLE ("Cannot reach your server"), from the IOException of the read. It asks again
     * after 10 s, and the road came 29 s after the cut. Before, the cut was a refusal: the next question came 35 s after it, when the car
     * was 1 km on, and the road after 38 s. Takes about 40 s.
     */
    @Test
    fun `a new road cut in the middle of its answer is asked for again after 10 s, without a word from Android`() {
        line.net = Nets.N3
        gate("off_road").countDown()
        var cutMs = Double.NaN
        onAsked = {
            onAsked = {}
            val asked = line.now()
            thread(isDaemon = true) {
                while (line.firstByteAfter(asked) == null) Thread.sleep(1)
                cutMs = line.now()
                line.gap(cutMs, 25_000.0)
                line.reset()
            }
        }
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        // The car on the clock of the line, beside the plan on a real road 3 km east, to the north at 100 km/h.
        val startMs = line.now()
        val tries = mutableListOf<Double>()
        var sampleMs = startMs
        var rerouting = false
        while (state.plan?.id != "p-off_road" && line.now() - startMs < 150_000) {
            if (line.now() >= sampleMs) {
                val s = (sampleMs - startMs) / 1000
                drive.add(at(20 + s * 0.0278, eastKm = 3.0).let { LiveSample(3_000.0 + s, 80.0, speed = 100.0, lat = it.lat, lon = it.lon) })
                sampleMs += 1_000
            }
            main.run()
            if (state.rerouting && !rerouting && !cutMs.isNaN()) tries += line.now() - cutMs
            rerouting = state.rerouting
            Thread.sleep(20)
        }
        val tookS = (line.now() - cutMs) / 1000
        println("SLOW-COUNT cut on N3: asked again ${tries.map { (it / 1000).roundToInt() }} s after the cut, the road came after ${tookS.roundToInt()} s, $offRoad questions reached the server")
        assertEquals("p-off_road", state.plan?.id)
        assertTrue("the next question ${tries.firstOrNull()} ms after the cut", tries.isNotEmpty() && tries.first() in 8_000.0..13_000.0)
        assertTrue("the road came $tookS s after the cut", tookS <= 45)
    }

    /** Wi-Fi lost in the middle of the answer of a new road, then some time without any network, then the mobile network. */
    @Test
    fun `a new road lost in a gap between two networks comes as soon as the next network is there`() {
        gate("off_road").countDown()
        networkChanged("Wi-Fi")
        onAsked = {
            onAsked = {}
            line.move(Nets.N2)
            url = "http://127.0.0.1:1"
            networkChanged(null)
        }
        drive.start(roadPlan(), demo = true)
        DemoDrive(roadPlan().plan, DemoKind.NORMAL, 1_000.0).run { while ((state.status?.distanceM ?: 0.0) < 20_000) drive.add(next()!!) }
        offRoad(21.0, 3_000.0)
        // The call ends at once, and its second try finds no network.
        main.until({ offRoad >= 1 && !state.rerouting }) { "$offRoad ${state.rerouting}" }
        assertEquals("no road in the gap, after $offRoad questions", "p1", state.plan?.id)
        val inGap = offRoad
        url = line.url
        networkChanged("mobile")
        drive.online()
        main.until({ state.plan?.id == "p-off_road" }) { "$offRoad ${state.plan?.id}" }
        assertEquals("one question after the gap", inGap + 1, offRoad)
        networkChanged(null)
    }
}

/**
 * The pauses alone asked 6 times in these 20 minute drives at 50 and at 100 km/h (1f2d683). With at most 90 s or 2 km between two new roads
 * while the car drives it is 14 and 17, and 26 when each new road is taken and left again.
 */
private const val FIELD_QUESTIONS_50 = 14
private const val FIELD_QUESTIONS_100 = 17
private const val WRONG_ROADS_20_MIN = 26
