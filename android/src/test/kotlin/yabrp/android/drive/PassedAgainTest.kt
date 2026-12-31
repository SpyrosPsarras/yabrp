package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.encodePolyline
import yabrp.shared.live.PassedChargers.Step
import kotlin.math.abs

/** Found by a review: what the app remembers of a charger that it passed, of an accepted low arrival, and after a restart. */
class PassedAgainTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val main = MainThread()
    private var skipped = false
    private var answer: (ReplanRequest) -> PlanResponse = { error("no plan") }
    private val server = TinyServer { ask ->
        when {
            "/live" in ask.line -> json.decodeFromString<LiveRequest>(ask.body).let { if (StopVisit.SKIPPED in it.visits.values) skipped = true; 200 to json.encodeToString(LiveReply("p", null, emptyList(), 0, 0)) }
            "/replan" !in ask.line -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
            else -> 200 to json.encodeToString(answer(json.decodeFromString<ReplanRequest>(ask.body)))
        }
    }

    @After fun close() = server.close()

    private fun drive() = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(server.url, "") }, { "e-golf" }, {}) { 5_000.0 }
    private var utc = 1_000.0
    private fun LiveDrive.put(km: Double, soc: Double, east: Double = 0.0, s: Double = 2.0) { utc += s; add(at(km, east).let { LiveSample(utc, soc, speed = 90.0, lat = it.lat, lon = it.lon) }); main.idle() }

    /** The exit is at 48 km. The road goes back on the other side to the charger at 40 km. */
    private fun farExit(km: Double, percent: Double, id: String): PlanResponse {
        val n = (48 - km + 8).toInt()
        val made = roadPlan(chargerKm = n, endKm = n + 80, start = percent, fromKm = km)
        val line = listOf(at(km), at(48.0), at(48.0, 0.05), at(40.0, 0.05)) + (0..80).map { at(40.0 + it) }
        val stops = made.plan.stops.mapIndexed { i, stop -> if (i == 0) stop else at(if (i == 1) 40.0 else 120.0).let { stop.copy(lat = it.lat, lon = it.lon) } }
        return made.copy(id = id, plan = made.plan.copy(polyline = encodePolyline(line), stops = stops))
    }

    @Test
    fun `on the way back over a far exit two wrong positions do not drop the charger`() {
        val bad = mutableListOf<String>()
        for (what in listOf("nothing", "three positions beside the road", "two wrong positions")) {
            skipped = false
            var plans = 0
            val leads = mutableListOf<Boolean>()
            answer = { r -> plans++; val back = !skipped; leads += back; if (back) farExit(kmOf(r.lat), r.batteryPercent, "back$plans") else roadPlan(40, 80, r.batteryPercent, fromKm = kmOf(r.lat)).copy(id = "on$plans") }
            val d = drive()
            d.start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
            var km = 0.0
            while (km < 45) { km += 0.05; d.put(km, 80 - km * 0.469) }
            val before = d.state.value.status?.chargeStop
            if (what.startsWith("three")) d.reroute(PlanWhy.BESIDE_ROAD)
            if (what.startsWith("two")) repeat(2) { d.put(km, 80 - km * 0.469, east = 1.5) }
            main.idle()
            repeat(20) { km += 0.05; d.put(km, 80 - km * 0.469) }
            if (before != null && leads.any { !it }) bad += what
        }
        assertTrue("the charger is dropped after: $bad", bad.isEmpty())
    }

    /** Led back to it once, and later the trip wants the same charger again. */
    @Test
    fun `a charger far ahead is no passed one any more`() {
        var plans = 0
        skipped = false
        answer = { r -> plans++; roadPlan(chargerKm = 60, endKm = 120, start = r.batteryPercent, fromKm = kmOf(r.lat)).copy(id = "n$plans") }
        val kept = KeptDrive("p1", 0, 0, emptyMap(), passedChargers = mapOf("Charger A" to Step.LED_BACK))
        val d = drive()
        // The same charger is 60 km ahead now.
        d.start(roadPlan(chargerKm = 60, endKm = 120, start = 80.0), kept = kept)
        var km = 0.0
        while (km < 5) { km += 0.05; d.put(km, 80 - km * 0.469) }
        repeat(3) { d.put(km, 77.0, east = 1.5) }
        assertTrue("a charger 55 km ahead is dropped, ${d.passedChargers}", d.passedChargers["Charger A"] != Step.GONE)
    }

    /** He took a plan with 8% at the charger. A later plan says 16%, and then the car needs more than that plan. */
    @Test
    fun `an accepted low arrival ends with its plan`() {
        val out = mutableListOf<String>()
        for (took in listOf(true, false)) {
            var plans = 0
            var arrives = 8.0
            answer = { r -> plans++; val n = ((r.batteryPercent - arrives) / 0.46875).toInt(); roadPlan(chargerKm = n, endKm = n + 60, start = r.batteryPercent, fromKm = kmOf(r.lat)).copy(id = "need$plans") }
            val d = drive()
            utc += 10_000
            d.start(roadPlan(chargerKm = 60, endKm = 120, start = 40.0))
            var km = 0.0; var soc = 40.0
            fun go(use: Double) { km += 0.125; soc -= 0.125 * 0.46875 * use; d.put(km, soc, s = 5.0) }
            while (d.state.value.offer == null && km < 50) go(1.4)
            if (took) d.accept() else d.ignore()
            main.idle()
            arrives = 16.0
            d.replan(); main.idle()
            var first: Double? = null; var firstLow: Double? = null
            repeat(300) {
                if ((d.state.value.status?.stops?.size ?: 0) < 2) return@repeat
                go(1.6)
                val a = d.state.value.status!!.stops.first().arrivalPercent
                if (d.state.value.low != null && firstLow == null) firstLow = a
                if (d.state.value.notice != null && first == null) first = a
            }
            out += "took $took: the tracker warns at $firstLow, the driver is asked at $first"
        }
        assertTrue("$out", out.map { it.substringAfter(": ").substringAfter("asked at ").toDoubleOrNull() }.let { (a, b) -> a != null && b != null && a > b - 1 })
    }

    /** The same with a charge there. */
    @Test
    fun `a charger that he went back to and charged at counts again later`() {
        var plans = 0; skipped = false
        answer = { r -> plans++; farExit(kmOf(r.lat), r.batteryPercent, "back$plans") }
        val d = drive()
        d.start(roadPlan(chargerKm = 40, endKm = 120, start = 80.0))
        var km = 0.0; var soc = 80.0
        fun go(to: Double, east: Double = 0.0) { while (abs(to - km) > 0.03) { km += if (to > km) 0.05 else -0.05; soc -= 0.0234; d.put(km, soc, east) } }
        go(48.0)
        go(40.0, east = 0.05)
        repeat(120) { utc += 10; soc = minOf(80.0, soc + 0.5); d.add(at(40.0, 0.05).let { LiveSample(utc, soc, speed = 0.0, lat = it.lat, lon = it.lon, isCharging = 1) }); main.idle() }
        go(41.0)
        // On the way home the trip needs Charger A again, 60 km ahead.
        answer = { r -> plans++; roadPlan(chargerKm = 60, endKm = 120, start = r.batteryPercent, fromKm = kmOf(r.lat)).copy(id = "home$plans") }
        skipped = false
        d.replan(); main.idle()
        go(45.0)
        repeat(3) { d.put(km, soc, east = 1.5) }
        assertTrue("dropped 56 km before it: ${d.passedChargers}", d.passedChargers["Charger A"] != Step.GONE)
    }

    /** On the way back, without a network. */
    @Test
    fun `without a network the charger behind the car stays the next stop`() {
        skipped = false
        var plans = 0
        answer = { r -> plans++; farExit(kmOf(r.lat), r.batteryPercent, "back$plans") }
        val d = drive()
        d.start(roadPlan(chargerKm = 40, endKm = 120, start = 45.0))
        var km = 0.0
        while (km < 45) { km += 0.05; d.put(km, 45 - km * 0.469) }
        answer = { error("no network") }
        repeat(2) { d.put(km, 45 - km * 0.469, east = 1.5) }
        repeat(20) { km += 0.05; d.put(km, 45 - km * 0.469) }
        assertTrue(d.state.value.status?.chargeStop == 1)
    }

    /** Android ends the app behind a charger where the car stood without a charge. The driver typed the battery once. */
    @Test
    fun `the app starts again behind a charger and the battery stays`() {
        val bad = mutableListOf<String>()
        for (typedAt in listOf(10.0, 45.0)) for (visit in listOf("stood", "passed")) {
            utc += 100_000
            answer = { error("no network") }
            val plan = roadPlan(chargerKm = 40, endKm = 100, start = 60.0)
            val d = drive()
            d.start(plan)
            var km = 0.0
            fun LiveDrive.move(to: Double) { while (km < to - 0.01) { km += 0.05; utc += 2; add(at(km).let { LiveSample(utc, null, speed = 90.0, lat = it.lat, lon = it.lon) }); main.idle(); if (typedAt != null && abs(km - typedAt) < 0.02) { utc += 0.5; add(at(km).let { LiveSample(utc, 60 - km * 0.46875, lat = it.lat, lon = it.lon, source = "manual") }); main.idle() } } }
            d.move(40.0)
            if (visit == "stood") repeat(40) { utc += 5; d.add(at(40.0).let { LiveSample(utc, null, speed = 0.0, lat = it.lat, lon = it.lon) }); main.idle() }
            d.move(50.0)
            val real = 60 - km * 0.46875
            val before = d.state.value.status!!.batteryPercent
            val s = d.state.value
            val kept = KeptDrive(s.plan!!.id, 0, s.passed, s.status!!.visits, s.status!!.correction, d.batterySample, passedChargers = d.passedChargers)
            val again = drive()
            again.start(s.plan!!, kept = json.decodeFromString<KeptDrive>(json.encodeToString(kept)))
            again.move(52.0)
            val now = again.state.value.status!!
            val off = now.batteryPercent - (60 - km * 0.46875)
            if (off > 2) bad += "typed at $typedAt, $visit: %+.1f".format(off)
        }
        assertTrue("$bad", bad.isEmpty())
    }

    /** The car has 12 points less than its plan. Android ends the app, and the dongle stays silent after that. */
    @Test
    fun `the app starts again without the car and still knows its last battery value`() {
        answer = { error("no network") }
        val d = drive()
        d.start(roadPlan(chargerKm = 40, endKm = 100, start = 40.0))
        for (i in 1..100) d.put(i * 0.1, 28 - i * 0.1 * 0.46875, s = 4.0)
        // The car tells it without a position.
        utc += 1; d.add(LiveSample(utc, 28 - 10 * 0.46875)); main.idle()
        assertTrue("the warning before", d.state.value.low != null)
        val s = d.state.value
        val kept = KeptDrive(s.plan!!.id, 0, s.passed, s.status!!.visits, s.status!!.correction, d.batterySample, passedChargers = d.passedChargers)
        val again = drive()
        again.start(s.plan!!, kept = json.decodeFromString<KeptDrive>(json.encodeToString(kept)))
        assertTrue("nobody typed it", !again.state.value.typed)
        for (i in 101..120) { utc += 4; again.add(at(i * 0.1).let { LiveSample(utc, null, speed = 90.0, lat = it.lat, lon = it.lon) }); main.idle() }
        val now = again.state.value.status!!
        assertTrue("${now.batteryPercent}, and the car has 22.4", abs(now.batteryPercent - (28 - 12 * 0.46875)) < 1.5)
        assertTrue("it arrives with ${now.stops.first().arrivalPercent}", again.state.value.low != null)
    }
}
