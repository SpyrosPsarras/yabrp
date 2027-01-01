package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.shared.api.ErrorCode
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.SearchResult
import yabrp.shared.api.Status
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug

val CHARGER = PlanCharger("c1", "Charger A", "Network X", VehiclePlug.CCS2, 50.0, "NOBIL, CC BY 4.0")
val TRIP = listOf(
    PlanStop(StopKind.ORIGIN, "Oslo", 59.91, 10.75, 0.0, 0.0, null, 80.0),
    PlanStop(StopKind.CHARGER, "Charger A", 60.79, 11.07, 120_000.0, 95.0, 21.4, 71.0, 27.6, charger = CHARGER),
    PlanStop(StopKind.STOP, "Lillehammer", 61.11, 10.46, 60_000.0, 50.0, 40.0, 40.0),
    PlanStop(StopKind.DESTINATION, "Dombås", 62.07, 9.12, 150_000.0, 125.0, 4.0, null, validStep = false),
)

/** The faster way takes the ferry over the fjord. The other one drives around it. */
val FERRY = Plan(
    PlanStatus.OK, note = "Check the timetable of the ferry", polyline = encode(listOf(59.22 to 10.93, 59.43 to 10.65, 59.42 to 10.48, 59.27 to 10.41)), totals = PlanTotals(80_000.0, 105.0, 0.0, 105.0),
    stops = listOf(
        PlanStop(StopKind.ORIGIN, "Fredrikstad", 59.22, 10.93, 0.0, 0.0, null, 70.0),
        PlanStop(StopKind.DESTINATION, "Tønsberg", 59.27, 10.41, 80_000.0, 105.0, 40.0, null,
            ferries = listOf(PlanFerry("Moss–Horten", 30.0, 15.0, 10_000.0, 40_000.0, 35.0, 55.0, 59.43, 10.65, 59.42, 10.48))),
    ),
    alternatives = listOf(PlanAlternative(
        listOf(PlanStop(StopKind.ORIGIN, "Fredrikstad", 59.22, 10.93, 0.0, 0.0, null, 70.0), PlanStop(StopKind.DESTINATION, "Tønsberg", 59.27, 10.41, 190_000.0, 140.0, 12.0, null)),
        PlanTotals(190_000.0, 140.0, 0.0, 140.0), "Without ferry", estimated = false, polyline = encode(listOf(59.22 to 10.93, 59.74 to 10.20, 59.27 to 10.41)), note = "A long way around",
    )),
)

class PlanTextTest {
    @Test
    fun `where the ways are compared, a way without a road shows only its stops, and a tap on a pale road chooses its plan`() {
        val checked = FERRY.alternatives.single()
        val guess = checked.copy(estimated = true, polyline = null, name = null, stops = listOf(checked.stops[0], TRIP[1].copy(lat = 59.6, lon = 10.5), checked.stops[1]))
        val plan = FERRY.copy(alternatives = listOf(checked, guess))
        val shown = scene(plan, guess, others = true, compares = true)
        assertTrue("no road that nobody worked out", shown.road.isEmpty() && shown.parts.isEmpty())
        assertEquals("~28 min", shown.pins[1].text)
        assertEquals("the best way and the checked one are pale", listOf(0, 1), shown.otherIds)
        assertEquals(1, shown.planAt(shown.pins.size + 1))
        assertEquals(null, shown.planAt(0))
        assertEquals(null, shown.planAt(99))
        val known = scene(plan, guess.copy(polyline = checked.polyline), others = true, compares = true)
        assertTrue("with its road it still has the numbers of an estimate", known.road.size > 2 && known.pins[1].text == "~28 min")
        val around = scene(plan, checked, others = true, compares = true)
        assertTrue(around.road.size > 2 && around.pins.none { it.text.startsWith("~") } && 0 in around.otherIds)
    }

    @Test
    fun `a plan says which weather it tries, and a plan with the forecast says nothing`() {
        fun state(tries: Boolean, wishes: yabrp.shared.plan.Preferences?) = AppState(
            plan = yabrp.shared.api.PlanResponse("p", yabrp.shared.plan.Plan(yabrp.shared.plan.PlanStatus.OK, weatherToTry = tries)), planned = wishes?.let { Trip(emptyList(), 80, null, it, null) },
            // Another month is chosen, and the plan on the screen is still the old one.
            tripWeather = TripWeather(null, month = 1),
        )
        assertEquals("July weather", triedWeather(state(true, yabrp.shared.plan.Preferences(month = 7))))
        assertEquals("-5 °C", triedWeather(state(true, yabrp.shared.plan.Preferences(weather = yabrp.shared.plan.FixedWeather(-5.0)))))
        assertEquals("Not the forecast", triedWeather(state(true, null)))
        assertEquals(null, triedWeather(state(false, yabrp.shared.plan.Preferences())))
    }

