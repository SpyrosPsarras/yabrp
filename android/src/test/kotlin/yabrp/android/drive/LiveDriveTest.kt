package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.MainThread
import yabrp.android.TinyServer
import yabrp.android.YabrpClient
import yabrp.android.asStop
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanTotals

class LiveDriveTest {
    private val json = Json { ignoreUnknownKeys = true }
    private var live: (LiveRequest) -> Pair<Int, String> = { 404 to """{"code":"NOT_FOUND","message":"x"}""" }
    private var replan: (ReplanRequest) -> Pair<Int, String> = { 200 to json.encodeToString(newPlan(it)) }

    /** What a server would plan from there. */
    private fun newPlan(from: ReplanRequest, change: (yabrp.shared.plan.Plan) -> yabrp.shared.plan.Plan = { it }) =
        roadPlan(chargerKm = 60, endKm = 120, start = from.batteryPercent, fromKm = kmOf(from.lat)).run { copy(id = "p2", plan = change(plan)) }
    private val server = TinyServer { asked ->
        when {
            "/live" in asked.line -> live(json.decodeFromString(asked.body))
            "/replan" in asked.line -> replan(json.decodeFromString(asked.body))
            "/telemetry" in asked.line -> 200 to """{"accepted":1,"dropped":0}"""
            "/chargers" in asked.line -> 200 to chargers
            else -> 200 to json.encodeToString(json.decodeFromString<PlanRequest>(asked.body).run { roadPlan(chargerKm = 60, endKm = 120, start = startBatteryPercent, fromKm = kmOf(stops.first().lat)).copy(id = "p3") })
        }
    }
    private var chargers = "[]"
    private var url = server.url
    private val shown = mutableListOf<PlanResponse>()

