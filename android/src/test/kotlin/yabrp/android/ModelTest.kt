package yabrp.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.RoadReply
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.geo.decodePolyline
import yabrp.shared.plan.StayCharge
import yabrp.shared.plan.StayHint
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.Amenity
import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.Preferences
import yabrp.shared.api.VehicleSummary
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.car.CarValues
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanTotals
import java.util.concurrent.CountDownLatch

class ModelTest {
    private val saved = mutableMapOf<String, String>()
    private val store = object : Store {
        override fun get(name: String) = saved[name]
        override fun set(name: String, value: String?) { if (value == null) saved -= name else saved[name] = value }
    }
    private var position: Pair<Double, Double>? = 59.91 to 10.75
    private var status = """{"version":"1","sources":"dev","chargers":10,"chargerAgeS":60}"""
    private var plan = Plan(PlanStatus.OK, stops = TRIP, alternatives = listOf(PlanAlternative(TRIP.take(2) + TRIP.last(), PlanTotals(1.0, 1.0, 1.0, 1.0))))
    private var found = """[{"label":"Trondheim, Norway","lat":63.43,"lon":10.4,"placeId":"t1"}]"""
    private var clock = 1_000L
    private var links = { url: String -> listOf(url) }

    private val main = MainThread()
    private val life = SupervisorJob()

    /** Holds the answer to a plan until the test lets it go. */
    private var gate = CountDownLatch(0)

    private var good = "good"

    /** A straight road of 254 km to the north, and chargers along it. */
    private val road = Json.encodeToString(RoadReply(encodePolyline(listOf(LatLon(59.91, 10.75), LatLon(62.19, 10.75))), 254_000.0, 170.0))
    private val chargers = Json.encodeToString(
        listOf(40 to 150.0, 90 to 50.0, 100 to 150.0, 130 to 300.0).map { (km, kw) -> FoundCharger(CHARGER.copy(id = "c$km", name = "Charger $km", powerKw = kw), 59.91 + km / 111.2, 10.75, km * 1000.0, 50.0) },
    )

    /** The first answers to a plan. */
    private val answers = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private var cars = """[{"id":"e-golf","name":"e-Golf"}]"""
    private var refuses = false
    private val server = TinyServer { asked ->
        when {
            asked.headers["authorization"] != "Bearer $good" -> 401 to """{"code":"UNAUTHORIZED","message":"x"}"""
            "/status" in asked.line -> 200 to status
            "/vehicles" in asked.line -> 200 to cars
            refuses && "/plans" in asked.line -> 400 to """{"code":"BAD_REQUEST","message":"The server does not know this car"}"""
            "/search" in asked.line && "nowhere" in asked.body -> 503 to """{"code":"SOURCE_UNAVAILABLE","message":"The search does not answer"}"""
            "/search" in asked.line -> 200 to found
            "/road" in asked.line -> 200 to road
            "/chargers" in asked.line -> 200 to chargers
            else -> {
                gate.await()
                200 to (answers.poll() ?: Json.encodeToString(PlanResponse("p1", plan)))
            }
        }
    }

    private fun model() = Model(store, CoroutineScope(life + main),
        { if (it == null) MapKey.NONE else MapKey.READY }, { position }, { links(it) }, { clock })

    @After
    fun stop() {
        gate.countDown()
        server.close()
    }

    /** Until every answer is there. */
    private fun Model.waitFor(): AppState {
        main.idle()
        assertNull(state.value.busy)
        return state.value
    }

    private fun Model.waitFor(what: (AppState) -> Boolean): AppState {
        main.until({ what(state.value) }) { state.value.copy(plan = null) }
        return state.value
    }

    private fun connected() = model().apply {
        connect(server.url, "good")
        waitFor()
        chooseCar(state.value.vehicles.single())
    }

    private fun ready() = connected().apply {
        openSearch(1)
        search("trondheim")
        pick(waitFor { it.results != null && it.busy == null }.results!!.single())
    }

    private fun request() = Json.decodeFromString<PlanRequest>(server.asked.last { "/plans" in it.line }.body)

    @Test
    fun `an estimate goes when it cannot be true, a value of the car stays`() {
        val model = model()
        model.carEstimate(16.0)
        assertEquals(16, model.state.value.battery)
        model.carEstimate(null)
        assertNull(model.state.value.carBattery)
        model.carBattery(CarBattery(72.0, live = true, atMs = 0))
        model.carEstimate(null)
        assertEquals(72.0, model.state.value.carBattery!!.percent, 0.0)
    }

    @Test
    fun `a car that the server no longer has is chosen again`() {
        val model = ready()
        refuses = true
        // Something else is wrong with the request, so the car stays.
        model.plan()
        assertEquals("e-golf", model.waitFor { it.error != null && it.busy == null }.vehicle?.id)
        cars = """[{"id":"id3","name":"ID.3"}]"""
        model.plan()
        val state = model.waitFor { it.vehicle == null && it.busy == null }
        assertEquals(Screen.CAR, state.screen)
        assertEquals("The server no longer has the e-Golf. Choose your car.", state.error)
        assertEquals(listOf("id3"), state.vehicles.map { it.id })
        assertNull("not after a restart either", model().state.value.vehicle)
        refuses = false
        model.chooseCar(state.vehicles.single())
        assertEquals("the trip is still there", 2, model.state.value.stops.filterNotNull().size)
    }

    @Test
    fun `the location is asked once, also after an update, and never over a drive`() {
        val model = connected()
        assertTrue("a new user, and one whose old version did not ask", asksLocation(model.state.value, driving = false))
        assertFalse("a running drive goes on without the question", asksLocation(model.state.value, driving = true))
        model.setLocation(false)
        assertFalse("no is an answer", asksLocation(model.state.value, driving = false))
        assertEquals("the answer stays after a restart", false, model().state.value.location)
        model.setLocation(true)
        assertEquals(true, model().state.value.location)
    }

    @Test
    fun `first run asks for the server, then the car, then the trip`() {
        val model = model()
        assertEquals(Screen.SETUP, model.state.value.screen)
        model.connect(server.url, " good ")
        assertEquals(Screen.CAR, model.waitFor().screen)
        model.chooseCar(VehicleSummary("e-golf", "e-Golf"))
        assertEquals(Screen.HOME, model.state.value.screen)
        assertEquals("a restart skips the first run", Screen.HOME, model().state.value.screen)
        assertEquals("e-Golf", model().state.value.vehicle!!.name)
    }

    @Test
    fun `replanning by itself is off until the driver turns it on, also after a restart`() {
        val model = ready()
        assertFalse(model.state.value.autoReplan)
        model.setAutoReplan(true)
        assertTrue(model().state.value.autoReplan)
        model.setAutoReplan(false)
        assertFalse(model().state.value.autoReplan)
    }

    @Test
    fun `the address works without http and without the port`() {
        // The small server of this test has a port of its own, so here only http is missing.
        val model = model()
        model.connect(server.url.removePrefix("http://"), "good")
        assertEquals(Screen.CAR, model.waitFor().screen)
        assertEquals(server.url, saved["server"])
    }

    @Test
    fun `the car moves the battery a little without asking for a new plan`() {
        val model = ready()
        model.setBattery(80)
        model.plan()
        model.waitFor { it.plan != null && it.busy == null }
        model.useCarBattery()
        for ((percent, changed) in listOf(79.6 to false, 77.0 to false, 74.0 to true, 81.0 to false)) {
            model.carBattery(CarBattery(percent, live = true, atMs = 0))
            assertEquals("$percent", changed, model.state.value.changed)
        }
        model.setBattery(79)
        assertTrue("the user typed it, so it counts", model.state.value.changed)
    }

