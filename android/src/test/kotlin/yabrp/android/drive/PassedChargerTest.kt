package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.encodePolyline
import kotlin.math.ceil

/** The driver goes on past the charger at 40 km, whatever yabrp says. */
class PassedChargerTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val main = MainThread()
    private var usersStop = false
    private var skipped = false
    private var offline = false

    /** How far past the charger the car was at each new plan, and whether that one led back. */
    private val asked = mutableListOf<Pair<Double, Boolean>>()

    private val server = TinyServer { ask ->
        when {
            "/live" in ask.line -> json.decodeFromString<LiveRequest>(ask.body).let { if (StopVisit.SKIPPED in it.visits.values) skipped = true; 200 to json.encodeToString(LiveReply("p", null, emptyList(), 0, 0)) }
            "/replan" !in ask.line || offline -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
            else -> {
                val request = json.decodeFromString<ReplanRequest>(ask.body)
                val km = kmOf(request.lat)
                // As the server does it: a stop of the user stays until it is charged, skipped, or behind the car.
                val leads = request.via != null || usersStop && !skipped
                asked += km - 40 to leads
                200 to json.encodeToString(if (leads) back(km, request.batteryPercent, "p${asked.size}") else roadPlan(chargerKm = 40, endKm = 80, start = request.batteryPercent, fromKm = km).copy(id = "p${asked.size}"))
            }
        }
    }

    @After
    fun close() = server.close()

    /** From [km] to a place where the car can turn, back to the charger, and north again. */
    private fun back(km: Double, percent: Double, id: String): PlanResponse {
        val n = ceil(km - 40).toInt() + 1
        val made = roadPlan(chargerKm = n, endKm = n + 80, start = percent, fromKm = km)
        val line = listOf(at(km), at(km + (n - (km - 40)) / 2)) + (0..80).map { at(40.0 + it) }
        val stops = made.plan.stops.mapIndexed { i, stop -> if (i == 0) stop else at(if (i == 1) 40.0 else 120.0).let { stop.copy(lat = it.lat, lon = it.lon) } }
        return made.copy(id = id, plan = made.plan.copy(polyline = encodePolyline(line), stops = stops))
    }

    private fun drive() = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(server.url, "") }, { "e-golf" }, {}) { 5_000.0 }

    private var utc = 1_000.0
    private var told = 0
    private fun LiveDrive.go(from: Double, to: Double, each: () -> Unit = {}) {
        for (i in 1..((to - from) * 20).toInt()) {
            val km = from + i * 0.05
            utc += 2
            add(at(km).let { LiveSample(utc, 80 - km * 0.469, speed = 90.0, lat = it.lat, lon = it.lon) })
            main.idle()
            if (takePassed()) told++
            each()
        }
    }

    @Test
    fun `who does not take the way back is led back no more from two km on, and hears it once`() {
        for (chosen in listOf(false, true)) {
            usersStop = chosen
            skipped = false
            asked.clear()
            told = 0
            val drive = drive()
            drive.start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
            drive.go(0.0, 55.0)
            val back = asked.filter { (past, leads) -> past > 0 && leads }.map { it.first }
            assertTrue("the first road leads back, chosen by the user $chosen: $asked", back.isNotEmpty())
            assertTrue("and none from 2 km on: $asked", back.all { it <= 2.0 })
            assertEquals("said once", 1, told)
            assertNull(drive.state.value.status?.passedChargeStop)
        }
    }

    @Test
    fun `it stays so after the app was ended`() {
        usersStop = true
        val drive = drive()
        drive.start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
        drive.go(0.0, 41.5)
        val state = drive.state.value
        val kept = KeptDrive(state.plan!!.id, 0, state.passed, state.status!!.visits, passedChargers = drive.passedChargers)
        asked.clear()
        told = 0
        val again = drive()
        again.start(state.plan!!, kept = json.decodeFromString<KeptDrive>(json.encodeToString(kept)))
        again.go(41.5, 50.0)
        assertTrue("$asked", asked.none { (past, leads) -> leads && past > 2.0 })
        assertEquals("he has heard it before", 0, told)
    }

    /** The card is there when the trip needs that charge. The end of the drive is 70 km further, and the battery is for 40. */
    @Test
    fun `go on without it ends the card for good, also with a new plan and near the charger`() {
        val drive = drive()
        drive.start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
        drive.go(0.0, 39.9)
        // Without a new road there is the card. It needs 30 points more than it has.
        offline = true
        for (i in 0..58) { utc += 2; drive.add(at(39.95 + i * 0.05).let { LiveSample(utc, 30.0, speed = 90.0, lat = it.lat, lon = it.lon) }); main.idle() }
        assertEquals("the card is there", 1, drive.state.value.status?.passedChargeStop)
        drive.goOnWithout()
        offline = false
        assertNull(drive.state.value.status?.passedChargeStop)
        assertFalse(drive.state.value.missed)
        asked.clear()
        drive.go(42.8, 44.0) { assertNull(drive.state.value.status?.passedChargeStop) }
        drive.replan()
        main.idle()
        drive.go(44.0, 47.0) { assertNull(drive.state.value.status?.passedChargeStop) }
        assertTrue("$asked", asked.none { it.second })
    }
}