    @Test
    fun `a stop to eat keeps its mark, and old plans have none`() {
        val old = """{"id":"p1","plan":{"status":"ok","stops":[{"kind":"origin","name":"A","lat":60.0,"lon":10.0,"distanceM":0.0,"driveMinutes":0.0},{"kind":"stop","name":"Kafé","lat":60.5,"lon":10.0,"distanceM":50000.0,"driveMinutes":40.0},{"kind":"destination","name":"Kafé","lat":61.0,"lon":10.0,"distanceM":50000.0,"driveMinutes":40.0}]}}"""
        val plan = json.decodeFromString<yabrp.shared.api.PlanResponse>(old)
        assertEquals(emptySet<StopKey>(), plan.plan.meals())
        assertTrue("the server never writes it", "meal" !in kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(plan))
        val marked = plan.withMeals(setOf("Kafé" to 1))
        assertEquals("the destination has the same name", listOf(false, true, false), marked.plan.stops.map { it.meal })
        assertEquals("it stays through a restart", marked, json.decodeFromString<yabrp.shared.api.PlanResponse>(json.encodeToString(marked)))
        // The next plan of the drive comes from the server without it.
        assertEquals(marked, plan.withMeals(marked.plan.meals()))
        assertEquals(listOf(R.drawable.ic_navigate, R.drawable.ic_utensils, R.drawable.ic_flag), scene(marked.plan).pins.map { it.icon })
    }

    @Test
    fun `of two stops with the same name only the meal gets the fork and knife`() {
        val stops = TRIP.take(2) + listOf("Mall, Town", "Mall, Town").mapIndexed { i, name -> TRIP[2].copy(name = name, lat = 61.0 + i) } + TRIP.last()
        val plan = PlanResponse("p", FERRY.copy(stops = stops))
        val first = plan.withMeals(setOf("Mall, Town" to 1))
        assertEquals(listOf(false, false, true, false, false), first.plan.stops.map { it.meal })
        assertEquals(listOf(false, false, false, true, false), plan.withMeals(setOf("Mall, Town" to 2)).plan.stops.map { it.meal })
        // After the first stop, the meal is the first of the stops of that name ahead.
        assertEquals(emptySet<StopKey>(), first.plan.meals(from = 3))
        assertEquals(setOf("Mall, Town" to 1), first.plan.meals(from = 2))
    }