    @Test
    fun `a wrong code or address keeps the setup open and saves nothing`() {
        val model = model()
        model.connect(server.url, "bad")
        assertTrue("access code" in model.waitFor().error!!)
        model.connect("http://example.com", "good")
        assertTrue("https" in model.waitFor().error!!)
        assertEquals(Screen.SETUP, model.state.value.screen)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a new code on the server asks for it once, and everything else stays`() {
        val model = ready()
        model.plan()
        model.waitFor { it.plan != null && it.busy == null }
        val before = model.state.value
        assertEquals("nobody types it twice", "good", model.code)
        good = "new"
        model.plan()
        assertTrue(model.waitFor { it.busy == null && it.error != null }.codeRefused)
        assertEquals(before.plan, model.state.value.plan)
        assertEquals(before.stops, model.state.value.stops)
        model.newCode("wrong")
        assertTrue("not the access code" in model.waitFor { it.busy == null && it.error != null }.error!!)
        assertTrue(model.state.value.codeRefused)
        assertEquals("good", model.code)
        model.newCode(" new ")
        val after = model.waitFor { !it.codeRefused && it.busy == null }
        assertNull(after.error)
        assertEquals("new", model.code)
        assertEquals(before.plan, after.plan)
        assertEquals("the server is only away, so the code is not in doubt", false, model.apply { server.close(); plan() }.waitFor { it.busy == null && it.error != null }.codeRefused)
    }

    @Test
    fun `a car that this server does not have is not kept`() {
        saved["vehicle"] = """{"id":"gone","name":"Old"}"""
        val model = model()
        model.connect(server.url, "good")
        assertNull(model.waitFor().vehicle)
    }

    @Test
    fun `the map key comes with the status`() {
        status = """{"version":"1","sources":"google","chargers":10,"androidKey":"k"}"""
        assertEquals(MapKey.READY, connected().state.value.mapKey)
        server.close()
        assertEquals("the next start has it without the server", MapKey.READY, model().state.value.mapKey)
    }

    @Test
    fun `a picked place carries the typed text, not the text of the search service`() {
        val model = ready()
        assertEquals(Place("Trondheim", 63.43, 10.4, "t1"), model.state.value.stops[1])
        assertEquals(Screen.FORM, model.state.value.screen)
    }

    @Test
    fun `an added stop goes before the destination, and away again without a place`() {
        val model = connected()
        model.addStop()
        assertEquals(Screen.SEARCH, model.state.value.screen)
        assertEquals(1, model.state.value.searchFor)
        assertEquals(3, model.state.value.stops.size)
        assertTrue(model.back())
        assertEquals(2, model.state.value.stops.size)
    }

    @Test
    fun `plans from the current position and keeps the plan for the next start`() {
        val model = ready()
        model.setBattery(64)
        model.plan()
        assertEquals(Screen.PLAN, model.waitFor().screen)
        assertEquals(64.0, request().startBatteryPercent, 0.0)
        assertEquals(59.91, request().stops[0].lat, 0.0)
        assertEquals("Trondheim", request().stops[1].label)
        assertEquals("p1", model().state.value.plan!!.id)
    }

    @Test
    fun `an old plan is deleted, because its route line may not be kept`() {
        val model = ready()
        model.plan()
        model.waitFor()
        clock += 30 * 86_400_000L
        assertNull(model().state.value.plan)
        assertFalse("plan" in saved)
    }

    @Test
    fun `without a position the plan does not start and says why`() {
        position = null
        val model = ready()
        model.plan()
        assertTrue("where you are" in model.waitFor().error!!)
        assertEquals(Screen.FORM, model.state.value.screen)
        assertTrue(server.asked.none { "/plans" in it.line })
    }

    @Test
    fun `a failed plan opens too, but the last good plan stays saved`() {
        val model = ready()
        model.plan()
        model.waitFor()
        plan = Plan(PlanStatus.NOTFOUND, reason = "Too far")
        model.back()
        model.plan()
        assertEquals("Too far", model.waitFor().plan!!.plan.reason)
        assertEquals(PlanStatus.OK, model().state.value.plan!!.plan.status)
    }

    @Test
    fun `a server that is down leaves the form as it was`() {
        val model = ready()
        server.close()
        model.plan()
        assertTrue("reach" in model.waitFor().error!!)
        assertEquals("Trondheim", model.state.value.stops[1]!!.label)
    }

    @Test
    fun `a month or own weather is for this trip only, and the forecast plans it again for the drive`() {
        status = """{"version":"10","sources":"dev","chargers":10,"api":10}"""
        saved["preferences"] = Json.encodeToString(Preferences(weather = yabrp.shared.plan.FixedWeather(30.0)))
        val model = ready()
        model.plan()
        model.waitFor()
        assertNull("own weather from before stays no more", request().preferences.weather)
        model.tripWeather(null, 7)
        model.plan()
        model.waitFor()
        assertEquals(7, request().preferences.month)
        model.planWithForecast()
        model.waitFor()
        assertEquals(listOf(null, null), request().preferences.run { listOf(month, weather) })

        model.tripWeather(yabrp.shared.plan.FixedWeather(-5.0), null)
        model.plan()
        model.waitFor()
        assertEquals(-5.0, request().preferences.weather!!.temperatureC, 0.0)
        // Another destination is another trip.
        model.openSearch(1)
        model.pick(Place("Bergen", 60.39, 5.32))
        model.plan()
        model.waitFor()
        assertNull(request().preferences.weather)
        assertNull(model.state.value.weatherWish)
        // Nor after a restart.
        model.tripWeather(null, 1)
        assertNull(model().state.value.weatherWish)
        assertNull(model().state.value.preferences.month)
    }

    @Test
    fun `a server of 9_1 gets no field that it refuses`() {
        // The status of 9.1 has no api.
        val model = ready()
        model.prefer { copy(avoidSinglePlug = false) }
        model.tripWeather(null, 12)
        model.plan()
        model.waitFor()
        val body = server.asked.last { "/plans" in it.line }.body
        assertFalse(body, "month" in body || "avoidSinglePlug" in body)
        assertFalse("the plan has the forecast", model.state.value.plan!!.plan.weatherToTry)

        // A server of 10 gets both.
        status = """{"version":"10","sources":"dev","chargers":10,"api":10}"""
        model.refresh()
        model.waitFor()
        model.tripWeather(null, 12)
        model.plan()
        model.waitFor()
        assertEquals(12, request().preferences.month)
        assertFalse(request().preferences.avoidSinglePlug)
    }

    @Test
    fun `charging during a stay goes to the server that knows it, and an older one still gets a no`() {
        val model = ready()
        model.planTrip(model.state.value.stops.let { listOf(it[0], Place("Hotel", 60.5, 10.5), Place("Museum", 60.6, 10.6), it[1]) })
        model.waitFor()
        model.wishAt(1) { staying(StayCharge.ALWAYS, StayCharge.HELPS).copy(chargeTo = 100) }
        model.wishAt(2) { staying(StayCharge.NEVER, StayCharge.HELPS) }
        assertFalse(model.state.value.staying.known)
        model.plan()
        model.waitFor()
        assertFalse("stayCharge" in server.asked.last { "/plans" in it.line }.body)
        assertEquals(listOf(null, ChargeNear()), request().stops.subList(1, 3).map { it.chargeNear })

        status = """{"version":"11","sources":"dev","chargers":10,"api":12}"""
        model.refresh()
        model.waitFor()
        model.prefer { copy(stayCharge = StayCharge.NEVER) }
        model.plan()
        model.waitFor()
        assertEquals(listOf(StayCharge.ALWAYS to 100.0, null to null), request().stops.subList(1, 3).map { it.stayCharge to it.chargeToPercent })
        assertEquals(StayCharge.NEVER, request().preferences.stayCharge)
    }

    @Test
    fun `a hint is one tap for its stop only, more charge or a charge without a time`() {
        status = """{"version":"11","sources":"dev","chargers":10,"api":12}"""
        val model = ready()
        model.planTrip(model.state.value.stops.let { listOf(it[0], Place("Lillehammer", 61.11, 10.46), it[1]) })
        model.waitFor()
        val at = model.state.value.shownStops.indexOfFirst { it.name == "Lillehammer" }
        model.takeHint(at, StayHint(100.0, 1, 14.0))
        model.waitFor()
        assertEquals(StopWish(chargeTo = 100), model.state.value.stops[1]!!.wish)
        assertEquals(100.0, request().stops[1].chargeToPercent)
        model.wishAt(1) { StopWish() }
        model.takeHint(at, StayHint(63.0, 1, 9.0, stayMinutes = 32.0))
        model.waitFor()
        assertEquals("no time, and no limit of 63%", StopWish(stayCharge = StayCharge.ALWAYS), model.state.value.stops[1]!!.wish)
        assertEquals(StayCharge.ALWAYS to null, request().stops[1].run { stayCharge to stayMinutes })
        assertEquals("Stay 32 min to save a stop", StayHint(63.0, 1, 9.0, stayMinutes = 32.0).words)
    }

    @Test
    fun `the usual choice is no wish, and a charger chosen by hand is none of the three`() {
        for (usual in StayCharge.entries) for (how in StayCharge.entries) {
            val wish = StopWish(stay = 600).staying(how, usual)
            assertEquals("$how with $usual", how, wish.staying(usual))
            assertEquals("$how with $usual", how == usual, wish == StopWish(stay = 600))
        }
        val chosen = StopWish(chargeNear = ChargeNear("a"))
        assertNull(chosen.staying(StayCharge.HELPS))
        assertNull(chosen.staying(StayCharge.ALWAYS, StayCharge.HELPS).chargeNear)
    }

    @Test
    fun `arrive by goes to the server, ends leave at, and the plan starts when it says`() {
        status = """{"version":"11","sources":"dev","chargers":10,"api":11}"""
        val model = ready()
        model.setLeaveAt(clock + 3_600_000)
        model.setArriveBy(clock + 7_200_000)
        assertNull(model.state.value.leaveAt)
        val leave = clock + 1_800_000
        plan = plan.copy(arriveBy = kotlin.time.Instant.fromEpochMilliseconds(clock + 7_200_000), leaveAt = kotlin.time.Instant.fromEpochMilliseconds(leave))
        model.plan()
        model.waitFor()
        assertEquals(clock + 7_200_000, request().arriveBy!!.toEpochMilliseconds())
        assertNull(request().departure)
        assertEquals(leave, model.state.value.planStart)
        // Leave at ends it again.
        model.setLeaveAt(clock + 3_600_000)
        assertNull(model.state.value.arriveBy)
        // It belongs to this trip: another destination does not have it.
        model.setArriveBy(clock + 7_200_000)
        model.openSearch(1)
        model.pick(Place("Bergen", 60.39, 5.32))
        assertNull(model.state.value.arriveBy)
    }

    @Test
    fun `a server before version 11 gets no arrival time`() {
        status = """{"version":"10","sources":"dev","chargers":10,"api":10}"""
        val model = ready()
        model.setArriveBy(clock + 7_200_000)
        model.plan()
        model.waitFor()
        assertFalse("arriveBy" in server.asked.last { "/plans" in it.line }.body)
    }

    @Test
    fun `own weather from a server of 9_1 is still for trying`() {
        // It takes own weather, but its answer does not say that it is to try.
        val model = ready()
        model.tripWeather(yabrp.shared.plan.FixedWeather(-5.0), null)
        model.plan()
        model.waitFor()
        assertEquals(-5.0, request().preferences.weather!!.temperatureC, 0.0)
        assertTrue(model.state.value.plan!!.plan.weatherToTry)
        assertEquals("-5 °C", triedWeather(model.state.value))
    }

    @Test
    fun `the search for excluded chargers shows the last answer, also when an older one failed`() {
        val model = connected()
        model.findToExclude("nowhere")
        model.findToExclude("trondheim")
        // Both answers are there.
        model.waitFor()
        val find = model.state.value.excludeFind!!
        assertEquals("trondheim", find.text)
        assertNull(find.problem)
        assertEquals("Trondheim, Norway", find.places!!.single().label)
    }

    @Test
    fun `a trip link ends Arrive by`() {
        status = """{"version":"11","sources":"dev","chargers":10,"api":12}"""
        val model = connected()
        val link = TripLink(listOf(LinkStop("Oslo", 59.9, 10.7), LinkStop("Trondheim", 63.43, 10.4)), 80, clock + 3_600_000).address(server.url)
        model.share(link)
        model.setArriveBy(clock + 72_000_000)
        model.share(link)
        assertNull(model.state.value.arriveBy)
        assertEquals(clock + 3_600_000, model.state.value.leaveAt)
    }

    @Test
    fun `a charger is excluded from the chargers of a searched place, nearest first, and a second tap takes it back`() {
        val model = connected()
        model.findToExclude("trondheim")
        val places = model.waitFor { it.excludeFind?.places != null }.excludeFind!!.places!!
        assertEquals("Trondheim, Norway", places.single().label)
        model.openNear(Place(places.single().label, places.single().lat, places.single().lon), excluding = true)
        val finder = model.waitFor { it.finder?.found != null }.finder!!
        assertEquals("Chargers near Trondheim", finder.title)
        assertTrue(finder.excluding)
        val asked = Json.decodeFromString<ChargerSearch>(server.asked.last { "/chargers" in it.line }.body)
        assertEquals(0.0, asked.minKw, 0.0)
        assertTrue(asked.unknownPower)
        val found = finder.found!!
        assertEquals(found.sortedBy { it.besideM }, found)
        model.chooseFound(found[1].charger.id)
        assertEquals(found[1].charger.id, model.state.value.finder!!.chosen)
        model.toggleExclude(found[1].charger)
        assertEquals(setOf("c90"), model.state.value.excluded.keys)
        assertEquals(setOf("c90"), model.state.value.preferences.excludedChargers)
        assertEquals(setOf("c90"), model().state.value.excluded.keys)
        model.toggleExclude(found[1].charger)
        assertTrue(model.state.value.excluded.isEmpty())
        // Closing the list leads back to Excluded chargers, and only from there.
        model.back()
        assertTrue(model.state.value.backToExcluded)
        model.backedToExcluded()
        model.openNear(Place("Trondheim", 63.43, 10.4))
        model.waitFor()
        model.back()
        assertFalse(model.state.value.backToExcluded)
    }

    @Test
    fun `an alternative becomes a checked plan through its own chargers`() {
        val model = ready()
        model.plan()
        model.waitFor()
        model.useAlternative(0)
        model.waitFor()
        assertEquals(listOf(false, true, false), request().stops.map { it.chargeHere })
        assertEquals("the form keeps only the user's places", 2, model.state.value.stops.size)
    }

    @Test
    fun `eat here is a stop of its own beside the charger, and the car charges there during the meal`() {
        val model = ready()
        model.plan()
        model.waitFor()
        model.eatNear(1, Amenity("food", 120, "Kafé", 60.791, 11.071), 45)
        model.plan()
        model.waitFor()
        assertFalse("an older server refuses a field that it does not know", "meal" in server.asked.last { "/plans" in it.line }.body)
        val stops = request().stops
        assertEquals(3, stops.size)
        assertEquals(listOf<Any?>("Kafé", 60.791, 11.071, 45.0, false, CHARGER.id), stops[1].run { listOf(label, lat, lon, stayMinutes, chargeHere, chargeNear?.chargerId) })
    }

    @Test
    fun `an alternative that fails leaves the good plan on the screen`() {
        val model = ready()
        model.plan()
        model.waitFor()
        plan = Plan(PlanStatus.ERROR, code = "SOURCE_UNAVAILABLE")
        model.useAlternative(0)
        assertTrue("did not answer" in model.waitFor().error!!)
        assertEquals(PlanStatus.OK, model.state.value.plan!!.plan.status)
    }

    @Test
    fun `the way without the ferry tells the server to avoid ferries, and the setting stays`() {
        val model = ready()
        plan = FERRY
        model.plan()
        model.waitFor()
        assertFalse(request().preferences.avoidFerries)
        plan = FERRY.copy(stops = FERRY.alternatives[0].stops, alternatives = emptyList())
        model.useAlternative(0)
        model.waitFor()
        assertTrue(request().preferences.avoidFerries)
        assertFalse(model.state.value.preferences.avoidFerries)
        assertFalse(model.state.value.changed)
    }

    @Test
    fun `a ferry that the server leaves out again is not shown as chosen`() {
        val model = ready()
        val dry = FERRY.alternatives[0]
        plan = FERRY.copy(stops = dry.stops, alternatives = listOf(PlanAlternative(FERRY.stops, FERRY.totals!!, "With a ferry", estimated = false)))
        model.plan()
        model.waitFor()
        model.useAlternative(0)
        assertTrue("without the ferry" in model.waitFor().error!!)
        assertFalse(request().preferences.avoidFerries)
    }

    @Test
    fun `the first plan in a country waits for its chargers, says so and goes on by itself`() {
        val model = ready()
        val none = Plan(PlanStatus.NOTFOUND, stops = emptyList())
        answers += Json.encodeToString(PlanResponse("p0", none, retryAfterS = 4))
        status = status.dropLast(1) + ""","loading":[{"name":"Norway","sinceS":60,"aboutS":180}]}"""
        model.plan()
        val waits = model.waitFor { it.waitHint?.startsWith("Loading the chargers of Norway, about 2 min more.") == true }
        assertEquals("Planning your trip", waits.busy)
        assertNull(waits.error)
        assertEquals("p1", model.waitFor { it.busy == null }.plan!!.id)
        assertEquals(2, server.asked.count { "/plans" in it.line })
    }

    @Test
    fun `the road of an estimate comes once, and never from Google or for a way that has gone`() {
        fun roads() = server.asked.count { "/road" in it.line }
        fun shown(): Model = ready().apply { plan(); waitFor(); showPlan(1) }
        plan = plan.copy(alternatives = plan.alternatives.map { it.copy(estimated = true) })
        val model = shown()
        val wish = model.state.value.wayWish!!
        assertEquals(3, wish.places.size)
        model.showPlan(0)
        model.loadWay(wish)
        model.waitFor()
        assertEquals("he went on to the next card", 0, roads())
        model.showPlan(1)
        model.loadWay(wish)
        model.loadWay(wish)
        val way = model.waitFor { it.alternative?.polyline != null }.alternative!!
        assertTrue("time and battery stay estimates", way.estimated)
        assertNull(model.state.value.wayWish)
        assertEquals(1, roads())

        status = status.replace("dev", "google")
        assertNull(shown().state.value.wayWish)
    }

    @Test
    fun `an estimate over a long ferry takes no road around the sea, and asks only once`() {
        val ferry = yabrp.shared.plan.PlanFerry("Northport–Southport", 25.0, 15.0, 9_000.0, 60_000.0, 50.0, 60.0, 61.0, 11.35, 61.1, 11.1)
        val sea = plan.alternatives[0].let { it.copy(estimated = true, stops = it.stops.mapIndexed { i, stop -> if (i == 1) stop.copy(ferries = listOf(ferry)) else stop }, totals = it.totals.copy(distanceM = 120_000.0)) }
        plan = plan.copy(alternatives = listOf(sea))
        val model = ready().apply { plan(); waitFor(); showPlan(1) }
        val wish = model.state.value.wayWish!!
        model.loadWay(wish)
        model.waitFor()
        assertEquals(1, server.asked.count { "/road" in it.line })
        assertNull("254 km is not this way of 120 km", model.state.value.alternative!!.polyline)
        model.loadWay(wish)
        model.waitFor()
        assertEquals(1, server.asked.count { "/road" in it.line })
    }

    @Test
    fun `for the car the road and a first charger come at once, while a long plan is on its way`() {
        val model = ready()
        // 80% down to 10% of 32 kWh at 190 Wh/km lasts 118 km.
        model.changeCar { copy(automatic = false, referenceWhPerKm = 190.0, usableKwh = 32.0) }
        model.waitFor()
        model.plan()
        main.idle()
        assertTrue("the phone asks for no more than the plan", server.asked.none { "/road" in it.line })
        answers += Json.encodeToString(PlanResponse("p0", Plan(PlanStatus.NOTFOUND, stops = emptyList()), retryAfterS = 600))
        model.plan(early = true)
        val early = model.waitFor { it.early?.charger != null }.early!!
        assertEquals("Planning your trip", model.state.value.busy)
        assertEquals(254_000.0, early.metres, 0.0)
        assertEquals("the strongest in the last third of the way that the battery lasts", "Charger 100", early.charger!!.charger.name)
        val line = decodePolyline(Json.decodeFromString<ChargerSearch>(server.asked.last { "/chargers" in it.line }.body).line)
        assertEquals("only as far as the battery lasts", 118.0, distanceM(line.first(), line.last()) / 1000, 1.0)
        model.cancel()
        model.plan()
        main.idle()
        assertNull("a plan of the phone starts without it", model.state.value.early)
    }

    @Test
    fun `the first charge is a guess from the numbers of the car`() {
        val found = Json.decodeFromString<List<FoundCharger>>(chargers)
        assertEquals("Charger 90", firstCharger(found.filter { it.charger.powerKw < 100 } + found.first(), 118_000.0)!!.charger.name)
        assertEquals("the last one before, when none is in the last third", "Charger 40", firstCharger(found, 70_000.0)!!.charger.name)
        assertNull(firstCharger(found, 30_000.0))
        assertEquals(117_900.0, reachM(80.0, 10.0, CarValues(190.0, 32.0), null)!!, 100.0)
        assertNull("nothing known of the car", reachM(80.0, 10.0, CarValues(), null))
        assertEquals("never negative", 0.0, reachM(5.0, 10.0, CarValues(190.0, 32.0), null)!!, 0.0)
    }

    @Test
    fun `cancel also ends the waiting for the chargers`() {
        val model = ready()
        answers += Json.encodeToString(PlanResponse("p0", Plan(PlanStatus.NOTFOUND, stops = emptyList()), retryAfterS = 600))
        model.plan()
        main.idle()
        assertEquals("it waits", "Planning your trip", model.state.value.busy)
        model.cancel()
        main.idle()
        assertEquals("nothing goes on", 0, life.children.count { it.isActive })
        assertEquals(1, server.asked.count { "/plans" in it.line })
        assertNull(model.state.value.plan)
    }

    @Test
    fun `cancel stops waiting`() {
        val model = ready()
        gate = CountDownLatch(1)
        model.plan()
        model.cancel()
        assertNull(model.state.value.busy)
        // The answer comes after the cancel.
        gate.countDown()
        main.idle()
        assertEquals(Screen.FORM, model.state.value.screen)
        assertNull(model.state.value.plan)
    }

    @Test
    fun `a shared place becomes the destination`() {
        val model = connected()
        links = { listOf(it, "https://www.google.com/maps/place/Nidaros+Cathedral/data=!3d63.4269!4d10.3969") }
        model.share("Nidaros Cathedral\nhttps://maps.app.goo.gl/x")
        assertEquals(listOf(HERE, Place("Nidaros Cathedral", 63.4269, 10.3969, googleMs = clock, link = "https://maps.app.goo.gl/x")), model.waitFor().stops)
        assertNull(model.state.value.error)
    }

    @Test
    fun `a shared address without a position is searched and marked for a check`() {
        val model = connected()
        model.share("https://maps.google.com/?q=Trondheim+Torg")
        assertEquals(Place("Trondheim Torg", 63.43, 10.4, "t1"), model.waitFor().stops[1])
        assertTrue("Trondheim Torg" in model.state.value.notice!!)
    }

    @Test
    fun `shared directions fill every stop and name what is missing`() {
        val model = connected()
        found = "[]"
        model.share("https://www.google.com/maps/dir/59.91,10.75/Nowhere+Hut/63.43,10.4")
        val state = model.waitFor()
        assertEquals(2, state.stops.size)
        assertTrue(state.notice!!, "2 of 3" in state.notice && "Nowhere Hut" in state.notice)
    }

    @Test
    fun `a share that cannot be read says so and offers the search`() {
        val model = connected()
        model.share("Nidaros Cathedral")
        assertEquals(Screen.SEARCH, model.waitFor().screen)
        assertEquals("Nidaros Cathedral", model.state.value.searchText)
        assertTrue(model.state.value.notice!!.isNotBlank())
        model.share("https://www.google.com/maps/placelists/list/abc")
        assertTrue("list" in model.waitFor().error!!)
    }

    @Test
    fun `a position from Google goes after 29 days, and the saved place stays with a new one of our own`() {
        val model = connected()
        links = { listOf(it, "https://www.google.com/maps/place/Nidaros+Cathedral/data=!3d63.4269!4d10.3969") }
        model.share("Nidaros Cathedral\nhttps://maps.app.goo.gl/x")
        val place = model.waitFor().stops[1]!!
        model.savePlace("Church", place)
        model.saveTrip()
        val stored = { listOf("places", "trips").joinToString { saved[it].orEmpty() } }
        assertTrue("63.4269" in stored())
        clock += 30 * 86_400_000L
        links = { throw java.io.IOException("no network") }
        val later = model()
        assertFalse("Google's position is still on the phone: ${stored()}", "63.4269" in stored())
        val church = later.state.value.places["Church"]!!
        assertTrue(church.lost)
        assertEquals("the name stays", "Nidaros Cathedral", church.label)
        assertFalse("no trip to the position of the phone instead", later.apply { planTo(church) }.state.value.canPlan)
        assertTrue("Nidaros Cathedral" in later.state.value.error!!)

        // The server answers, but does not find it: the place stays, and the user hears of it.
        found = "[]"
        later.refresh()
        assertTrue(later.waitFor { it.notice != null }.notice!!.let { "Church" in it && "did not find" in it })
        assertTrue(later.state.value.places["Church"]!!.lost)
        // Then our own search finds it, and that position may stay.
        found = """[{"label":"Nidaros Cathedral, Trondheim","lat":63.427,"lon":10.397}]"""
        later.refresh()
        val again = later.waitFor { it.places["Church"]?.lost == false }.places["Church"]!!
        assertEquals(63.427, again.lat!!, 0.0)
        assertNull(again.googleMs)
        assertTrue("Check it on the map" in later.state.value.notice!!)
        clock += 400 * 86_400_000L
        assertEquals(63.427, model().state.value.places["Church"]!!.lat!!, 0.0)
    }

    @Test
    fun `a long link holds the position itself, so it goes too`() {
        val long = "https://www.google.com/maps/place/Nidaros+Cathedral/data=!3d63.4269!4d10.3969"
        val model = connected()
        model.share(long)
        model.savePlace("Church", model.waitFor().stops[1]!!)
        assertNull("only a short link has no position in it", model.state.value.places["Church"]!!.link)
        // As the version before this one kept them.
        saved["places"] = Json.encodeToString(mapOf(
            "Church" to Place("Nidaros Cathedral", 63.4269, 10.3969, googleMs = clock, link = long),
            "Lost" to Place("Nidaros Cathedral", googleMs = clock, link = long),
            "Pin" to Place("Pin on the map", 63.4269, 10.3969, googleMs = clock, link = long),
        ))
        clock += 30 * 86_400_000L
        found = """[{"label":"Nidaros Cathedral, Trondheim","lat":63.427,"lon":10.397}]"""
        val later = model()
        assertFalse(saved["places"], "63.4269" in saved["places"]!!)
        later.refresh()
        val places = later.waitFor { it.notice != null }.places
        assertEquals(listOf(63.427, 63.427), listOf("Church", "Lost").map { places[it]!!.lat })
        assertTrue("a pin has no name to search for, so the user has to", places["Pin"]!!.lost && "Pin" in later.state.value.notice!!)
        assertFalse(saved["places"], "63.4269" in saved["places"]!!)
    }

    @Test
    fun `a place from before yabrp kept the origin is looked up again once, and one of the user stays`() {
        val model = connected()
        saved -= "origins"
        val old = Place("Nidaros Cathedral", 63.4269, 10.3969)
        saved["places"] = Json.encodeToString(mapOf("Church" to old, "Cabin" to Place("61.1234 10.4321", 61.1234, 10.4321)))
        saved["trips"] = Json.encodeToString(listOf(SavedTrip("To church", listOf(HERE, old))))
        found = """[{"label":"Nidaros Cathedral, Trondheim","lat":63.427,"lon":10.397}]"""
        val later = model()
        assertFalse("63.4269" in saved["places"]!! + saved["trips"])
        assertTrue(later.state.value.places["Church"]!!.lost)
        assertEquals("a pin of the user", 61.1234, later.state.value.places["Cabin"]!!.lat!!, 0.0)
        assertEquals(HERE, later.state.value.trips.single().stops[0])
        later.refresh()
        assertEquals(63.427, later.waitFor { it.notice != null }.places["Church"]!!.lat!!, 0.0)
        assertEquals(63.427, later.state.value.trips.single().stops[1]!!.lat!!, 0.0)
        assertEquals("only once", 63.427, model().state.value.places["Church"]!!.lat!!, 0.0)
        assertEquals("e-Golf", model.state.value.vehicle!!.name)
    }

    @Test
    fun `every place from a search with Google knows its origin, and an old one leaves the phone`() {
        status = """{"version":"1","sources":"google","chargers":10,"chargerAgeS":60}"""
        val model = ready()
        model.openSearch(1)
        model.search("trondheim")
        model.openSpot(model.waitFor { it.results != null && it.busy == null }.results!!.single())
        assertEquals(clock, model.state.value.spot!!.googleMs)
        assertTrue("63.43" in saved["recent"]!!)
        clock += 30 * 86_400_000L
        model()
        assertFalse(saved["recent"], "63.43" in saved["recent"].orEmpty())
    }

    @Test
    fun `a position from Google keeps its age in a trip link`() {
        val model = connected()
        val stops = listOf(LinkStop("Oslo", 59.91, 10.74, googleMs = 400), LinkStop("Hamar", 60.79, 11.07), LinkStop("Trondheim", 63.43, 10.4, googleMs = clock + 9_000_000_000))
        model.share(TripLink(stops).address(server.url))
        assertEquals("never younger than now", listOf(400L, null, clock), model.state.value.stops.map { it!!.googleMs })
        assertEquals(listOf(400L, null, clock), readTrip(tripLink(model.state.value)!!.address(server.url))!!.stops.map { it.googleMs })
        model.saveTrip()
        clock += 30 * 86_400_000L
        assertEquals(listOf(true, false, true), model().state.value.trips.single().stops.map { it!!.lost })
    }

    @Test
    fun `a share before the first run waits for it`() {
        val model = model()
        model.share("https://www.google.com/maps/place/Nidaros+Cathedral/data=!3d63.4269!4d10.3969")
        assertEquals(Screen.SETUP, model.state.value.screen)
        model.connect(server.url, "good")
        model.waitFor()
        model.chooseCar(model.state.value.vehicles.single())
        assertEquals("Nidaros Cathedral", model.waitFor { it.stops[1] != null }.stops[1]!!.label)
    }

    @Test
    fun `the app is dark until the user chooses, and remembers the choice`() {
        assertEquals(Look.DARK, model().state.value.look)
        model().setLook(Look.DEVICE)
        assertEquals(Look.DEVICE, model().state.value.look)
        saved["look"] = "from a newer app"
        assertEquals(Look.DARK, model().state.value.look)
    }

    @Test
    fun `back goes one step at a time and leaves the app only from the home screen`() {
        val model = ready()
        model.plan()
        model.waitFor()
        model.openStop(1)
        val steps = buildList { while (model.back()) add(model.state.value.screen) }
        assertEquals(listOf(Screen.PLAN, Screen.FORM, Screen.HOME), steps)
        model.openSearch(1)
        model.back()
        assertEquals("the trip has a destination", Screen.FORM, model.state.value.screen)
    }

    /** A planned trip with a night on the way, a time to arrive, a month and a speed of its own. */
    private fun oldTrip(): Model {
        status = """{"version":"11","sources":"dev","chargers":10,"api":12}"""
        val model = connected()
        model.planTrip(listOf(Place("Oslo", 59.91, 10.75), Place("Hamar", 60.79, 11.07, wish = StopWish(stay = 600)), Place("Trondheim", 63.43, 10.4)))
        model.waitFor()
        model.setArriveBy(clock + 86_400_000)
        model.tripWeather(null, 12)
        model.tripSpeed(90)
        model.waitFor()
        assertNotNull(model.state.value.arriveBy)
        return model
    }

    private fun Model.isNew(what: String, vararg places: String) = state.value.run {
        assertEquals(what, places.toList(), stops.map { it?.label })
        assertEquals("$what: nothing of the old trip", listOf(null, null, null, null, null, 0), listOf(leaveAt, tripArrival, tripWeather, tripSpeed, plan, shown))
        assertEquals("$what: the old one is there", listOf("Oslo", "Hamar", "Trondheim"), before!!.stops.map { it!!.label })
    }

    @Test
    fun `every way that begins a trip leaves the old one behind, whole`() {
        val church = Place("Church", 63.43, 10.4)
        val ways = mapOf<String, Pair<List<String>, Model.() -> Unit>>(
            "a saved place" to (listOf("Current position", "Church") to { goTo(church) }),
            "a saved trip" to (listOf("Bergen", "Church") to { openTrip(SavedTrip("x", listOf(Place("Bergen", 60.39, 5.32), church))) }),
            "a place shared from Google Maps" to (listOf("Current position", "Nidaros Cathedral") to { share("https://www.google.com/maps/place/Nidaros+Cathedral/data=!3d63.4269!4d10.3969") }),
            "a trip link" to (listOf("Bergen", "Church") to { share(TripLink(listOf(LinkStop("Bergen", 60.39, 5.32), LinkStop("Church", 63.43, 10.4))).address(server.url)) }),
            "a tap on the map of the first screen" to (listOf("Current position", "60.0000 10.0000") to { while (state.value.screen != Screen.HOME) back(); openSpot(60.0, 10.0); useSpot(asStop = false) }),
            "a search from another app" to (listOf("Current position", "Trondheim") to { ask("trondheim"); pick(waitFor { it.results != null && it.busy == null }.results!!.single()) }),
        )
        for ((name, way) in ways) {
            val model = oldTrip()
            model.(way.second)()
            model.waitFor()
            model.isNew(name, *way.first.toTypedArray())
        }
    }

    @Test
    fun `the car plans a new trip, and the old one comes back with its plan, its night and its times`() {
        val model = oldTrip()
        val old = model.state.value
        plan = plan.copy(reason = "another")
        model.planTo(Place("Church", 63.43, 10.4))
        model.waitFor()
        assertEquals(listOf(null, null, null), model.state.value.run { listOf(leaveAt, tripArrival, tripWeather) })
        assertNull(request().preferences.month)
        assertEquals(1, request().stops.size - 1)
        model.openBefore()
        assertEquals(listOf(old.stops, old.tripArrival, old.tripWeather, old.tripSpeed, old.plan), model.state.value.run { listOf(stops, tripArrival, tripWeather, tripSpeed, plan) })
        assertEquals(Screen.PLAN, model.state.value.screen)
        assertEquals("Church", model.state.value.before!!.stops.last()!!.label)
    }

    @Test
    fun `both trips are there after a new start, and one that was never planned does not push out a planned one`() {
        val model = oldTrip()
        answers += Json.encodeToString(PlanResponse("p2", plan))
        model.planTo(Place("Church", 63.43, 10.4))
        model.waitFor()
        val again = model()
        assertEquals("p2" to "p1", again.state.value.run { plan!!.id to before!!.plan!!.id })
        assertEquals(listOf("Oslo", "Hamar", "Trondheim"), again.state.value.before!!.stops.map { it!!.label })
        again.goTo(Place("Harbour", 63.44, 10.41))
        again.goTo(Place("Museum", 63.45, 10.42))
        assertEquals("the harbour was only a tap", "Church", again.state.value.before!!.stops.last()!!.label)
        // Nothing of it was planned, so after a new start the newest plan counts, and it is not there twice.
        assertEquals("p2" to null, model().state.value.run { plan!!.id to before })
        clock += 30 * 86_400_000L
        model()
        assertEquals("nothing of Google stays longer than 29 days", listOf(null, null), listOf(saved["plan"], saved["plan before"]))
    }

    @Test
    fun `a new plan of the running drive goes to its own trip, also when the driver looks at another one`() {
        val model = oldTrip()
        val drive = model.state.value.plan!!
        model.goTo(Place("Church", 63.43, 10.4))
        val mine = model.state.value
        model.replace(drive.copy(id = "replanned"), drive.id)
        assertEquals(mine.copy(before = null), model.state.value.copy(before = null))
        assertEquals("replanned", model.state.value.before!!.plan!!.id)
        model.openBefore()
        assertEquals("replanned", model.state.value.plan!!.id)
        model.replace(drive, drive.id)
        assertEquals("not one that is gone", "replanned", model.state.value.plan!!.id)
    }

    private val church = Place("Church", 63.43, 10.4)

    @Test
    fun `the same destination again keeps its plan until a new one is there, also without a network`() {
        val model = connected()
        model.planTo(church)
        model.waitFor()
        model.goTo(church)
        assertEquals("p1", model.state.value.plan?.id)
        assertFalse("and it is still the plan of this trip", model.state.value.changed)
        server.close()
        model.planTo(church, early = true)
        main.until({ model.state.value.busy == null }) { model.state.value.error }
        assertNotNull(model.state.value.error)
        assertEquals("p1", model.state.value.plan?.id)
        assertEquals("p1", model().state.value.plan?.id)
    }

    @Test
    fun `the app ends during a drive while another trip was only chosen, and the newest plan of the drive is there once`() {
        val model = oldTrip()
        val drive = model.state.value.plan!!
        model.goTo(church)
        model.replace(drive.copy(id = "replanned"), drive.id)
        val again = model().state.value
        assertEquals("replanned" to null, again.plan?.id to again.before)
        assertEquals(listOf("Oslo", "Hamar", "Trondheim"), again.stops.map { it?.label })
        assertEquals("and after one more start", "replanned", model().state.value.plan?.id)
    }

    @Test
    fun `a long press in the chargers near a new trip is for the new trip`() {
        val model = oldTrip()
        while (model.state.value.screen != Screen.HOME) model.back()
        model.openSpot(60.0, 10.0)
        model.openNear(model.state.value.spot!!)
        model.waitFor()
        model.openSpot(60.1, 10.1)
        model.waitFor()
        model.useSpot(asStop = false)
        model.isNew("a long press in the list", "Current position", model.state.value.stops.last()!!.label)
    }

    @Test
    fun `a trip whose plan failed does not push out a good one`() {
        val model = oldTrip()
        answers += Json.encodeToString(PlanResponse("bad", plan.copy(status = PlanStatus.INVALID)))
        model.planTo(church)
        model.waitFor()
        assertEquals("bad" to "p1", model.state.value.run { plan?.id to before?.plan?.id })
        model.goTo(Place("Museum", 63.45, 10.42))
        assertEquals("p1", model.state.value.before?.plan?.id)
        assertEquals("p1", model().state.value.plan?.id)
    }

    @Test
    fun `a plan on its way does not land on a trip that was opened meanwhile`() {
        val bergen = Place("Bergen", 60.39, 5.32)
        val voss = Place("Voss", 60.63, 6.42)
        val opens = mapOf<String, Model.() -> Unit>(
            "a saved trip" to { openTrip(SavedTrip("x", listOf(bergen, voss))) },
            "a trip link" to { share(TripLink(listOf(LinkStop("Bergen", 60.39, 5.32), LinkStop("Voss", 60.63, 6.42))).address(server.url)) },
            "a trip with a lost place, in the car" to { planTrip(listOf(bergen, Place("Voss", googleMs = 0))) },
        )
        for ((name, open) in opens) {
            val model = connected()
            gate = CountDownLatch(1)
            model.planTo(church)
            model.open()
            assertNull(name, model.state.value.busy)
            gate.countDown()
            model.waitFor()
            assertEquals(name, listOf("Bergen", "Voss"), model.state.value.stops.map { it?.label })
            assertNull(name, model.state.value.plan)
        }
    }

    @Test
    fun `a charger near a place of the first screen is where the new trip goes`() {
        val model = oldTrip()
        while (model.state.value.screen != Screen.HOME) model.back()
        model.openSpot(60.0, 10.0)
        model.openNear(model.state.value.spot!!)
        model.take(model.waitFor().finder!!.found!!.first())
        model.isNew("a charger", "Current position", model.state.value.stops.last()!!.label)
        // On the page of the trip it still goes into the trip.
        model.openBefore()
        model.openForm()
        model.openSpot(60.0, 10.0)
        model.useSpot(asStop = true)
        assertEquals(4, model.state.value.stops.size)
    }

    @Test
    fun `back from the first search goes home, because there is no trip yet`() {
        val model = connected()
        model.openSearch(1)
        assertTrue(model.back())
        assertEquals(Screen.HOME, model.state.value.screen)
    }

    @Test
    fun `settings and departure go with the plan, and settings stay for the next start`() {
        val model = ready()
        model.prefer { copy(chargeStops = ChargeStops.FEWEST, minChargerKw = 50.0) }
        model.setNetwork("Mer", true)
        model.setNetwork("Kople", false)
        model.setNetwork("mer", false)
        model.setLeaveAt(10_000)
        model.plan()
        val asked = model.waitFor().let { request() }
        assertEquals(Preferences(chargeStops = ChargeStops.FEWEST, minChargerKw = 50.0, avoidedNetworks = setOf("Kople", "mer")), asked.preferences)
        assertEquals(10_000L, asked.departure!!.toEpochMilliseconds())
        assertEquals(10_000L, model.state.value.planStart)
        assertEquals(asked.preferences, model().state.value.preferences)
        assertTrue("only what the user chose is saved", "maxCharge" !in saved["preferences"]!!)
        model.useAlternative(0)
        model.waitFor()
        assertEquals(asked.preferences, request().preferences)
        clock = 20_000
        model.plan()
        model.waitFor()
        assertNull("a time that has passed means now", request().departure)
    }

    @Test
    fun `a plan is out of date when the trip or a setting changes, and not after a restart`() {
        val model = ready()
        model.plan()
        assertFalse(model.waitFor().changed)
        model.prefer { copy(speedPercent = 90.0) }
        assertTrue(model.state.value.changed)
        model.prefer { copy(speedPercent = 100.0) }
        assertFalse(model.state.value.changed)
        model.setBattery(50)
        assertTrue(model.state.value.changed)
        assertFalse(model().state.value.changed)
    }

    @Test
    fun `places move and turn around`() {
        val model = ready()
        model.addStop()
        model.pick(Place("Hamar", 60.79, 11.07))
        model.moveStop(1, 2)
        assertEquals(listOf("Current position", "Trondheim", "Hamar"), model.state.value.stops.map { it!!.label })
        model.reverse()
        assertEquals(listOf("Hamar", "Trondheim", "Current position"), model.state.value.stops.map { it!!.label })
        model.moveStop(2, 3)
        assertEquals(3, model.state.value.stops.size)
    }

    @Test
    fun `chosen places come back for 30 days, networks of a plan stay`() {
        val model = ready()
        model.plan()
        model.waitFor()
        assertEquals(listOf("Trondheim"), model().state.value.recent.map { it.label })
        assertEquals(setOf("Network X"), model().state.value.networks)
        clock += 30 * 86_400_000L
        assertTrue(model().state.value.recent.isEmpty())
    }

    @Test
    fun `an alternative shows its own stops`() {
        val model = ready()
        model.plan()
        model.waitFor()
        model.showPlan(1)
        assertEquals(3, model.state.value.shownStops.size)
        model.openStop(9)
        assertEquals(2, model.state.value.chosenStop)
        model.showPlan(9)
        assertEquals(1, model.state.value.shown)
    }

    @Test
    fun `a wish makes a charger of the plan a stop of the trip, and without a wish it is free again`() {
        plan = plan.copy(stops = TRIP.map { it.copy(chargeMinutes = 0.0) })
        val model = ready()
        model.plan()
        model.waitFor { it.plan != null && it.busy == null }
        val at = model.state.value.shownStops.indexOfFirst { it.charger != null && it.kind == yabrp.shared.plan.StopKind.CHARGER }
        val before = model.state.value.stops
        model.wish(at) { copy(chargeTo = 70) }
        assertEquals(before.size + 1, model.state.value.stops.size)
        assertEquals(70, model.state.value.stops[model.state.value.placeOf(at)!!]!!.wish.chargeTo)
        assertTrue(model.state.value.changed)
        model.wish(at) { copy(arrive = 20) }
        assertEquals("the same stop, not another one", before.size + 1, model.state.value.stops.size)
        model.plan()
        model.waitFor()
        val sent = request().stops.single { it.chargeHere }
        assertEquals(70.0, sent.chargeToPercent)
        assertEquals(20.0, sent.minArrivalPercent)
        assertEquals("a restart keeps the wish", model.state.value.stops, model().state.value.stops)
        model.wish(at) { StopWish() }
        assertEquals(before, model.state.value.stops)
    }

    @Test
    fun `a charger that the plan does not know yet moves no other stop`() {
        val model = ready()
        model.plan()
        model.waitFor { it.plan != null && it.busy == null }
        val state = model.state.value
        val free = state.stops.map { it!!.copy(charger = null) }
        val shown = state.plan!!.plan.stops
        val new = Place("New", 60.0, 10.0, charger = shown.firstNotNullOf { it.charger }.copy(id = "new"))
        val stops = listOf(shown.first(), shown.first().copy(kind = yabrp.shared.plan.StopKind.STOP, name = "Mine"), shown.last())
        val now = state.copy(plan = state.plan!!.copy(plan = state.plan!!.plan.copy(stops = stops)), shown = 0, stops = listOf(free.first(), new, Place("Mine", 61.0, 10.0), free.last()))
        assertEquals("Mine", now.stops[now.placeOf(1)!!]!!.label)
        assertEquals("after my stop", 3, now.slot(2))
    }

    @Test
    fun `the list of chargers has filters for network, plugs and food`() {
        fun one(id: String, network: String?, plugs: Int?) = yabrp.shared.api.FoundCharger(yabrp.shared.plan.PlanCharger(id, id, network, yabrp.shared.plan.VehiclePlug.CCS2, 150.0, "", plugs), 60.0, 10.0, 0.0, 0.0)
        val all = Finder("x", emptyList(), 1.0, found = listOf(one("a", "Mer", 4), one("b", "Kople", 2), one("c", "Mer", null), one("d", null, 8)))
        assertEquals(listOf("Mer", "Kople"), all.choices)
        assertEquals(4, all.shown!!.size)
        assertEquals(listOf("a", "c"), all.copy(networks = setOf("Mer")).shown!!.map { it.charger.id })
        assertEquals(listOf("a"), all.copy(networks = setOf("Mer"), minPlugs = 2).shown!!.map { it.charger.id })
        assertEquals("the server is still looking", null, all.copy(found = null, minPlugs = 2).shown)
        val eat = all.copy(found = all.found!!.mapIndexed { i, it -> if (i == 1) it.copy(charger = it.charger.copy(near = listOf(yabrp.shared.plan.Amenity("toilets", 50), yabrp.shared.plan.Amenity("food", 120)))) else it })
        assertEquals(listOf("b"), eat.copy(food = true).shown!!.map { it.charger.id })
    }

    @Test
    fun `a trailer needs more and goes slower, and the bare car stays as it is`() {
        val car = VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019", yabrp.shared.car.CarFacts(190.0, 32.0, 35.8))
        val bare = AppState(vehicle = car)
        assertEquals(CarValues(), bare.carValues)
        assertEquals(1.0, bare.loadFactor, 0.0)
        val towing = bare.copy(loaded = "Trailer")
        assertEquals(285.0, towing.carValues.referenceWhPerKm!!, 0.01)
        assertEquals(1.5, towing.loadFactor, 0.001)
        assertEquals(80.0, towing.wishes.maxSpeedKmh)
        assertEquals(70.0, towing.copy(preferences = towing.preferences.copy(maxSpeedKmh = 70.0)).wishes.maxSpeedKmh)
        assertEquals("not above what the server takes", 190 * 1.7, towing.copy(car = yabrp.shared.car.CarSettings(automatic = false, referenceWhPerKm = 300.0)).carValues.referenceWhPerKm!!, 0.01)
        assertEquals(null, towing.preferences.maxSpeedKmh)
    }

    @Test
    fun `a stop pulled out of the road lands between the right two`() {
        val line = (0..100).map { 60.0 + it / 100.0 to 10.0 }
        val stops = listOf(Place("Position"), Place("B", 60.3, 10.0), Place("C", 60.6, 10.001), Place("D", 61.0, 10.0))
        assertEquals(1, gap(line, stops, 60.1 to 10.0))
        assertEquals(2, gap(line, stops, 60.45 to 10.0))
        assertEquals(3, gap(line, stops, 60.9 to 10.0))
        assertEquals(1, gap(line, listOf(stops[0], stops[3]), 60.9 to 10.0))
    }

    @Test
    fun `an excluded charger stays out, and can come back`() {
        val model = ready()
        model.plan()
        model.waitFor { it.plan != null && it.busy == null }
        val charger = model.state.value.shownStops.firstNotNullOf { it.charger }
        model.exclude(charger)
        assertTrue(model.state.value.changed)
        assertEquals(setOf(charger.id), model().state.value.preferences.excludedChargers)
        assertEquals(setOf(charger.id), model().state.value.excluded.keys)
        model.allow(charger.id)
        assertEquals(emptySet<String>(), model().state.value.preferences.excludedChargers)
    }

    @Test
    fun `places and trips are saved on the phone`() {
        val model = ready()
        val hut = Place("Hut, Norway", 61.0, 10.0)
        model.savePlace("Home", hut)
        model.saveTrip()
        assertEquals(mapOf("Home" to hut), model().state.value.places)
        assertEquals("Current position to Trondheim", model().state.value.trips.single().name)
        model.forgetPlace("Home")
        model.forgetTrip("Current position to Trondheim")
        assertTrue(model().state.value.run { places.isEmpty() && trips.isEmpty() })
    }

    @Test
    fun `a place from the map goes into the trip where the road passes it`() {
        val model = ready()
        model.plan()
        model.waitFor { it.plan != null && it.busy == null }
        model.openSpot(62.0, 10.5)
        assertEquals(Screen.SPOT, model.state.value.screen)
        model.useSpot(asStop = true)
        assertEquals(3, model.state.value.stops.size)
        assertEquals(62.0, model.state.value.stops[1]!!.lat!!, 0.0)
        assertTrue(model.state.value.changed)
    }
}