    /** Like the main thread of the app: an answer of the server never comes in the middle of a sample. */
    private val main = MainThread()
    private val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, shown::add) { 5_000.0 }
    private val state get() = drive.state.value

    @After
    fun close() = server.close()

    private fun demo(plan: PlanResponse, kind: DemoKind, toKm: Double, each: () -> Unit = {}): DemoDrive {
        drive.start(plan, demo = true)
        return DemoDrive(plan.plan, kind, 1_000.0).also { it.driveTo(toKm, each) }
    }

    private fun DemoDrive.driveTo(km: Double, each: () -> Unit = {}) {
        while ((state.status?.distanceM ?: 0.0) < km * 1000) {
            val sample = next() ?: return
            drive.add(sample)
            // The answer of the server takes no time here. MovingCarTest has the slow ones.
            main.idle()
            each()
        }
    }

    private fun waitFor(what: (DriveState) -> Boolean): DriveState {
        main.until({ what(state) }) { state.copy(plan = null) }
        return state
    }

    // The plan and the car agree

    @Test
    fun `a normal drive follows the plan without a warning`() {
        demo(roadPlan(), DemoKind.NORMAL, 90.0) { assertNull(state.notice) }
        val next = state.status!!.stops.first()
        assertEquals("Charger A", next.name)
        assertEquals(next.plannedPercent, next.arrivalPercent, 1.5)
        assertTrue(state.status!!.batteryLive)
        assertNull(state.reason)
    }

    @Test
    fun `it goes on past an unseen charge without a false warning`() {
        demo(roadPlan(), DemoKind.NORMAL, 170.0) { assertNull("${state.notice}", state.notice) }
        assertEquals("End", state.status!!.stops.first().name)
        assertEquals(state.status!!.expectedPercent, state.status!!.batteryPercent, 2.0)
    }

    @Test
    fun `a ferry brings no warning and no lost battery`() {
        val plan = roadPlan(endKm = 240, ferry = 40..60)
        drive.start(plan)
        var utc = 1_000.0
        val car = DemoDrive(plan.plan, DemoKind.NORMAL, utc)
        while ((state.status?.distanceM ?: 0.0) < 40_000) drive.add(car.next()!!.also { utc = it.utc!! })
        // An hour in the queue and below deck.
        drive.add(at(40.1).let { LiveSample(utc + 3_600, lat = it.lat, lon = it.lon) })
        drive.tick(utc + 7_200)
        assertNull(state.notice)
        assertFalse(state.liveLost)
        assertFalse(state.noGps)
        assertEquals(71.0, state.status!!.batteryPercent, 1.0)
    }

    @Test
    fun `a plan without a road cannot be followed, and says so`() {
        val plan = roadPlan().let { it.copy(plan = it.plan.copy(profile = null)) }
        drive.start(plan)
        assertFalse(state.running)
        assertTrue("Plan the trip again" in state.message!!)
    }

    @Test
    fun `a drive says once when it arrives more than 10 minutes after the time`() {
        val taken = mutableListOf<String>()
        val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, shown::add, onTaken = taken::add) { 5_000.0 }
        // It has to be there 5 minutes after the arrival of the plan.
        val road = roadPlan()
        this.drive.start(road)
        this.drive.add(DemoDrive(road.plan, DemoKind.NORMAL, 1_000.0).next()!!)
        val planned = this.drive.state.value.status!!.let { it.utc + minutesLeft(road.plan, it) * 60 }
        this.drive.stop()
        val plan = road.copy(plan = road.plan.copy(arriveBy = kotlin.time.Instant.fromEpochSeconds((planned + 5 * 60).toLong())))
        drive.start(plan)
        var utc = 1_000.0
        val car = DemoDrive(plan.plan, DemoKind.NORMAL, utc)
        while ((drive.state.value.status?.distanceM ?: 0.0) < 30_000) drive.add(car.next()!!.also { utc = it.utc!! })
        assertEquals(emptyList<String>(), taken)
        // 20 minutes in a queue.
        val here = drive.state.value.position!!
        for (s in 60..1_200 step 60) drive.add(LiveSample(utc + s, lat = here.lat, lon = here.lon, speed = 0.0))
        assertEquals(1, taken.size)
        assertTrue(taken.single(), taken.single().endsWith("min late."))
        assertEquals(taken.single(), drive.state.value.message)
        // Later still: it said so already.
        for (s in 1_260..2_400 step 60) drive.add(LiveSample(utc + s, lat = here.lat, lon = here.lon, speed = 0.0))
        assertEquals(1, taken.size)
    }

    @Test
    fun `a plan with weather to try starts no drive, and a demo still drives it`() {
        val plan = roadPlan().let { it.copy(plan = it.plan.copy(weatherToTry = true)) }
        drive.start(plan)
        assertFalse(state.running)
        assertEquals(TRY_WEATHER, state.message)
        drive.start(plan, demo = true)
        assertTrue(state.running)
    }

    // More use than planned

    @Test
    fun `more use warns once, with a reason, and Ignore keeps quiet`() {
        demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        val notice = state.notice!!
        assertEquals(NoticeKind.LOW_ARRIVAL, notice.kind)
        assertNotNull(state.reason)
        drive.ignore()
        assertNull(state.notice)
        val demo = DemoDrive(roadPlan(chargerKm = 150, endKm = 200).plan, DemoKind.MORE_USE, 1_000.0)
        repeat(700) { demo.next() }
        demo.driveTo(75.0) { assertNull(state.notice) }
    }

    @Test
    fun `replan sends what the phone learned and follows the new plan`() {
        demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        drive.replan()
        waitFor { it.plan?.id == "p2" && !it.replanning }
        val sent = json.decodeFromString<ReplanRequest>(server.asked.last { "/replan" in it.line }.body)
        assertTrue("${sent.correction}", sent.correction!!.driving > 1.1)
        assertEquals(60_000.0, sent.distanceM!!, 200.0)
        assertEquals(at(60.0).lat, sent.lat, 0.01)
        assertEquals(listOf("p2"), shown.map { it.id })
        assertNull(state.notice)
        assertNotNull("the panel is not empty after a replan", state.status)
        assertTrue(state.message!!, "Charger A" in state.message!!)
    }

    @Test
    fun `a low battery comes with an answer, and Accept takes it`() {
        demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        val offer = waitFor { it.offer != null }.offer!!
        assertTrue(offer.lowBattery)
        assertEquals("the old plan runs until the driver accepts", "p1", state.plan!!.id)
        assertTrue(state.asks)
        assertTrue("Stay under" in state.slowerText()!!)
        drive.accept()
        assertEquals("p2", state.plan!!.id)
        assertNull(state.offer)
        assertNull("no message, because there is nothing new to know", state.message)
        assertEquals(listOf("p2"), shown.map { it.id })
    }

    private val taken = mutableListOf<String>()
    private fun byItself(kind: DemoKind, toKm: Double, plan: PlanResponse = roadPlan(chargerKm = 150, endKm = 200), each: (LiveDrive) -> Unit = {}): LiveDrive {
        val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, shown::add, autoReplan = { true }, onTaken = taken::add)
        drive.start(plan, demo = true)
        val car = DemoDrive(plan.plan, kind, 1_000.0)
        while (drive.state.value.plan?.id == plan.id && (drive.state.value.status?.distanceM ?: 0.0) < toKm * 1000) {
            drive.add(car.next() ?: break)
            main.idle()
            each(drive)
        }
        return drive
    }

    @Test
    fun `by itself takes the plan for a low battery, and says it once`() {
        val drive = byItself(DemoKind.MORE_USE, 100.0) { assertNull("no question", it.state.value.offer) }
        assertEquals("p2", drive.state.value.plan?.id)
        assertEquals(1, shown.size)
        assertEquals(1, taken.size)
        assertTrue(taken.single(), taken.single().startsWith("New plan. Next: Charger A"))
        assertTrue(drive.state.value.message!!.startsWith("New plan. "))
        assertFalse(drive.state.value.asks)
    }

    @Test
    fun `by itself never takes a guess or a plan that does not work`() {
        for (change in listOf<(yabrp.shared.plan.Plan) -> yabrp.shared.plan.Plan>({ it.copy(estimated = true) }, { it.copy(status = PlanStatus.INVALID, reason = "No charger") })) {
            replan = { 200 to json.encodeToString(newPlan(it, change)) }
            assertEquals("p1", byItself(DemoKind.MORE_USE, 100.0).state.value.plan?.id)
        }
        assertEquals(emptyList<String>(), taken)
    }

    @Test
    fun `by itself still asks about a surplus`() {
        replan = { from -> 200 to json.encodeToString(newPlan(from) { it.copy(totals = PlanTotals(170_000.0, 100.0, 0.0, 100.0)) }) }
        val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, shown::add, autoReplan = { true }, onTaken = taken::add)
        drive.start(roadPlan(chargerKm = 60, endKm = 170, start = 45.0))
        for (i in 0..2) drive.add(at(1.0 + i * 0.1).let { LiveSample(1_000.0 + i * 5, 95.0, lat = it.lat, lon = it.lon) })
        main.until({ drive.state.value.offer != null }) { drive.state.value.copy(plan = null) }
        assertEquals("p1", drive.state.value.plan?.id)
        assertEquals(emptyList<String>(), taken)
    }

    /** The dongle is off by default, so this is an ordinary charge: 30 minutes as planned, and the phone says a wrong speed now and then. */
    @Test
    fun `one wrong speed in a planned charge without battery values brings no low page`() {
        for (wrongAt in listOf(150, 400, 900, 1_500)) for (every in listOf(5, 20)) {
            drive.start(roadPlan())
            var utc = 1_000.0
            fun go(km: Double, kmh: Double, stepS: Int, percent: Double? = null) { utc += stepS; drive.add(at(km).let { LiveSample(utc, percent, speed = kmh, lat = it.lat, lon = it.lon) }); main.idle() }
            for (i in 0..199) go(i * 0.5, 90.0, 20, 90 - i * 0.5 * 0.469)
            var wrong = false
            for (second in 0..1_800 step every) {
                val now = !wrong && second >= wrongAt
                if (now) wrong = true
                go(100.0, if (now) 12.0 else 0.0, every)
                assertFalse("wrong speed after $wrongAt s, a position each $every s: low page after $second s, ${state.notice}", state.asks || state.low != null)
            }
            assertTrue(state.atCharger)
        }
    }

    @Test
    fun `a slow charge that nobody sees - one tap says it, and by itself plans nothing meanwhile`() {
        var utc = 1_000.0
        var byItself = false
        val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, shown::add, autoReplan = { byItself }, onTaken = taken::add) { utc }
        fun go(km: Double, kmh: Double, percent: Double) { utc += 20; drive.add(at(km).let { LiveSample(utc, percent, speed = kmh, lat = it.lat, lon = it.lon) }); main.idle() }
        // It needs much more than planned and arrives with 5%. The least is 10%.
        drive.start(roadPlan(chargerKm = 40, endKm = 100, start = 35.0))
        for (i in 0..79) go(i * 0.5, 90.0, 35 - i * 30.0 / 79)
        for (i in 0..12) go(40.0, 0.0, 5.0)
        byItself = true
        for (i in 0..30) go(40.0, 0.0, 5.0)
        assertTrue("the low page is there: ${drive.state.value.copy(plan = null)}", drive.state.value.mayCharge && drive.state.value.offer != null)
        assertEquals("by itself waits at a charger", "p1", drive.state.value.plan?.id)
        assertEquals(emptyList<String>(), taken)
        drive.charges()
        main.idle()
        assertTrue(drive.state.value.charging)
        assertFalse(drive.state.value.asks)
        for (i in 0..90) {
            go(40.0, 0.0, 5.0 + i / 45)
            assertFalse("after ${i * 20} s", drive.state.value.asks)
            assertTrue(drive.state.value.charging)
        }
    }

    @Test
    fun `by itself waits while yabrp asks whether the car charged`() {
        val drive = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, shown::add, autoReplan = { true }, onTaken = taken::add)
        val plan = roadPlan(chargerKm = 40, endKm = 175)
        drive.start(plan)
        var utc = 1_000.0
        fun go(km: Double, kmh: Double, percent: Double? = null) { utc += 20; drive.add(at(km).let { LiveSample(utc, percent, speed = kmh, lat = it.lat, lon = it.lon) }); main.idle() }
        // It needs a third more than planned, stands at the charger, and says nothing from then on.
        for (i in 0..78) go(i * 0.5, 90.0, 90 - i * 0.5 * 0.47 * 1.35)
        for (i in 0..40) go(40.0, 0.0)
        for (i in 1..30) go(40.0 + i * 0.5, 90.0)
        main.until({ !drive.state.value.seeking }) { drive.state.value.copy(plan = null) }
        assertEquals("yabrp asks about the charge", 1, drive.state.value.unseenCharge)
        assertTrue("and there is a plan for the low battery", drive.state.value.offer != null)
        assertEquals("p1", drive.state.value.plan?.id)
        assertEquals(emptyList<String>(), taken)
        // The answer ends the question. With as little as before, the plan counts now.
        drive.charged(70)
        main.idle()
        main.until({ drive.state.value.plan?.id == "p2" }) { drive.state.value.copy(plan = null) }
        assertEquals(1, taken.size)
    }

    @Test
    fun `a new road that failed between two networks is asked for again at once`() {
        // A road where the car really is.
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(polyline = encodePolyline(List(40) { km -> at(20.0 + km, eastKm = 3.0) }), totals = PlanTotals(120_000.0, 500.0, 0.0, 500.0)) }) }
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        val good = url
        url = "http://127.0.0.1:1"
        var utc = 3_000.0
        fun beside(km: Double) { utc += 5; drive.add(at(km, eastKm = 3.0).let { LiveSample(utc, 80.0, lat = it.lat, lon = it.lon) }); main.idle() }
        for (i in 0..3) beside(21.0 + i * 0.1)
        assertTrue("it asked and got nothing, which is no refusal", state.status!!.offRoute && state.noRoad == 0)
        url = good
        beside(21.5)
        assertEquals("without a new network it waits", "p1", state.plan?.id)
        drive.online()
        main.idle()
        assertEquals("p2", state.plan?.id)
    }

    @Test
    fun `a drive that ended while the network changed does not ask again with its position`() {
        for (ends in listOf(false, true)) {
            var asked = 0
            replan = {
                if (asked++ == 0) {
                    if (ends) drive.stop()
                    yabrp.android.networkChanged("another one")
                }
                200 to json.encodeToString(newPlan(it))
            }
            yabrp.android.networkChanged("one")
            demo(roadPlan(), DemoKind.NORMAL, 10.0)
            drive.replan()
            main.idle()
            assertEquals(if (ends) 1 else 2, asked)
        }
        yabrp.android.networkChanged(null)
    }

    @Test
    fun `after Ignore it is quiet, but not when the arrival gets clearly worse`() {
        demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        waitFor { it.offer != null }
        drive.ignore()
        assertFalse(state.asks)
        assertNotNull("the map stays red", state.low)
        val now = state.status!!
        val place = at(60.5).let { LiveSample(now.utc + 5, lat = it.lat, lon = it.lon) }
        // The driver types what the dashboard shows, and it is 12 points less.
        drive.add(place.copy(soc = now.batteryPercent - 12, source = "manual"))
        assertEquals(NoticeKind.LOW_ARRIVAL, state.notice?.kind)
        waitFor { it.offer != null }
    }

    /** The driver types what the dashboard shows after Ignore: [less] points below the battery now. */
    private fun ignoredThenLess(less: Double) {
        demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        waitFor { it.offer != null }
        drive.ignore()
        val now = state.status!!
        drive.add(at(60.5).let { LiveSample(now.utc + 5, now.batteryPercent - less, lat = it.lat, lon = it.lon, source = "manual") })
    }

    @Test
    fun `after Ignore 2 points worse at the same stop is a warning again`() {
        ignoredThenLess(3.0)
        assertEquals(NoticeKind.LOW_ARRIVAL, state.notice?.kind)
    }

    @Test
    fun `after Ignore 1 point worse is still quiet`() {
        ignoredThenLess(1.0)
        assertFalse("${state.copy(plan = null)}", state.asks)
    }

    @Test
    fun `Ignore holds for the same stop in a new road of yabrp, whose warning has another number and start`() {
        var works = false
        replan = { from ->
            if (!works) 503 to """{"code":"SOURCE_UNAVAILABLE","message":"x"}"""
            // The same charger and end, from where the car is, as the car uses it.
            else kmOf(from.lat).let { km -> 200 to json.encodeToString(roadPlan(chargerKm = (140 - km).toInt(), endKm = (200 - km).toInt(), start = from.batteryPercent, fromKm = km).run { copy(id = "p2", plan = plan.copy(correction = from.correction!!)) }) }
        }
        val plan = roadPlan(chargerKm = 140, endKm = 200).run { copy(plan = plan.copy(estimated = true)) }
        val car = demo(plan, DemoKind.MORE_USE, 60.0)
        waitFor { !it.seeking }
        val before = state.notice!!
        val arrival = state.status!!.stops.first().arrivalPercent
        drive.ignore()
        assertFalse(state.asks)
        // Its new road for the guess comes through now.
        works = true
        car.driveTo(64.0) { assertFalse("$arrival ${state.plan?.id} ${state.status?.stops?.first()?.arrivalPercent}", state.asks) }
        assertEquals("p2", state.plan!!.id)
        val low = state.low!!
        assertTrue("another warning for the tracker: $before $low", low.stopIndex != before.stopIndex || low.sinceUtc != before.sinceUtc)
    }

    @Test
    fun `an answer that comes after Ignore waits behind a button and opens no sheet`() {
        // Above 3% at the charger, or "no charger in reach" is news of its own.
        val plan = roadPlan(chargerKm = 140, endKm = 200)
        drive.start(plan, demo = true)
        val car = DemoDrive(plan.plan, DemoKind.MORE_USE, 1_000.0)
        // The question is on its way when the driver taps Ignore.
        while (!state.seeking) { drive.add(car.next()!!); if (!state.seeking) main.idle() }
        drive.ignore()
        main.idle()
        assertFalse("${state.copy(plan = null)}", state.asks)
        assertNull(state.offer)
        val later = state.later!!
        // Before the car is past its first new turn.
        car.driveTo(state.status!!.distanceM / 1000 + 0.5) { assertFalse(state.asks) }
        assertEquals(later, state.later)
        drive.showLater()
        assertTrue(state.asks)
        assertEquals(later.response.id, state.offer?.response?.id)
        assertEquals(NoticeKind.LOW_ARRIVAL, state.notice?.kind)
    }

    @Test
    fun `without a server the question comes anyway, and it asks the server again later`() {
        url = "http://127.0.0.1:1"
        val car = demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        waitFor { !it.seeking }
        assertTrue(state.asks)
        assertNull(state.offer)
        assertEquals(NoOffer.OFFLINE, state.noOffer)
        url = server.url
        car.driveTo(63.0)
        waitFor { it.offer != null }
    }

    @Test
    fun `when no plan works from here, it asks again further on`() {
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(status = PlanStatus.NOTFOUND, reason = "No charger in reach") }) }
        val car = demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        waitFor { !it.seeking }
        assertTrue("the warning stays", state.asks)
        assertNull(state.offer)
        assertEquals(NoOffer.NO_CHARGER, state.noOffer)
        // Only now it may say that there is none.
        val none = state.copy(offer = null, urgency = Urgency(NO_CHARGER_AHEAD, "None on the road ahead."))
        assertEquals("No charger in reach. Drive slowly and look for one.", questionText(none))
        assertEquals("None on the road ahead. It looks for one around you.", questionText(none.copy(seeking = true, noOffer = null)))
        replan = { 200 to json.encodeToString(newPlan(it)) }
        // After each answer without a plan it waits longer, up to 15 minutes (PausesTest).
        var km = 60.0
        while (state.offer == null && km < 100) car.driveTo(++km)
        assertNotNull(state.offer)
    }

    private val noPlan: (ReplanRequest) -> Pair<Int, String> = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(status = PlanStatus.NOTFOUND, reason = "No charger in reach") }) }

    @Test
    fun `when no plan works, it asks after 1, 2, 4 and 8 minutes and not every minute`() {
        val asked = mutableListOf<Double>()
        replan = { asked += state.status!!.utc; noPlan(it) }
        val car = demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        val first = waitFor { !it.seeking }.status!!.utc
        car.driveTo(140.0)
        val waits = asked.zipWithNext { a, b -> b - a }
        println("Asked at ${asked.map { (it - first).toInt() }} s, ${state.status!!.utc - first} s in all")
        assertTrue("$waits", waits.isNotEmpty() && waits.zipWithNext().all { (a, b) -> b >= a - 5 } && waits.first() >= 60)
        assertTrue("${asked.size}", asked.size < (state.status!!.utc - first) / 60 / 2)
    }

    @Test
    fun `an answer that changes nothing is no better plan, also when it is old`() {
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> minutesLeft(state.plan!!.plan, state.status!!).let { left -> plan.copy(totals = PlanTotals(1.0, left, 0.0, left)) } }) }
        val car = demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        var km = 60.0
        while (!(state.notice != null && state.offer == null && !state.seeking) && km < 140) car.driveTo(++km)
        assertNull(state.offer)
        assertEquals(NoOffer.SAME, state.noOffer)
    }

    @Test
    fun `an answer with the same chargers and about the same time changes nothing for the driver`() {
        val plan = roadPlan()
        fun offer(added: Int, saved: Double) = Offer(plan, plan.plan.stops.drop(1).take(added), emptyList(), saved, 0.0, 0.0, 0.0, NoticeKind.LOW_ARRIVAL)
        assertTrue(offer(0, 2.0).changesNothing)
        assertTrue(offer(0, -2.0).changesNothing)
        assertFalse("another charger", offer(1, 0.0).changesNothing)
        assertFalse("5 minutes longer", offer(0, -5.0).changesNothing)
    }

    @Test
    fun `after plans that did not work for the warning, leaving the road still gets a new road at once`() {
        replan = noPlan
        val car = demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        car.driveTo(70.0)
        waitFor { !it.seeking }
        val before = server.asked.count { "/replan" in it.line }
        val utc = state.status!!.utc
        for (i in 0..2) drive.add(at(71.0 + i, eastKm = 3.0).let { LiveSample(utc + 5 + i * 5, lat = it.lat, lon = it.lon) })
        main.idle()
        assertTrue(state.status!!.offRoute)
        assertEquals(before + 1, server.asked.count { "/replan" in it.line })
    }

    @Test
    fun `more battery than planned is a question only when it saves time`() {
        val plan = roadPlan(chargerKm = 60, endKm = 170, start = 45.0)
        fun rich() {
            drive.start(plan)
            // Three in a row, because one that is so far off could be wrong.
            for (i in 0..2) drive.add(at(1.0 + i * 0.1).let { LiveSample(1_000.0 + i * 5, 95.0, lat = it.lat, lon = it.lon) })
        }
        fun total(from: ReplanRequest, minutes: Double) = newPlan(from) { it.copy(totals = PlanTotals(170_000.0, minutes, 0.0, minutes)) }
        replan = { 200 to json.encodeToString(total(it, 200.0)) }
        rich()
        assertEquals(NoticeKind.SURPLUS, state.status!!.notices.single().kind)
        waitFor { !it.seeking }
        assertFalse(state.asks)
        replan = { 200 to json.encodeToString(total(it, 100.0)) }
        rich()
        val offer = waitFor { it.offer != null }.offer!!
        assertEquals(42.0, offer.savedMinutes, 2.0)
        assertTrue(state.asks)
    }

    @Test
    fun `more battery than planned is no news after a charge that the driver made, and is when it comes later`() {
        // A second charger 80 km after the first one.
        val plan = roadPlan(chargerKm = 60, endKm = 200).run {
            val (first, end) = plan.stops[1] to plan.stops[2]
            val there = at(140.0)
            val second = first.copy(name = "Charger B", lat = there.lat, lon = there.lon, distanceM = 80_000.0, driveMinutes = 53.3, arrivalPercent = plan.battery.last { it.distanceM == 140_000.0 }.percent, charger = first.charger!!.copy(id = "b"))
            copy(plan = plan.copy(stops = listOf(plan.stops[0], first, second, end.copy(distanceM = 60_000.0, driveMinutes = 40.0))))
        }
        replan = { 200 to json.encodeToString(newPlan(it) { new -> new.copy(totals = PlanTotals(100_000.0, 1.0, 0.0, 1.0)) }) }
        var utc = 1_000.0
        fun drive(km: Double, percent: Double, kmh: Double = 90.0) { utc += 40; at(km).let { drive.add(LiveSample(utc, percent, speed = kmh, lat = it.lat, lon = it.lon)) }; main.idle() }
        fun charge(to: Double) {
            server.asked.clear()
            drive.start(plan)
            for (km in 50..60) drive(km.toDouble(), plan.plan.battery.last { it.distanceM == km * 1000.0 && it.percent < 80 }.percent)
            for (i in 0..30) drive(60.0, to, kmh = 0.0)
            // Before the charge it may ask, because the driver could skip that stop.
            server.asked.clear()
        }
        fun left(km: Int) = 80 - (km - 60) * (80 - plan.plan.stops[2].arrivalPercent!!) / 80
        charge(98.0)
        for (km in 61..100) drive(km.toDouble(), left(km) + 18)
        assertEquals("the tracker sees it", NoticeKind.SURPLUS, state.status!!.notices.single().kind)
        assertNull(state.notice)
        assertEquals("and no plan is asked for", emptyList<String>(), server.asked.map { it.line }.filter { "/replan" in it })
        // It charged as planned, and the battery lasts better than planned on the way.
        charge(80.0)
        for (km in 61..100) drive(km.toDouble(), left(km) + if (km < 80) 0.0 else 20.0)
        main.until({ server.asked.any { "/replan?why=surplus" in it.line } }) { state.copy(plan = null) }
    }

    @Test
    fun `more battery that saved no time is asked about again after 30 minutes or 3 points, and not before`() {
        replan = { 200 to json.encodeToString(newPlan(it) { new -> new.copy(totals = PlanTotals(170_000.0, 900.0, 0.0, 900.0)) }) }
        fun asked() = server.asked.count { "why=surplus" in it.line }
        var utc = 1_000.0
        fun drive(from: Int, to: Int, more: Double) = (from..to).forEach { i ->
            utc += 8
            at(i * 0.2).let { drive.add(LiveSample(utc, 45 - i * 0.2 * 0.46875 + more, speed = 90.0, lat = it.lat, lon = it.lon)) }
            main.idle()
        }
        drive.start(roadPlan(chargerKm = 60, endKm = 170, start = 45.0))
        drive(0, 20, 30.0)
        waitFor { asked() == 1 && !it.seeking }
        // The surplus ends and comes back, so for the tracker it is a new one.
        drive(21, 60, 0.0)
        assertTrue(state.status!!.notices.isEmpty())
        drive(61, 100, 30.0)
        assertEquals(NoticeKind.SURPLUS, state.status!!.notices.single().kind)
        assertEquals("the same surplus as before", 1, asked())
        drive(101, 140, 0.0)
        drive(141, 180, 36.0)
        waitFor { asked() == 2 }
    }

    @Test
    fun `off the road it follows a new one without a question`() {
        val beside = encodePolyline(List(40) { at(20.0 + it, eastKm = 3.0) })
        // Not faster than the first one, so more battery than planned is no question either.
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(polyline = beside, totals = PlanTotals(120_000.0, 500.0, 0.0, 500.0)) }) }
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        for (i in 0..2) drive.add(at(21.0 + i, eastKm = 3.0).let { LiveSample(3_000.0 + i * 5, 80.0, lat = it.lat, lon = it.lon) })
        main.idle()
        assertEquals("p2", state.plan!!.id)
        assertFalse(state.asks)
        assertNull(state.message)
    }

    /** On board for this many minutes, at 25 km/h and 3 km beside the road of the plan. A fix every 5 seconds. */
    private fun sail(minutes: Int, after: () -> Unit = {}) {
        for (i in 0 until minutes * 12) {
            drive.add(at(21.0 + i * 0.03, eastKm = 4.0).let { LiveSample(3_000.0 + i * 5, 80.0, lat = it.lat, lon = it.lon, speed = 25.0) })
            // The answer comes before the next fix.
            main.idle()
            after()
        }
    }

    @Test
    fun `a car beside each new road asks at most every 30 s, and at once when it turns into another road`() {
        // Each new road leads east from the car, and the car goes on to the north beside it.
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(polyline = encodePolyline(List(40) { i -> at(kmOf(it.lat), eastKm = i.toDouble()) })) }) }
        drive.start(roadPlan())
        val asked = mutableListOf<Double>()
        var utc = 1_000.0
        fun fix(km: Double, eastKm: Double = 0.0, check: Boolean = true) {
            utc += 5
            val before = server.asked.count { "/replan" in it.line }
            drive.add(at(km, eastKm).let { LiveSample(utc, 80.0, speed = 80.0, lat = it.lat, lon = it.lon) })
            // As Driving does after three positions without a turn of the plan.
            if (check) drive.reroute(PlanWhy.BESIDE_ROAD)
            main.idle()
            if (server.asked.count { "/replan" in it.line } > before) asked += utc
        }
        for (i in 0 until 30) fix(1.0 + i * 0.11)
        val waits = asked.zipWithNext { a, b -> b - a }
        assertTrue("$waits", asked.size in 3..6 && waits.all { it >= 30 })
        // Right after a question it turns west, into another road.
        var km = 4.3
        repeat(12) { if (asked.last() != utc) fix(km.also { km += 0.11 }) }
        assertEquals(utc, asked.last(), 0.0)
        val last = asked.last()
        fix(km - 0.11, eastKm = -0.11, check = false)
        fix(km - 0.11, eastKm = -0.22)
        assertEquals("at once after the turn", last + 10, asked.last(), 0.0)
    }

    @Test
    fun `new roads that never fit are asked for at most every 90 s while the car moves`() {
        // The road of each answer is far away, as on a ship. 8 minutes at 25 km/h.
        drive.start(roadPlan())
        sail(8)
        val asked = server.asked.count { "/replan" in it.line }
        assertTrue("$asked", asked in 3..7)
        assertEquals("p1", state.plan!!.id)
    }

    @Test
    fun `a plan that starts on the ship is taken at once, and then it is quiet`() {
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(startsOnShip = true) }) }
        drive.start(roadPlan())
        sail(8) { if (state.plan!!.id == "p2") assertTrue("${state.status}", state.status!!.run { onFerry && !offRoute } && !state.asks && state.atPort) }
        assertEquals("p2", state.plan!!.id)
        assertEquals(1, server.asked.count { "/replan" in it.line })
        assertTrue(carText(state).title, carText(state).title.startsWith("On the ferry"))
    }

    @Test
    fun `after two answers without a road the screen stays calm, until there is one`() {
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(status = PlanStatus.NOTFOUND, reason = "No road") }) }
        val seen = mutableListOf<Pair<Boolean, Boolean>>()
        var i = 0
        // A ferry that the plan does not have, for ten minutes.
        fun sail(until: Int) {
            while (i < until) {
                drive.add(at(21.0 + i * 0.05, eastKm = 3.0).let { LiveSample(3_000.0 + i * 5, 80.0, lat = it.lat, lon = it.lon) })
                seen += state.looksForRoad to state.foundNoRoad
                main.idle()
                seen += state.looksForRoad to state.foundNoRoad
                i++
            }
        }
        sail(120)
        assertTrue("it goes on trying", server.asked.count { "/replan" in it.line } > 3)
        assertEquals("looks twice, and then only says so", listOf(false to false, true to false, false to false, true to false, false to true), seen.fold(emptyList<Pair<Boolean, Boolean>>()) { all, one -> if (all.lastOrNull() == one) all else all + one })
        assertEquals("No new road yet", carText(state).title)
        assertTrue(carText(state).text, "On the water? yabrp goes on when you land." in carText(state).text)
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(polyline = encodePolyline(List(40) { km -> at(20.0 + km, eastKm = 3.0) })) }) }
        sail(200)
        assertEquals("p2", state.plan!!.id)
        assertFalse(state.foundNoRoad)
    }

    /** What the server gives when its road service does not answer: straight lines from the car, and no turns. */
    private fun guessed(from: ReplanRequest) = newPlan(from) { it.copy(estimated = true, turns = emptyList(), polyline = encodePolyline(listOf(yabrp.shared.geo.LatLon(from.lat, from.lon), at(120.0)))) }

    @Test
    fun `a guess never takes the place of a real road by itself, wherever the car is`() {
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        replan = { 200 to json.encodeToString(guessed(it)) }
        for (i in 0..60) {
            drive.add(at(21.0 + i * 0.1, eastKm = 3.0).let { LiveSample(3_000.0 + i * 5, 80.0, lat = it.lat, lon = it.lon) })
            main.idle()
        }
        assertTrue(server.asked.any { "/replan" in it.line })
        assertEquals("p1", state.plan!!.id)
        assertFalse(state.guess)
    }

    @Test
    fun `with a guess it asks for the real road by itself, and says why there are no turns`() {
        val guess = roadPlan().run { copy(id = "guess", plan = plan.copy(estimated = true, turns = emptyList())) }
        replan = { 200 to json.encodeToString(guessed(it)) }
        demo(guess, DemoKind.NORMAL, 10.0)
        assertEquals("guess", state.plan!!.id)
        assertTrue(carText(state).text, "No turns yet, the road is a guess" in carText(state).text)
        assertFalse("no sign that comes and goes", state.looksForRoad)
        val asked = server.asked.count { "/replan" in it.line }
        // 10 km take 400 seconds.
        assertTrue("$asked", asked in 2..8)
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(totals = PlanTotals(120_000.0, 500.0, 0.0, 500.0)) }) }
        for (i in 0..40) {
            drive.add(at(10.1 + i * 0.125).let { LiveSample(state.status!!.utc + 5, lat = it.lat, lon = it.lon, speed = 90.0) })
            main.idle()
        }
        assertEquals("p2", state.plan!!.id)
        assertFalse(state.guess)
        assertFalse(state.asks)
    }

    @Test
    fun `with a guess the next question waits at most 90 s or 2 km while the car drives`() {
        replan = { 200 to json.encodeToString(guessed(it)) }
        drive.start(roadPlan().run { copy(id = "guess", plan = plan.copy(estimated = true, turns = emptyList())) })
        val asked = mutableListOf<Double>()
        for (i in 0..120) {
            val utc = 1_000.0 + i * 5
            // 90 km/h.
            drive.add(at(i * 0.125).let { LiveSample(utc, 80.0, lat = it.lat, lon = it.lon, speed = 90.0) })
            main.idle()
            if (server.asked.count { "/replan" in it.line } > asked.size) asked += utc
        }
        assertTrue("$asked", asked.size >= 4)
        assertTrue("$asked", asked.zipWithNext().all { (a, b) -> b - a <= 90.0 + 5 })
    }

    @Test
    fun `a real road takes the place of a guess, also when the car has to drive to it first`() {
        val guess = roadPlan().run { copy(id = "guess", plan = plan.copy(estimated = true, turns = emptyList())) }
        // The real road begins 300 m east of the car.
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(polyline = encodePolyline(List(80) { km -> at(kmOf(it.lat) + km, eastKm = 0.3) }), totals = PlanTotals(120_000.0, 500.0, 0.0, 500.0)) }) }
        demo(guess, DemoKind.NORMAL, 3.0)
        assertEquals("p2", state.plan!!.id)
        assertTrue(state.toRoad)
        assertTrue(carText(state).text, "Drive to the road" in carText(state).text)
        assertFalse(state.looksForRoad || state.foundNoRoad)
        val now = state.status!!.utc
        drive.add(at(3.5, eastKm = 0.3).let { LiveSample(now + 20, lat = it.lat, lon = it.lon, speed = 50.0) })
        assertFalse("it is there", state.toRoad)
        assertFalse(carText(state).text, "Drive to the road" in carText(state).text)
    }

    @Test
    fun `a guess is dashed on the map, and a real road is not`() {
        val guess = roadPlan().run { copy(plan = plan.copy(estimated = true, turns = emptyList())) }
        demo(roadPlan(), DemoKind.NORMAL, 3.0)
        assertFalse(driveScene(state).estimate)
        assertTrue(driveScene(state.copy(plan = guess)).estimate)
        assertTrue(yabrp.android.scene(guess.plan).estimate)
    }

    @Test
    fun `at sea it refuses far roads and guesses, and takes the plan that starts at the port`() {
        // The first real drive: roads on land, then a guess that begins at the car. A newer server knows the ship.
        val answers = ArrayDeque<(yabrp.shared.plan.Plan) -> yabrp.shared.plan.Plan>(
            listOf({ it }, { it }, { it.copy(estimated = true, turns = emptyList()) }, { it.copy(startsOnShip = true) }),
        )
        val taken = mutableListOf<String>()
        replan = { from -> (answers.removeFirstOrNull() ?: { it }).let { change -> 200 to json.encodeToString(newPlan(from, change).copy(id = "p${5 - answers.size}")) } }
        drive.start(roadPlan())
        sail(12) { state.plan!!.id.let { if (it !in taken) taken += it } }
        assertEquals(listOf("p1", "p5"), taken)
        assertTrue("${state.status}", state.status!!.onFerry && !state.asks && !state.toRoad && state.noRoad == 0)
    }

    private fun fix(km: Double, seconds: Int, speed: Double = 50.0) = drive.add(at(km).let { LiveSample(9_000.0 + seconds, 62.0, lat = it.lat, lon = it.lon, speed = speed) })

    @Test
    fun `past the charger the new road leads back to it, and no plan goes on without a charge`() {
        drive.start(roadPlan(chargerKm = 60, endKm = 120))
        for (i in 0..30) fix(59.0 + i * 0.03, i * 5)
        assertEquals(1, state.status!!.chargeStop)
        // It drives on for 600 m and turns round.
        for (i in 0..20) fix(60.0 + i * 0.03, 200 + i * 5).also { main.idle() }
        val asked = server.asked.filter { "/replan" in it.line }.map { json.decodeFromString<ReplanRequest>(it.body) }.filter { kmOf(it.lat) > 60.05 }
        assertTrue("$asked", asked.isNotEmpty() && asked.all { it.via?.label == "Charger A" && it.via!!.chargeHere && it.aheadM == 0.0 })
        assertNull(state.offer)
        assertFalse(state.asks)
    }

    @Test
    fun `the driver can go on without the charger, or go back to it`() {
        drive.start(roadPlan(chargerKm = 60, endKm = 120))
        for (i in 0..30) fix(59.0 + i * 0.03, i * 5)
        drive.goOn(1)
        assertNull(state.status!!.chargeStop)
        assertEquals(2, state.status!!.stops.first().index)
        for (i in 0..60) fix(60.0 + i * 0.05, 200 + i * 5).also { main.idle() }
        assertTrue(server.asked.filter { "/replan" in it.line }.none { json.decodeFromString<ReplanRequest>(it.body).via != null })
    }

    @Test
    fun `another charger is one tap, and then a question`() {
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        drive.without("Charger A")
        val offer = waitFor { it.offer != null }.offer!!
        assertNull(offer.kind)
        assertEquals(setOf("Charger A"), json.decodeFromString<ReplanRequest>(server.asked.last { "/replan" in it.line }.body).without)
        drive.ignore()
        assertNull(state.offer)
        assertEquals("p1", state.plan!!.id)
    }

    @Test
    fun `after a restart of the server the new plan still has what the driver chose`() {
        replan = { 404 to """{"code":"NOT_FOUND","message":"x"}""" }
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        drive.goTo(yabrp.shared.plan.Stop(60.5, 10.0, "Charger B", chargeHere = true))
        waitFor { it.offer != null }
        val asked = json.decodeFromString<PlanRequest>(server.asked.last { "/plans?" in it.line }.body)
        assertEquals(listOf("Your position", "Charger B", "End"), asked.stops.map { it.label })
        assertTrue(asked.stops[1].chargeHere)
        drive.ignore()
        drive.without("Charger A")
        waitFor { it.offer != null }
        assertTrue("Charger A" in json.decodeFromString<PlanRequest>(server.asked.last { "/plans?" in it.line }.body).preferences.excludedChargers)
    }

    private fun askForFarville(): Offer {
        replan = { 200 to json.encodeToString(farPlan(kmOf(it.lat), it.batteryPercent)) }
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        drive.goTo(yabrp.shared.plan.Stop(at(60.0, 500.0).lat, at(60.0, 500.0).lon, "Farville, Nowhere"))
        return waitFor { it.offer != null }.offer!!
    }

    @Test
    fun `the question after Add stop begins with the new place, and says what it costs`() {
        askForFarville()
        assertEquals("+ Farville", questionTitle(state))
        assertTrue(questionText(state), Regex("\\d+ h( \\d+ min)? longer, 11 more charge stops\\. Arrive (\\w{3} )?\\d\\d:\\d\\d with 20%\\. Add Charger E1 and 11 more, 9 h\\. Leave out Charger A").matches(questionText(state)))
        drive.ignore()
        drive.without("Charger A")
        waitFor { it.offer != null }
        assertTrue("nothing was added", questionTitle(state).endsWith("longer"))
    }

    @Test
    fun `the map of a question has the whole new way, the old one pale, and the new place by its name`() {
        val offer = askForFarville()
        val scene = driveScene(state)
        fun near(a: Pair<Double, Double>, km: Double, east: Double = 0.0) = yabrp.shared.geo.distanceM(yabrp.shared.geo.LatLon(a.first, a.second), at(km, east)) < 1_000
        assertTrue("to the destination and not only to the first charger", near(scene.road.last(), 180.0) && scene.road.any { near(it, 60.0, 500.0) })
        assertTrue("the old way", scene.others.single().let { near(it.first(), 20.0) && near(it.last(), 180.0) })
        assertEquals("Farville", scene.pins.single { near(it.lat to it.lon, 60.0, 500.0) }.text)
        // Twelve chargers side by side hide each other.
        assertTrue("${scene.pins.map { it.name }}", scene.pins.size in 4..11 && scene.pins.any { it.name == "Charger A" && it.failed })
        // A low battery is about the way to the first charger.
        val low = state.copy(offer = offer.copy(kind = NoticeKind.LOW_ARRIVAL))
        assertTrue(near(driveScene(low).road.last(), 60.0, 500.0 / 7))
        // The way back to a charger, or another road, is about the next turn.
        assertTrue(near(driveScene(state.copy(offer = offer.copy(stop = null, near = true))).road.last(), 60.0, 500.0 / 7))
    }

    @Test
    fun `Undo brings the old plan back as it was, without a call`() {
        val offer = askForFarville()
        val old = state
        drive.accept()
        assertEquals("far", state.plan!!.id)
        assertEquals(offer.stop, state.undo)
        val calls = server.asked.size
        // The car drives on for 2 km before the driver sees it.
        for (i in 1..8) drive.add(at(kmOf(old.position!!.lat) + 0.25).let { LiveSample(old.status!!.utc + i * 10, old.status!!.batteryPercent - i * 0.1, speed = 90.0, lat = it.lat + (i - 1) * 0.25 / 111.19, lon = it.lon) })
        drive.undo()
        assertEquals("p1", state.plan!!.id)
        assertEquals("p1", shown.last().id)
        assertNull(state.undo)
        assertEquals(calls, server.asked.size)
        assertEquals(old.status!!.distanceM + 2_000, state.status!!.distanceM, 100.0)
        assertEquals(old.status!!.stops.map { it.index }, state.status!!.stops.map { it.index })
        assertEquals(old.status!!.stops.first().arrivalPercent, state.status!!.stops.first().arrivalPercent, 1.0)
        assertFalse(state.asks || state.status!!.offRoute)
        drive.undo()
        assertEquals("only once", "p1", state.plan!!.id)
    }

    @Test
    fun `the pins of the chargers that go away hide no other`() {
        askForFarville()
        drive.accept()
        replan = { 200 to json.encodeToString(newPlan(it)) }
        drive.leaveOut(7)
        waitFor { it.offer != null }
        assertEquals(12, state.offer!!.removed.size)
        val scene = driveScene(state)
        assertTrue("${scene.pins.map { it.name }}", scene.pins.size in 3..6)
        assertTrue("the old way", scene.others.single().any { it.second > 18 })
    }

    @Test
    fun `Undo goes away after 5 minutes, and with another new plan`() {
        askForFarville()
        drive.accept()
        drive.tick(5_299.0)
        assertNotNull(state.undo)
        drive.tick(5_301.0)
        assertNull(state.undo)
        drive.undo()
        assertEquals("far", state.plan!!.id)
        drive.goTo(yabrp.shared.plan.Stop(at(60.0, 500.0).lat, at(60.0, 500.0).lon, "Farville, Nowhere"))
        waitFor { it.offer != null }
        drive.accept()
        assertNotNull(state.undo)
        drive.replan()
        waitFor { !it.replanning }
        assertNull(state.undo)
    }

    @Test
    fun `after a restart of the server the stop that goes out is out of the new plan too`() {
        askForFarville()
        drive.accept()
        replan = { 404 to """{"code":"NOT_FOUND","message":"x"}""" }
        drive.leaveOut(state.plan!!.plan.stops.indexOfFirst { it.name == "Farville" })
        waitFor { !it.seeking }
        assertEquals(listOf("Your position", "End"), json.decodeFromString<PlanRequest>(server.asked.last { "/plans?" in it.line }.body).stops.map { it.label })
    }

    @Test
    fun `charging ends when the car drives away`() {
        val plan = roadPlan()
        demo(plan, DemoKind.NORMAL, 99.0)
        val utc = state.status!!.utc
        fun sample(km: Double, speed: Double, seconds: Int) = drive.add(at(km).let { LiveSample(utc + seconds, 60.0, lat = it.lat, lon = it.lon, speed = speed) })
        sample(99.8, 60.0, 30)
        assertFalse("it still drives", state.atCharger)
        sample(100.0, 0.0, 60)
        assertTrue(state.atCharger)
        sample(100.1, 40.0, 1_000)
        assertFalse(state.atCharger)
        assertEquals("End", facts(state).next)
    }

    @Test
    fun `a DC charge read by the dongle is the charge, and warns about nothing`() = chargeRead(dcfc = 1, everyS = 30, kw = 38.0)

    /** With "Read battery while charging" on, AC rounds come every 60 seconds and say that it is not DC. */
    @Test
    fun `an AC charge read by the dongle is the charge too`() = chargeRead(dcfc = 0, everyS = 60, kw = 11.0)

    private fun chargeRead(dcfc: Int, everyS: Int, kw: Double) {
        drive.start(roadPlan())
        var utc = 5_000.0
        for (i in 0..200) drive.add(at(i * 0.5).let { LiveSample(utc, 90 - i * 0.5 * 0.46875, lat = it.lat, lon = it.lon, speed = 90.0) }.also { utc += 20 })
        drive.add(at(100.0).let { LiveSample(utc, lat = it.lat, lon = it.lon, speed = 0.0) })
        assertTrue(state.atCharger)
        val left = mutableListOf<Double>()
        // As the reader sends it: no position, power negative while charging.
        for (round in 0..74) {
            utc += everyS
            drive.add(LiveSample(utc, 43.0 + round * 0.5, power = -kw, isCharging = 1, isDcfc = dcfc, source = "obd"))
            main.idle()
            assertTrue(state.charging)
            assertNull(state.notice)
            assertNull(state.low)
            assertFalse(state.replanning)
            left += state.chargeMinutesLeft()
        }
        assertEquals(80.0, state.status!!.batteryPercent, 0.5)
        assertTrue(state.status!!.batteryLive)
        assertEquals(left.sortedDescending(), left)
        assertEquals(0.0, left.last(), 0.01)
        assertEquals("${kw.toInt()} kW", chargeKw(LiveSample(utc, power = -kw, isCharging = 1, isDcfc = dcfc), utc + everyS))
        assertNull("too old", chargeKw(LiveSample(utc, power = -kw, isCharging = 1, isDcfc = dcfc), utc + 120))
        assertTrue(server.asked.none { "/replan" in it.line })
    }

    @Test
    fun `an estimate stays an estimate after a replan`() {
        replan = { 200 to json.encodeToString(newPlan(it)) }
        drive.start(roadPlan())
        for (i in 0..200) drive.add(at(i * 0.01).let { LiveSample(5_000.0 + i * 5, lat = it.lat, lon = it.lon) })
        drive.replan()
        waitFor { it.plan?.id == "p2" && !it.replanning }
        assertFalse(state.status!!.batteryLive)
        assertNull(state.status!!.batteryAgeS)
    }

    @Test
    fun `a new plan tells only what the driver does not know yet`() {
        val plan = roadPlan().let { it.copy(plan = it.plan.copy(note = "No weather forecast")) }
        for ((note, said) in listOf("No weather forecast" to false, "You arrive at the first charger with 4%" to true)) {
            replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(note = note) }) }
            demo(plan, DemoKind.NORMAL, 10.0)
            drive.replan()
            waitFor { it.plan?.id == "p2" && !it.replanning }
            assertEquals(said, note in state.message!!)
        }
    }

    @Test
    fun `a new plan that fails keeps the old one`() {
        replan = { 200 to json.encodeToString(newPlan(it) { plan -> plan.copy(status = PlanStatus.NOTFOUND, reason = "No charger in reach") }) }
        demo(roadPlan(chargerKm = 150, endKm = 200), DemoKind.MORE_USE, 60.0)
        drive.replan()
        waitFor { !it.replanning }
        assertEquals("p1", state.plan!!.id)
        assertTrue("No charger in reach" in state.message!!)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun `without a server it says what to do`() {
        demo(roadPlan(chargerKm = 150, endKm = 200, others = listOf(90)), DemoKind.MORE_USE, 60.0)
        url = "http://127.0.0.1:1"
        drive.replan()
        waitFor { !it.replanning }
        assertEquals("p1", state.plan!!.id)
        assertTrue(state.message!!, "No connection to your server" in state.message!!)
        assertTrue(state.message!!, "Charger at 90" in state.message!!)
    }

    @Test
    fun `a server that forgot the plan makes a new one from here`() {
        replan = { 409 to """{"code":"NO_LIVE","message":"older than 24 hours"}""" }
        demo(roadPlan(), DemoKind.NORMAL, 50.0)
        drive.replan()
        waitFor { it.plan?.id == "p3" }
        val request = json.decodeFromString<PlanRequest>(server.asked.last().body)
        assertEquals("End", request.stops.last().label)
        assertEquals(2, request.stops.size)
        assertEquals(at(50.0).lat, request.stops.first().lat, 0.01)
    }

    @Test
    fun `a server that forgot the plan still charges near the place where the driver stays`() {
        replan = { 409 to """{"code":"NO_LIVE","message":"older than 24 hours"}""" }
        val plan = nearPlan()
        demo(plan, DemoKind.NORMAL, 50.0)
        drive.replan()
        waitFor { it.plan?.id == "p3" }
        val stop = json.decodeFromString<PlanRequest>(server.asked.last().body).stops[1]
        val charger = plan.plan.stops[1].charger!!
        assertEquals("Mall, Town", stop.label)
        assertEquals(yabrp.shared.plan.ChargeNear(charger.id, charger.plug), stop.chargeNear)
        assertEquals(65.0, stop.stayMinutes!!, 0.0)
        assertFalse("else the stay and the walk are lost", stop.chargeHere)
    }

    @Test
    fun `a wish for the next stop does not double it when the server forgot the plan`() {
        replan = { 409 to """{"code":"NO_LIVE","message":"older than 24 hours"}""" }
        val plan = nearPlan()
        val place = plan.copy(plan = plan.plan.copy(stops = plan.plan.stops.mapIndexed { i, it -> if (i == 1) it.copy(charger = null, walkM = null, chargeMinutes = 0.0) else it }))
        // With a charger near it, without one after "No", and a place where nothing charges.
        for ((trip, near) in listOf(plan to plan.plan.stops[1].asStop().chargeNear, plan to yabrp.shared.plan.ChargeNear(), place to null)) {
            demo(trip, DemoKind.NORMAL, 50.0)
            val mall = trip.plan.stops[1]
            val before = server.asked.size
            drive.via(yabrp.shared.plan.Stop(mall.lat, mall.lon, mall.name, minArrivalPercent = 30.0, chargeNear = near))
            main.idle()
            val stops = json.decodeFromString<PlanRequest>(server.asked.drop(before).last { "/plans?" in it.line }.body).stops
            assertEquals(listOf("Your position", "Mall, Town", "End"), stops.map { it.label })
            assertEquals(30.0, stops[1].minArrivalPercent!!, 0.0)
            assertEquals("the stay stays", 65.0, stops[1].stayMinutes!!, 0.0)
            assertEquals(near, stops[1].chargeNear)
            drive.stop()
        }
    }

    @Test
    fun `a server that forgot the plan hears the wishes for the stops again`() {
        replan = { 409 to """{"code":"NO_LIVE","message":"older than 24 hours"}""" }
        val asks = yabrp.shared.plan.StopAsks(minArrivalPercent = 30.0, chargeToPercent = 100.0, stayMinutes = 65.0)
        val plan = nearPlan().run { copy(plan = plan.copy(stops = plan.stops.mapIndexed { i, it -> if (i == 1) it.copy(wishes = asks) else it })) }
        demo(plan, DemoKind.NORMAL, 50.0)
        drive.replan()
        waitFor { it.plan?.id == "p3" }
        val stop = json.decodeFromString<PlanRequest>(server.asked.last().body).stops[1]
        assertEquals(asks.copy(chargeNear = plan.plan.stops[1].asStop().chargeNear), yabrp.shared.plan.StopAsks(stop.minArrivalPercent, stop.chargeToPercent, stop.leaveAt, stop.stayMinutes, stop.chargeNear, stop.stayCharge))
    }

    @Test
    fun `without a position there is no replan`() {
        drive.start(roadPlan())
        drive.replan()
        assertFalse(state.replanning)
        assertTrue("position" in state.message!!)
    }

    @Test
    fun `a battery typed by the driver is shown as typed, and corrects the arrival`() {
        drive.start(roadPlan())
        for (i in 0..400) drive.add(at(i * 0.1).let { LiveSample(5_000.0 + i * 4, lat = it.lat, lon = it.lon) })
        assertEquals("estimate from the plan", facts(state).source)
        val before = state.status!!.stops.first().arrivalPercent
        val typing = LiveDrive(CoroutineScope(SupervisorJob() + main), { YabrpClient(url, "") }, { "e-golf" }, shown::add) { 6_610.0 }
        typing.start(roadPlan())
        for (i in 0..400) typing.add(at(i * 0.1).let { LiveSample(5_000.0 + i * 4, lat = it.lat, lon = it.lon) })
        typing.type(66)
        val now = typing.state.value
        assertEquals("typed by you", facts(now).source)
        assertEquals("66%", facts(now).battery)
        assertTrue(now.status!!.stops.first().arrivalPercent < before - 4)
        assertEquals("the car needs more than planned", now.reason?.let { if ("needs more" in it || "used more" in it) "the car needs more than planned" else it })
        for (i in 401..600) typing.add(at(i * 0.1).let { LiveSample(5_000.0 + i * 4, lat = it.lat, lon = it.lon) })
        assertTrue(facts(typing.state.value).source, facts(typing.state.value).source.startsWith("estimate, typed by you"))
        assertFalse(typing.state.value.liveLost)
    }

    // Lost data

    @Test
    fun `a lost dongle becomes an estimate, and after 10 minutes it is news`() {
        demo(roadPlan(), DemoKind.LOST_DONGLE, 40.0)
        assertFalse(state.liveLost)
        assertFalse(state.status!!.batteryLive)
        demo(roadPlan(), DemoKind.LOST_DONGLE, 80.0)
        assertTrue(state.liveLost)
        assertEquals(state.status!!.expectedPercent, state.status!!.batteryPercent, 2.0)
    }

    @Test
    fun `no position for a minute is said`() {
        drive.start(roadPlan())
        drive.tick(5_030.0)
        assertFalse(state.noGps)
        drive.tick(5_070.0)
        assertTrue(state.noGps)
        drive.add(at(0.0).let { LiveSample(5_071.0, lat = it.lat, lon = it.lon) })
        assertFalse(state.noGps)
    }

    @Test
    fun `it ends by itself half an hour after the arrival`() {
        val demo = demo(roadPlan(), DemoKind.NORMAL, 179.9)
        repeat(100) { demo.next()?.let(drive::add) }
        assertTrue(state.arrived)
        assertEquals("You have arrived", facts(state).arrival)
        drive.tick(demo.utc + 1_700)
        assertTrue(state.running)
        drive.tick(demo.utc + 1_900)
        assertFalse(state.running)
    }

    // The server

    private fun reply(request: LiveRequest, tracker: PlanResponse) = yabrp.shared.live.TripTracker(tracker.plan).run {
        request.samples.forEach(::add)
        LiveReply("p1", status(), emptyList(), 0, 1, if (request.profileVersion == 1) null else roadProfile(180, airWh = 60))
    }

    @Test
    fun `samples go to the server, and its new forecast comes back as a reason`() {
        val plan = roadPlan()
        live = { 200 to json.encodeToString(reply(it, plan)) }
        drive.start(plan)
        val demo = DemoDrive(plan.plan, DemoKind.NORMAL, 1_000.0)
        demo.driveTo(10.0)
        runBlocking { drive.flush() }
        assertEquals("more wind than forecast", state.reason)
        demo.driveTo(12.0)
        runBlocking { drive.flush() }
        assertEquals(1, json.decodeFromString<LiveRequest>(server.asked.last().body).profileVersion)
    }

    @Test
    fun `without a signal the samples wait, in calls of 200`() {
        val plan = roadPlan()
        val sizes = mutableListOf<Int>()
        live = { sizes += it.samples.size; 200 to json.encodeToString(reply(it, plan)) }
        url = "http://127.0.0.1:1"
        drive.start(plan)
        val demo = DemoDrive(plan.plan, DemoKind.NORMAL, 1_000.0)
        repeat(450) { drive.add(demo.next()!!) }
        runBlocking { drive.flush() }
        assertTrue(sizes.isEmpty())
        url = server.url
        runBlocking { drive.flush() }
        assertEquals(listOf(200, 200, 50), sizes)
    }

    @Test
    fun `a server that forgot the plan still gets the battery`() {
        drive.start(roadPlan())
        drive.add(LiveSample(1_000.0, 80.0))
        runBlocking { drive.flush() }
        assertEquals(listOf("/live", "/telemetry"), server.asked.map { "/" + it.line.substringBefore(" HTTP").substringAfterLast("/") })
    }

    @Test
    fun `outside a trip a sample goes to the server without a plan`() {
        drive.add(LiveSample(1_000.0, 80.0))
        runBlocking { drive.flush() }
        assertTrue("/telemetry" in server.asked.single().line)
        assertNull(state.status)
    }

    @Test
    fun `a demo sends nothing`() {
        demo(roadPlan(), DemoKind.NORMAL, 20.0)
        runBlocking { drive.flush() }
        drive.stop()
        runBlocking { drive.flush() }
        assertEquals(0, server.asked.size)
    }
}