    @Test
    fun `a plan that arrives by a time says when to leave, or how late it is`() {
        val now = java.time.LocalDateTime.of(2026, 12, 31, 9, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        fun at(minutes: Int) = kotlin.time.Instant.fromEpochMilliseconds(now + minutes * 60_000L)
        val plan = FERRY.copy(arriveBy = at(300))
        assertEquals("Leave 14:20" to false, leaveText(plan.copy(leaveAt = at(320)), plan.totals!!.totalMinutes, now, own = true))
        assertEquals("Leave now · 25 min late" to true, leaveText(plan.copy(leaveAt = at(0), lateMinutes = 25.0), plan.totals!!.totalMinutes, now, own = true))
        // An alternative of 4 hours: leave 4 hours before the time.
        assertEquals("Leave 10:00" to false, leaveText(plan.copy(leaveAt = at(320)), 240.0, now, own = false))
        assertEquals("Leave now · 60 min late" to true, leaveText(plan.copy(leaveAt = at(320)), 360.0, now, own = false))
        // A plan of the drive keeps the time as a wish, and has nothing to say before.
        assertEquals(null, leaveText(plan, plan.totals!!.totalMinutes, now, own = true))
        assertEquals(null, leaveText(FERRY, 100.0, now, own = true))
    }

    @Test
    fun `times and distances are short`() {
        assertEquals("0 min", duration(0.2))
        assertEquals("28 min", duration(27.6))
        assertEquals("1 h", duration(59.7))
        assertEquals("4 h 35 min", duration(275.0))
        assertEquals("910 m", kilometres(912.0))
        assertEquals("4.2 km", kilometres(4_210.0))
        assertEquals("412 km", kilometres(412_300.0))
    }

    @Test
    fun `each stop says what the driver does there`() {
        val (start, charger, stop, end) = stopLines(TRIP)
        assertEquals(StopLine("A", "Oslo", "Leave with 80%", null, null, false), start)
        assertEquals("1", charger.marker)
        assertEquals("Arrive 21%, charge 28 min to 71%", charger.battery)
        assertEquals("120 km, 1 h 35 min", charger.drive)
        assertEquals("50 kW CCS2, Network X", charger.charger)
        assertEquals("2", stop.marker)
        assertEquals("Arrive 40%", stop.battery)
        assertEquals("B", end.marker)
        assertEquals("Arrive 4%", end.battery)
        assertTrue(end.failed)
    }

    @Test
    fun `the car gets lines that fit beside its map`() {
        assertEquals(listOf("Arrive 21%, leave 71%", "Charge 28 min, 120 km drive"), carLines(TRIP[1]))
        assertEquals(listOf("Arrive 40%", "60 km drive"), carLines(TRIP[2]))
        assertEquals(listOf("Battery empty", "150 km drive"), carLines(TRIP[3].copy(arrivalPercent = -12.0)))
        for (line in TRIP.drop(1).flatMap(::carLines)) assertTrue(line, line.length <= 28)
    }

    @Test
    fun `a ferry is not driving`() {
        val stop = FERRY.stops.last()
        assertEquals(60.0, stop.roadMinutes, 1e-9)
        assertEquals(70_000.0, stop.roadM, 1e-9)
        assertEquals("80 km, ferry", carLines(stop)[1])
    }

    @Test
    fun `a stop that the car cannot reach has no negative battery`() {
        assertEquals("Battery empty before this stop", stopLines(listOf(TRIP[0], TRIP[3].copy(arrivalPercent = -12.0)))[1].battery)
    }

    @Test
    fun `a good plan has no problem`() = assertNull(problem(Plan(PlanStatus.OK)))

    @Test
    fun `a failed plan says why`() {
        assertEquals("No charger between km 210 and 340", problem(Plan(PlanStatus.INVALID, reason = "No charger between km 210 and 340"))!!.second)
        assertTrue(problem(Plan(PlanStatus.NOTFOUND))!!.second.isNotBlank())
        assertTrue("key" in problem(Plan(PlanStatus.ERROR, code = "GOOGLE_KEY_REJECTED"))!!.second)
        assertTrue("log" in problem(Plan(PlanStatus.ERROR, code = "INTERNAL"))!!.second)
        assertTrue("did not answer" in problem(Plan(PlanStatus.ERROR, code = "SOURCE_UNAVAILABLE"))!!.second)
        assertTrue("SOMETHING_NEW" in problem(Plan(PlanStatus.ERROR, code = "SOMETHING_NEW"))!!.second)
    }

    @Test
    fun `a place of the user fits when each typed word begins one of its words`() {
        val state = AppState(places = mapOf("Home" to Place("Example Road 1, Midtown", 60.0, 10.0), "Cabin" to Place("Høyfjell", 61.0, 10.0)), recent = listOf(Place("Trondheim", 63.43, 10.4), Place("Αθήνα", 37.98, 23.73)))
        fun names(typed: String) = ownPlaces(state, typed).map { it.name }
        assertEquals(listOf("Current position", "Home", "Cabin", "Trondheim", "Αθήνα"), names(""))
        assertEquals(emptyList<String>(), names("oslo"))
        assertEquals("the middle of a word is no fit", emptyList<String>(), names("heim"))
        assertEquals(listOf("Trondheim"), names("TRON"))
        assertEquals("the address too", listOf("Home"), names("midt exam"))
        assertEquals(listOf("Cabin"), names("hoyf"))
        assertEquals(listOf("Αθήνα"), names("αθη"))
        assertEquals("a drive starts at the car", listOf("Home"), ownPlaces(state.copy(searchFrom = Screen.NAVIGATION), "").map { it.name }.take(1))
    }

    @Test
    fun `a search result says what sort of place it is`() {
        assertEquals("City · Norway · 12 km", details(SearchResult("Trondheim, Norway", 63.4, 10.4, kind = "city"), "12 km"))
        assertEquals("Norway", details(SearchResult("Trondheim, Norway", 63.4, 10.4), null))
        assertNull(details(SearchResult("Trondheim", 63.4, 10.4), null))
    }

    @Test
    fun `every code of the server has its own words`() {
        val texts = ErrorCode.entries.associateWith { explain(it.name, null) }
        texts.forEach { (code, text) -> assertFalse("$code has no words", code.name in text || "reported" in text) }
        assertEquals("two codes share their words", texts.size, texts.values.toSet().size)
        assertEquals("The server reported X.\nDetails: y", explain("X", "y"))
    }

    @Test
    fun `the server status warns about what will go wrong`() {
        assertEquals(emptyList<String>(), warnings(Status("1", "google", 5000, 3600)))
        assertTrue("charger" in warnings(Status("1", "google", 0)).single())
        assertTrue("key" in warnings(Status("1", "missing", 10, 60)).single())
        assertTrue("made-up" in warnings(Status("1", "fake", 10, 60)).single())
        assertTrue("40 days" in warnings(Status("1", "google", 10, 40 * 86_400L)).single())
    }

    @Test
    fun `the battery now follows the distance left to the next stop`() {
        assertEquals(80, batteryAt(TRIP, 1, 120_000.0))
        assertEquals(51, batteryAt(TRIP, 1, 60_000.0))
        assertEquals(21, batteryAt(TRIP, 1, 0.0))
        assertEquals(80, batteryAt(TRIP, 1, 500_000.0))
        assertNull(batteryAt(TRIP, 9, 0.0))
    }

    @Test
    fun `the drive panel shows the battery now and the next stop`() {
        assertEquals("Battery about 51%" to "Next: Charger A, arrive 21%, charge to 71%", driveLines(TRIP, 0, 60_000.0, arrived = false))
        assertEquals("Charge to 71%, about 28 min" to "Then: Lillehammer, arrive 40%", driveLines(TRIP, 0, 0.0, arrived = true))
        assertEquals("Arrived at Dombås" to "", driveLines(TRIP, 2, 0.0, arrived = true))
    }

    @Test
    fun `navigate explains why it is off`() {
        val plan = Plan(PlanStatus.OK, stops = TRIP)
        assertNull(navigateBlocked(MapKey.READY, plan))
        assertTrue("Google key" in navigateBlocked(MapKey.NONE, plan)!!)
        assertTrue("Restart" in navigateBlocked(MapKey.RESTART, plan)!!)
        assertTrue("plan" in navigateBlocked(MapKey.READY, Plan(PlanStatus.NOTFOUND))!!)
    }

    @Test
    fun `decodes the polyline of Google's documentation`() {
        assertEquals(listOf(38.5 to -120.2, 40.7 to -120.95, 43.252 to -126.453), decodePolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@"))
    }

    @Test
    fun `a broken polyline draws nothing`() {
        assertEquals(emptyList<Any>(), decodePolyline(""))
        assertEquals(emptyList<Any>(), decodePolyline("_p~iF~ps|U_"))
    }

    @Test
    fun `the sketch fits, keeps north up and the shape`() {
        val (south, north, east) = project(listOf(60.0 to 10.0, 61.0 to 10.0, 60.0 to 12.0), 300f, 200f)
        assertTrue(north.second < south.second)
        assertTrue(east.first > south.first)
        // At 60 degrees north, 2 degrees of longitude are about as long as 1 degree of latitude.
        assertEquals(1.0, ((east.first - south.first) / (south.second - north.second)).toDouble(), 0.05)
        for ((x, y) in listOf(south, north, east)) assertTrue(x in 0f..300f && y in 0f..200f)
    }

    @Test
    fun `the sketch drops points that nobody can see, but keeps the ends`() {
        val line = List(10_000) { it * 0.05f to 0f }
        val thin = thin(line, 4f)
        assertTrue("${thin.size}", thin.size in 100..130)
        assertEquals(line.first(), thin.first())
        assertEquals(line.last(), thin.last())
        assertEquals(emptyList<Any>(), thin(emptyList(), 4f))
    }

    @Test
    fun `one point lands in the middle`() = assertEquals(listOf(150f to 100f), project(listOf(60.0 to 10.0), 300f, 200f))

    @Test
    fun `times of arrival add the extra time of each charge stop`() {
        val zone = java.time.ZoneId.of("Europe/Oslo")
        val start = java.time.ZonedDateTime.of(2026, 12, 26, 20, 0, 0, 0, zone).toInstant().toEpochMilli()
        val totals = yabrp.shared.plan.PlanTotals(330_000.0, driveMinutes = 270.0, chargeMinutes = 27.6, totalMinutes = 302.6)
        val times = schedule(TRIP, totals, start).map { clock(it.first, start, zone) to clock(it.second, start, zone) }
        assertEquals(listOf("20:00" to "20:00", "21:35" to "22:07", "22:57" to "22:57", "Sun 01:02" to "Sun 01:02"), times)
    }

    @Test
    fun `charging near a stop has no extra time, because the car is parked for the stay anyway`() {
        val near = PlanCharger("test:a", "A", null, VehiclePlug.CCS2, 135.0, "Test")
        val stops = listOf(
            PlanStop(StopKind.ORIGIN, "Start", 60.0, 10.0, 0.0, 0.0, departurePercent = 90.0),
            PlanStop(StopKind.STOP, "Mall", 60.5, 10.0, 50_000.0, 30.0, 60.0, 100.0, chargeMinutes = 20.0, waitMinutes = 56.4, charger = near, walkM = 350, stayMinutes = 65.0),
            PlanStop(StopKind.CHARGER, "Road", 61.0, 10.0, 50_000.0, 30.0, 50.0, 80.0, chargeMinutes = 10.0, charger = near.copy(id = "test:b")),
            PlanStop(StopKind.DESTINATION, "End", 61.5, 10.0, 50_000.0, 30.0, 50.0),
        )
        val totals = PlanTotals(150_000.0, driveMinutes = 90.0, chargeMinutes = 30.0, totalMinutes = 90 + 30 + 56.4 + 5)
        val times = schedule(stops, totals, 0L).map { (it.first / 60_000.0) to (it.second / 60_000.0) }
        assertEquals(30.0 + 76.4, times[1].second, 1e-3)
        assertEquals(106.4 + 30 + 15, times[2].second, 1e-3)
        assertTrue(stops[1].chargesNear && !stops[2].chargesNear)
    }

    @Test
    fun `the map marks the road to a stop that the battery does not reach`() {
        val scene = scene(Plan(PlanStatus.INVALID, stops = TRIP), chosen = 1)
        assertEquals(listOf("80%", "28 min", "40%", "4%"), scene.pins.map { it.text })
        assertEquals(listOf(false, true, false, false), scene.pins.map { it.chosen })
        assertEquals(1, scene.failed.size)
        assertTrue(!scene.estimate)
        assertTrue("an alternative has no road of its own", scene(Plan(PlanStatus.OK, stops = TRIP), PlanAlternative(TRIP.take(2), PlanTotals(1.0, 1.0, 1.0, 1.0))).estimate)
        val dry = scene(FERRY, FERRY.alternatives.single())
        assertTrue("a checked road is its own", !dry.estimate && dry.crossings.isEmpty() && dry.road.size == 3)
        assertEquals(listOf("Moss–Horten"), scene(FERRY).crossings.map { it.name })
    }

    @Test
    fun `the sun is up at noon in summer and down in the evening in winter`() {
        fun height(time: String) = sunHeight(59.9, 10.75, java.time.Instant.parse(time).toEpochMilli())
        // Oslo: 53.5 degrees at the highest in June, 6.7 in December.
        assertEquals(53.5, height("2026-06-21T11:19:00Z"), 1.0)
        assertEquals(6.7, height("2026-12-21T11:15:00Z"), 1.0)
        assertTrue(height("2026-12-21T17:00:00Z") < 0)
    }

    @Test
    fun `a part of a line starts and ends between its points`() {
        val line = listOf(60.0 to 10.0, 61.0 to 10.0, 62.0 to 10.0)
        val part = line.part(55_597.0, 166_792.0)
        assertEquals(listOf(60.5, 61.0, 61.5), part.map { Math.round(it.first * 100) / 100.0 })
        assertEquals(emptyList<Any>(), line.part(500_000.0, 600_000.0))
        assertEquals(listOf(60.0 to 10.0, 62.0 to 10.0), spaced(line, 150_000.0))
    }

    @Test
    fun `a tag says what is better in another plan`() {
        val totals = PlanTotals(100_000.0, 60.0, 30.0, 95.0, 20_000.0)
        val stops = TRIP
        val plan = Plan(PlanStatus.OK, stops = stops, totals = totals)
        assertEquals("Fewer stops", tag(plan, PlanAlternative(stops.filter { it.charger == null }, totals)))
        assertEquals("Saves energy", tag(plan, PlanAlternative(stops, totals.copy(energyWh = 18_000.0))))
        assertEquals("Without ferry", tag(plan, PlanAlternative(stops, totals, "Without ferry")))
        assertEquals(null, tag(plan, PlanAlternative(stops, totals)))
        assertEquals(listOf("+4 min", "Same time", "-1 h"), listOf(4.0, 0.2, -60.0).map(::difference))
    }
}
