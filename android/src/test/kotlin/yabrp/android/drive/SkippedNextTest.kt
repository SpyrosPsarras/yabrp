package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.asStop
import yabrp.android.json
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveSample
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.Status
import yabrp.shared.plan.StopKind

/** The driver skips the next charger, at 40 km, before the car is there. Every plan of this drive has to know it. */
class SkippedNextTest {
    private val main = MainThread()
    private var api = 13
    private var forgets = false
    private val plans = mutableListOf<String>()
    private val server = TinyServer { ask ->
        val request = if ("/replan" in ask.line) json.decodeFromString<ReplanRequest>(ask.body) else null
        when {
            "/live" in ask.line -> 200 to json.encodeToString(LiveReply("p", null, emptyList(), 0, 0))
            request != null && forgets && "/fresh/" !in ask.line -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
            else -> {
                val km = request?.let { kmOf(it.lat) } ?: 5.0
                val made = roadPlan(chargerKm = 40, endKm = 80, start = request?.batteryPercent ?: 77.0, fromKm = km)
                // Where the driver asked to go is a stop of the user.
                val stops = made.plan.stops.mapIndexed { i, stop -> if (i == 1 && request?.via != null) stop.copy(kind = StopKind.STOP) else stop }
                200 to json.encodeToString(made.copy(id = if (request == null) "fresh" else "p${plans.size + 2}".also(plans::add), plan = made.plan.copy(stops = stops)))
            }
        }
    }

    @After
    fun close() = server.close()

    private var utc = 1_000.0
    private fun drive() = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(server.url, "") { Status("x", "fake", 1, api = api) } }, { "e-golf" }, {}) { utc }

    private fun LiveDrive.go(from: Double, to: Double) {
        for (i in 1..((to - from) * 20).toInt()) {
            val km = from + i * 0.05
            utc += 2
            add(at(km).let { LiveSample(utc, 80 - km * 0.469, speed = 90.0, lat = it.lat, lon = it.lon) })
            main.idle()
        }
    }

    private fun started() = drive().apply {
        start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
        go(0.0, 5.0)
    }

    private fun LiveDrive.again(): ReplanRequest {
        val before = server.asked.count { "/replan" in it.line }
        replan()
        main.until({ !state.value.replanning }) { state.value.copy(plan = null) }
        assertFalse("it asked", server.asked.count { "/replan" in it.line } == before)
        assertEquals("the new plan runs, ${state.value.message}", plans.last(), state.value.plan!!.id)
        return json.decodeFromString(server.asked.last { "/replan" in it.line }.body)
    }

    @Test
    fun `each later plan hears of it, also after the app was ended`() {
        val drive = started()
        assertEquals("nothing is skipped yet", emptySet<String>(), drive.again().skipped)
        drive.goOn(1)
        assertEquals(setOf("Charger A"), drive.again().skipped)
        assertEquals("the new plan has a tracker of its own", setOf("Charger A"), drive.again().skipped)

        val state = drive.state.value
        val kept = KeptDrive(state.plan!!.id, 0, state.passed, state.status!!.visits, passedChargers = drive.passedChargers, skippedChargers = drive.skippedChargers)
        val next = drive()
        next.start(state.plan!!, kept = json.decodeFromString<KeptDrive>(json.encodeToString(kept)))
        next.go(5.0, 6.0)
        assertEquals(setOf("Charger A"), next.again().skipped)
    }

    @Test
    fun `an older server does not get the field that it would refuse`() {
        api = 12
        val drive = started()
        drive.goOn(1)
        drive.again()
        assertFalse(server.asked.last { "/replan" in it.line }.body, "skipped" in server.asked.last { "/replan" in it.line }.body)
    }

    @Test
    fun `a server that forgot the plan hears of it too`() {
        val drive = started()
        drive.goOn(1)
        forgets = true
        assertEquals(setOf("Charger A"), drive.again().skipped)
        assertEquals("the plan runs that knows it", plans.last(), drive.state.value.plan!!.id)
    }

    @Test
    fun `who chooses it again has not skipped it`() {
        val drive = started()
        drive.goOn(1)
        drive.goNow(roadPlan(chargerKm = 40).plan.stops[1].asStop())
        main.until({ !drive.state.value.seeking }) { drive.state.value.copy(plan = null) }
        assertEquals(emptySet<String>(), drive.again().skipped)
    }

    @Test
    fun `at the charger Skip counts, and Continue does not`() {
        for (skips in listOf(true, false)) {
            val drive = started()
            drive.go(5.0, 40.0)
            repeat(90) {
                utc += 2
                drive.add(at(40.0).let { LiveSample(utc, 61.0, speed = 0.0, lat = it.lat, lon = it.lon) })
                main.idle()
            }
            drive.goOn(1, skips)
            assertEquals(if (skips) setOf("Charger A") else emptySet(), drive.skippedChargers)
        }
    }
}
