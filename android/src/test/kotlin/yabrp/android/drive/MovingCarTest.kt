package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.Turn
import yabrp.shared.plan.VehiclePlug
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The server thinks, and the car goes on. */
class MovingCarTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val requests = mutableListOf<ReplanRequest>()

    /** The answer number n waits until the test lets it go. */
    private var gates = List(4) { CountDownLatch(1) }
    private var chargersAt = emptyList<Double>()
    private var chargerGate = CountDownLatch(0)

    private val server = TinyServer { asked ->
        when {
            "/replan" in asked.line -> {
                val request = json.decodeFromString<ReplanRequest>(asked.body)
                val gate = gates[requests.size]
                requests += request
                gate.await(20, TimeUnit.SECONDS)
                200 to json.encodeToString(branching(request))
            }
            "/chargers" in asked.line -> {
                chargerGate.await(20, TimeUnit.SECONDS)
                val from = kmOf(decodePolyline(json.decodeFromString<yabrp.shared.api.ChargerSearch>(asked.body).line).first().lat)
                200 to json.encodeToString(chargersAt.map { FoundCharger(PlanCharger("c$it", "Fast $it", "Net", VehiclePlug.CCS2, 150.0, ""), at(it).lat, at(it).lon, (it - from) * 1000, 100.0) })
            }
            else -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
        }
    }

    /** Stays on the road as long as the request says, and then turns off to the north-east. */
    private fun branching(request: ReplanRequest): PlanResponse {
        val from = kmOf(request.lat)
        val fork = from + request.aheadM / 1000
        val plan = roadPlan(chargerKm = 40, endKm = 80, start = request.batteryPercent, fromKm = from).plan
        val line = (0..80).map { from + it }.plus(fork).sorted().map { km -> at(km, eastKm = if (km <= fork) 0.0 else (km - fork) * 0.5) }
        return PlanResponse("n${requests.size}", plan.copy(polyline = encodePolyline(line), turns = listOf(Turn(request.aheadM, "Turn right", "turn", "right"))))
    }

    private val one = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + one), { YabrpClient(server.url, "") }, { "e-golf" }, {}) { 5_000.0 }
    private val state get() = drive.state.value

    @After
    fun close() {
        gates.forEach { it.countDown() }
        server.close()
        one.close()
    }

    private lateinit var car: DemoDrive

    private fun start(plan: PlanResponse = roadPlan(), kind: DemoKind = DemoKind.NORMAL) {
        drive.start(plan)
        car = DemoDrive(plan.plan, kind, 1_000.0, stepS = 1.0)
    }

    private fun go(seconds: Int) = repeat(seconds) { car.next()?.let { sample -> runBlocking(one) { drive.add(sample) } } }
    private fun goTo(km: Double, each: () -> Unit = {}) { while (kmOf((state.position ?: at(0.0)).lat) < km) { go(1); each() } }
    private fun waitFor(what: (DriveState) -> Boolean) = runBlocking { withTimeout(15_000) { drive.state.first(what) } }
    private fun asked(count: Int) { repeat(500) { if (requests.size < count) Thread.sleep(10) }; assertEquals(count, requests.size) }

    @Test
    fun `it plans from ahead, and the old plan runs until the answer fits`() {
        start()
        goTo(20.0)
        drive.replan()
        asked(1)
        // 90 km/h for 29 seconds: the 8 it expects, half more, 12 to take a turn and 5 to spare.
        assertEquals(725.0, requests[0].aheadM, 20.0)
        go(8)
        assertEquals("p1", state.plan!!.id)
        assertTrue(state.replanning)
        assertNotNull(state.status!!.stops.first())
        gates[0].countDown()
        waitFor { it.plan!!.id == "n1" && !it.replanning }
        // The turn is still ahead, with time to take it.
        val turn = TurnGuide(state.plan!!.plan).at(state.position!!, 2_000.0).first
        assertTrue("${turn.metres}", turn.turn != null && turn.metres in 450.0..600.0)
        assertEquals(200.0, state.status!!.distanceM, 30.0)
        assertTrue(!state.status!!.offRoute)
    }

    @Test
    fun `an answer after the fork is not taken, and it asks once more from further ahead`() {
        start()
        goTo(20.0)
        drive.replan()
        asked(1)
        go(40)
        gates[0].countDown()
        asked(2)
        assertEquals("the old plan stays", "p1", state.plan!!.id)
        // 40 seconds were not enough, so now it is 77.
        assertEquals(1_925.0, requests[1].aheadM, 60.0)
        go(40)
        gates[1].countDown()
        waitFor { it.plan!!.id == "n2" && !it.replanning }
        assertTrue(TurnGuide(state.plan!!.plan).at(state.position!!, 2_000.0).first.metres > 300)
    }

    @Test
    fun `it asks only twice by itself, and says so`() {
        start()
        goTo(20.0)
        drive.replan()
        asked(1)
        go(60)
        gates[0].countDown()
        asked(2)
        go(200)
        gates[1].countDown()
        waitFor { !it.replanning }
        assertEquals("p1", state.plan!!.id)
        assertEquals(2, requests.size)
        assertTrue(state.message!!, "old plan stays" in state.message!!)
    }

    @Test
    fun `a battery that dropped while the server was thinking makes a new plan`() {
        start()
        goTo(20.0)
        drive.replan()
        asked(1)
        go(5)
        val now = state
        runBlocking(one) { drive.add(yabrp.shared.api.LiveSample(now.status!!.utc + 1, now.status!!.batteryPercent - 12, lat = now.position!!.lat, lon = now.position!!.lon, source = "manual")) }
        gates[0].countDown()
        asked(2)
        assertEquals(requests[0].batteryPercent - 12, requests[1].batteryPercent, 1.5)
    }

    @Test
    fun `an offer that the car drove past is not taken, but asked again`() {
        start(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE)
        gates[0].countDown()
        gates[1].countDown()
        while (state.offer == null && kmOf(state.position?.lat ?: 60.0) < 100) go(1).also { Thread.sleep(1) }
        val first = state.offer!!
        val before = requests.size
        // The driver has at least 30 seconds to think.
        assertTrue("${first.untilM - state.status!!.distanceM}", first.untilM - state.status!!.distanceM > 30 * 25)
        while (state.status!!.distanceM < first.untilM - 60) go(1)
        assertEquals(first.response.id, state.offer?.response?.id)
        go(6)
        asked(before + 1)
        gates.forEach { it.countDown() }
        val second = waitFor { it.offer != null && it.offer !== first }.offer!!
        assertTrue("twice the time", second.untilM - state.status!!.distanceM > 1.5 * (first.untilM - first.fromM))
    }

    @Test
    fun `a car that stands plans from where it is`() {
        start()
        goTo(20.0)
        val here = state
        runBlocking(one) { drive.add(yabrp.shared.api.LiveSample(here.status!!.utc + 5, lat = here.position!!.lat, lon = here.position!!.lon, speed = 0.0)) }
        gates[0].countDown()
        drive.replan()
        waitFor { it.plan!!.id == "n1" }
        assertEquals(0.0, requests[0].aheadM, 0.0)
        assertNull(requests[0].headingDeg)
    }

    @Test
    fun `the common part of two roads ends at the fork`() {
        val old = List(50) { at(it.toDouble()) }
        assertEquals(12_000.0, commonM(old, List(40) { at(5.0 + it, eastKm = if (it <= 12) 0.0 else (it - 12) * 0.4) }), 50.0)
        assertEquals(0.0, commonM(old, List(10) { LatLon(50.0, 5.0 + it) }), 0.0)
        assertEquals(0.0, leadM(null, 8.0), 0.0)
        assertEquals(3_333.0, leadM(100.0, 500.0), 5.0)
        assertEquals(4_583.0, leadM(100.0, 500.0, THINK_S), 5.0)
    }

    @Test
    fun `whoever does nothing hears of the last charger in reach, more urgent each time`() {
        chargersAt = listOf(70.0, 90.0, 110.0, 130.0)
        start(roadPlan(chargerKm = 160, endKm = 200), DemoKind.MORE_USE)
        gates = List(200) { CountDownLatch(0) }
        val heard = mutableListOf<Pair<Double, Urgency>>()
        goTo(159.0) {
            // The answer of the server for the chargers takes no time here.
            if (state.low != null && state.urgency?.text?.contains("Net") != true) Thread.sleep(3)
            state.urgency?.takeIf { it.level > (heard.lastOrNull()?.second?.level ?: 0) }?.let {
                heard += kmOf(state.position!!.lat) to it
                assertTrue("the question is back", state.news != null)
            }
            drive.ignore()
        }
        assertEquals(listOf(1, 2, 3), heard.map { it.second.level })
        val name = Regex("Fast [0-9.]+").find(heard[0].second.text)!!.value
        val last = name.removePrefix("Fast ").toDouble()
        assertTrue("$heard", heard[0].first in last - 15.1..last - 14 && heard[1].first in last - 5.1..last - 4 && heard[2].first > last - 1)
        assertTrue(last in chargersAt && last < 150)
    }

    @Test
    fun `before the list of chargers is there it does not cry wolf, and later it still gets more urgent`() {
        chargersAt = listOf(110.0)
        gates = List(200) { CountDownLatch(0) }
        // The other plan knows a charger that is too far. The list of the server comes after 2 km.
        start(roadPlan(chargerKm = 160, endKm = 200, others = listOf(158)), DemoKind.MORE_USE)
        val questions = mutableListOf<Pair<Double, Int>>()
        chargerGate = CountDownLatch(1)
        var lowAt: Double? = null
        goTo(159.0) {
            val km = kmOf(state.position!!.lat)
            if (state.low != null && lowAt == null && state.status!!.stops.first().arrivalPercent < 3) lowAt = km
            if (lowAt.let { it != null && km > it + 2 } && chargerGate.count > 0) {
                assertTrue("${state.urgency}", (state.urgency?.level ?: 0) < 3)
                chargerGate.countDown()
                repeat(300) { if ("Net" !in state.urgency?.text.orEmpty()) { Thread.sleep(5); if (it % 20 == 0) go(1) } }
            }
            if (state.news != null) questions += km to state.urgency!!.level
            drive.ignore()
        }
        val raised = questions.filter { it.second > 0 }.distinctBy { it.second }
        assertEquals("$questions", listOf(1, 2, 3), raised.map { it.second })
        assertTrue("$raised", raised[0].first in 94.5..96.0 && raised[1].first in 104.5..106.0 && raised[2].first in 109.0..111.5)
    }

    @Test
    fun `a name with the network in it does not say it twice`() {
        fun found(network: String?, name: String) = FoundCharger(PlanCharger("x", name, network, VehiclePlug.CCS2, 50.0, ""), 60.0, 10.0, 0.0, 0.0)
        assertEquals(listOf("Recharge Bolleland", "Mer Tynset", "Fast"), beside(listOf(found("Recharge", "Recharge Bolleland"), found("Mer", "Tynset"), found(null, "Fast")), 0.0).map { it.name })
    }

    @Test
    fun `the next stop itself is the answer when the car still gets there`() {
        val status = yabrp.shared.live.TripTracker(roadPlan().plan).apply { add(yabrp.shared.api.LiveSample(1.0, 60.0, lat = 60.0, lon = 10.0)); add(yabrp.shared.api.LiveSample(2.0, 60.0)); add(yabrp.shared.api.LiveSample(3.0, 60.0)) }.status()
        val urgency = urgency(status, 1, listOf(Beside("X", 50_000.0, 0.0)), true, 0, 0.0) { 50.0 }!!
        assertEquals(0, urgency.level)
        assertTrue(urgency.text, "Charger A" in urgency.text)
    }
}
