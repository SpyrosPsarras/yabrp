package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest

/** Review A, V2, V6 and V7: Ignore holds a short time only, and answers only what was in sight. */
class IgnoreShortTest {
    private val json = Json { ignoreUnknownKeys = true }
    private var replan: (ReplanRequest) -> Pair<Int, String> = { 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}""" }
    private val server = TinyServer { asked ->
        when {
            "/replan" in asked.line -> replan(json.decodeFromString(asked.body))
            "/telemetry" in asked.line -> 200 to """{"accepted":1,"dropped":0}"""
            "/chargers" in asked.line -> 200 to "[]"
            else -> 404 to """{"code":"NOT_FOUND","message":"x"}"""
        }
    }
    private var url = server.url
    private val main = MainThread()
    private var utc = 1_000.0
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, {}) { utc }
    private val state get() = drive.state.value

    @After
    fun close() = server.close()

    private fun go(km: Double, soc: Double?, kmh: Double = 90.0, stepS: Int = 20, charging: Int? = null, source: String? = null) {
        utc += stepS
        drive.add(at(km).let { LiveSample(utc, soc, speed = kmh, lat = it.lat, lon = it.lon, isCharging = charging, source = source) })
        main.idle()
    }

    /** Ignore (or Charging) at a low arrival, then a charge on the way that is on no plan, then the battery gets low for the same stop again. */
    private fun recharge(charging: Boolean) {
        drive.start(roadPlan(chargerKm = 150, endKm = 200))
        var km = 0.0
        while (km < 60) { km += 0.5; go(km, 90 - 0.61 * km) }
        assertEquals(NoticeKind.LOW_ARRIVAL, state.notice?.kind)
        if (charging) { go(km, 53.4, 0.0); drive.charges() } else drive.ignore()
        main.idle()
        for (i in 1..60) go(km, 53.4 + i * 0.53, 0.0, 30, 1)
        assertNull("the battery is good again", state.low)
        var first: String? = null
        var told: Double? = null
        while (km < 149 && told == null) {
            km += 0.5
            go(km, 85.2 - 0.95 * (km - 60))
            if (state.low != null && first == null) first = "km $km"
            if (state.notice != null && state.notice?.kind != NoticeKind.SURPLUS) told = km
        }
        assertTrue("never low", first != null)
        assertEquals(first, told?.let { "km $it" })
    }

    @Test fun `low again after Ignore and a charge, with a server`() = recharge(false)
    @Test fun `low again after Ignore and a charge, offline`() { url = "http://127.0.0.1:1"; recharge(false) }
    @Test fun `low again after Charging and a charge, with a server`() = recharge(true)
    @Test fun `low again after Charging and a charge, offline`() { url = "http://127.0.0.1:1"; recharge(true) }

    /** Flat to 60, a climb of 20 points to km 80, down to km 110, charger at 115. */
    private fun pass(): PlanResponse = roadPlan(chargerKm = 115, endKm = 190, start = 68.0).run {
        fun hill(km: Double) = when { km <= 60 -> 0.0; km <= 80 -> (km - 60) * 1.0; km <= 110 -> 20 - (km - 80) * 0.72; else -> -1.6 }
        val profile = plan.profile!!
        val wh = List(profile.hillWh.size) { i -> ((hill((i + 1) / 2.0) - hill(i / 2.0)) * 320).toInt() }
        copy(plan = plan.copy(
            profile = profile.copy(hillWh = wh),
            battery = plan.battery.map { if (it.distanceM <= 115_000 && it.percent <= 68.01 && it !== plan.battery.last()) it.copy(percent = it.percent - hill(it.distanceM / 1000)) else it },
            stops = plan.stops.mapIndexed { i, it -> if (i == 1) it.copy(arrivalPercent = it.arrivalPercent!! - hill(115.0)) else it },
        ))
    }

    @Test
    fun `Ignore at the top of a pass, then the stop behind it gets low`() {
        drive.start(pass())
        fun hill(km: Double, back: Double) = when { km <= 60 -> 0.0; km <= 80 -> (km - 60) * 1.0; km <= 110 -> 20 - (km - 80) * 0.72 * back; else -> 20 - 21.6 * back }
        var km = 0.0
        while (km < 115 && state.notice == null) { km += 0.5; go(km, 68 - 0.54 * km - hill(km, 1.0)) }
        assertEquals(NoticeKind.LOW_ON_THE_WAY, state.notice?.kind)
        val atStop = state.status!!.stops.first().arrivalPercent
        drive.ignore()
        main.idle()
        var low: Double? = null
        var told: Double? = null
        while (km < 114) {
            km += 0.5
            go(km, 68 - 0.54 * km - hill(km, 0.75))
            if (low == null && state.low?.kind == NoticeKind.LOW_ARRIVAL) low = km
            // The driver says Ignore to the top each time. The charger behind it is another matter.
            if (state.notice?.kind == NoticeKind.LOW_ON_THE_WAY) { drive.ignore(); main.idle() }
            if (told == null && state.notice?.kind == NoticeKind.LOW_ARRIVAL) told = km
        }
        assertNotNull(low)
        assertTrue("asked at $told", told != null && told <= low!! + 0.5)
    }

    /** Ignore with a plan on the table, then the last charger is out of reach: the question comes back with a plan. */
    @Test
    fun `the question that comes back when no charger is in reach has a plan`() {
        replan = { from -> 200 to json.encodeToString(roadPlan(chargerKm = 30, endKm = 120, start = from.batteryPercent, fromKm = kmOf(from.lat)).copy(id = "p2")) }
        drive.start(roadPlan(chargerKm = 150, endKm = 200))
        var km = 0.0
        while (km < 149 && !(state.offer != null && state.status!!.stops.first().arrivalPercent < 4.5)) { km += 0.5; go(km, 90 - 0.59 * km) }
        assertNotNull(state.offer)
        drive.ignore()
        main.idle()
        var soc = state.status!!.batteryPercent
        while (km < 149 && state.notice == null) { km += 0.5; soc -= 0.31; go(km, soc) }
        assertNotNull(state.notice)
        repeat(6) { km += 0.5; soc -= 0.29; go(km, soc) }
        assertTrue("a plan is asked for at once", state.offer != null || state.seeking)
    }

    /** The question of Add stop is open when the battery gets low. Its Ignore must not answer the warning that nobody saw. */
    @Test
    fun `Ignore of an added stop does not answer a low battery`() {
        replan = { 200 to json.encodeToString(farPlan(kmOf(it.lat), it.batteryPercent)) }
        drive.start(roadPlan())
        var km = 0.0
        while (km < 20) { km += 0.5; go(km, 90 - 0.469 * km) }
        drive.goTo(yabrp.shared.plan.Stop(at(60.0, 500.0).lat, at(60.0, 500.0).lon, "Farville, Nowhere"))
        main.until({ state.offer != null }) { state.copy(plan = null) }
        replan = { 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}""" }
        drive.type(38)
        main.idle()
        assertNotNull("the warning is on", state.notice)
        assertNull("the sheet shows the added stop", state.offer?.kind)
        drive.ignore()
        main.idle()
        assertNotNull("the low battery was never shown, and is answered", state.notice)
    }
}
