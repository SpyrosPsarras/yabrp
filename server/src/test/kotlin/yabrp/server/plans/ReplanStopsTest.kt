package yabrp.server.plans

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import yabrp.server.google.ExternalSources
import yabrp.server.google.Place
import yabrp.server.google.PlaceSearch
import yabrp.server.planner.FakeChargers
import yabrp.server.planner.FakeElevations
import yabrp.server.planner.FakeRoutes
import yabrp.server.planner.FakeWeather
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.at
import yabrp.server.planner.charger
import yabrp.server.planner.stop
import yabrp.server.planner.testCar
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.LatLon
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.ChargePoint
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.StayCharge
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopAsks
import yabrp.shared.plan.asking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toKotlinInstant

/** What a replan makes of the stops of the user. The car charges with 40 kW, so 1% takes 36 seconds, and 1 km is 0.5%. */
class ReplanStopsTest {
    private val car = testCar.copy(dcKw = 40.0, chargeCurve = listOf(ChargePoint(0.0, 40.0), ChargePoint(100.0, 40.0)))
    private var now = Instant.parse("2026-12-26T12:00:00Z")
    private val there = charger("There", 50.0, 50.0)
    private val plans = Plans(
        ExternalSources(FakeRoutes(), FakeElevations(), FakeWeather(), object : PlaceSearch { override suspend fun search(text: String) = emptyList<Place>() }),
        "fake", FakeChargers(there), 20.seconds, clock = { now },
    )
    private val lunch = stop(50.0, "Lunch").copy(stayMinutes = 65.0)

    private fun make(vararg stops: Stop) = runBlocking { plans.create(PlanRequest(stops.toList(), 90.0, car.id), car) }.also { assertEquals(PlanStatus.OK, it.plan.status, it.plan.reason) }

    private fun again(old: PlanResponse, km: Double, percent: Double, via: Stop? = null, driven: Double = km): PlanResponse = runBlocking {
        val here = at(km)
        plans.replan(old.id, ReplanRequest(here.lat, here.lon, percent, distanceM = driven * 1000, via = via))!!
    }

    private fun stops(plan: PlanResponse) = runBlocking { plans.trace(plan.id)!!.request.stops }

    private fun live(plan: PlanResponse, km: Double, percent: Double) = runBlocking {
        val here = at(km)
        plans.live(plan.id, LiveRequest(listOf(LiveSample(now.seconds(), percent, lat = here.lat, lon = here.lon))))
    }

    @Test
    fun `a car that charges where its driver stays gets the rest of the charge and of the stay`() {
        for (wish in listOf(null, ChargeNear(there.id))) {
            val made = make(stop(0.0, "Home"), lunch.copy(chargeNear = wish), stop(170.0, "End"))
            assertEquals(there.id, made.plan.stops[1].charger?.id)
            live(made, 25.0, 77.0)
            now = now.plusSeconds(900)
            live(made, 50.0, 30.0)
            now = now.plusSeconds(20 * 60)

            val first = again(made, 50.0, 45.0)
            assertEquals(PlanStatus.OK, first.plan.status, first.plan.reason)
            assertEquals(listOf("Your position", "Lunch", "End"), first.plan.stops.map { it.name })
            assertEquals(there.id, first.plan.stops[1].charger?.id)
            assertEquals(45.0, first.plan.stops[1].stayMinutes!!, 0.1)

            // The next plan goes on from that one. With less than 20 minutes left it still charges, because the car is there.
            now = now.plusSeconds(30 * 60)
            val second = again(first, 50.0, 60.0, driven = 0.0)
            assertEquals(PlanStatus.OK, second.plan.status, second.plan.reason)
            assertEquals(there.id, second.plan.stops[1].charger?.id)
            assertEquals(15.0, second.plan.stops[1].stayMinutes!!, 0.1)
        }
    }

    /** Nobody tells the battery, so for yabrp it is as low as on arrival. The first position after the charge is still close to the charger. */
    @Test
    fun `a car that stood at its charge stop and drove on is not sent back to it`() {
        fun left(standsMinutes: Int, km: Double, kmh: Double): List<String> {
            val made = make(stop(0.0, "Home"), stop(50.0, "Fast").copy(chargeHere = true, chargeToPercent = 80.0), stop(170.0, "End"))
            fun drives(km: Double, kmh: Double, seconds: Long, percent: Double? = null) = runBlocking {
                now = now.plusSeconds(seconds)
                plans.live(made.id, LiveRequest(listOf(at(km).let { LiveSample(now.seconds(), percent, lat = it.lat, lon = it.lon, speed = kmh) })))
            }
            drives(0.0, 50.0, 0, 90.0)
            for (i in 1..100) drives(i * 0.5, 90.0, 20)
            repeat(standsMinutes * 2) { drives(50.0, 0.0, 30) }
            // One speed alone can be a wrong one of the phone.
            drives((50.0 + km) / 2, kmh, 4)
            drives(km, kmh, 4)
            return stops(again(made, km, 30.0)).map { it.label!! }
        }
        assertEquals(listOf("Your position", "End"), left(10, 50.07, 40.0))
        // Still there, or not there yet.
        assertEquals(listOf("Your position", "Fast", "End"), left(10, 50.0, 0.0))
        assertEquals(listOf("Your position", "Fast", "End"), left(0, 50.07, 40.0))
    }

    /** The phone says that the driver goes on without it. 1 km is 0.5%. */
    private fun without(chargers: List<yabrp.server.planner.Charger>, percent: Double, user: Boolean, km: Double = 54.0): List<PlanResponse> {
        val plans = Plans(
            ExternalSources(FakeRoutes(), FakeElevations(), FakeWeather(), object : PlaceSearch { override suspend fun search(text: String) = emptyList<Place>() }),
            "fake", FakeChargers(*chargers.toTypedArray()), 20.seconds, clock = { now },
        )
        return runBlocking {
            val stops = listOfNotNull(stop(0.0, "Home"), stop(50.0, "Fast").copy(chargeHere = true).takeIf { user }, stop(170.0, "End"))
            val made = plans.create(PlanRequest(stops, if (user) 90.0 else 60.0, car.id), car)
            assertEquals("There", made.plan.stops[1].charger?.name, "${made.plan.status}")
            val here = at(km)
            plans.live(made.id, LiveRequest(listOf(LiveSample(now.seconds(), percent, lat = here.lat, lon = here.lon, speed = 90.0)), visits = mapOf(1 to StopVisit.SKIPPED)))
            val first = plans.replan(made.id, ReplanRequest(here.lat, here.lon, percent, distanceM = km * 1000))!!
            // A tracker of its own begins with each plan, and the memory must not begin again.
            val on = at(km + 0.5)
            now = now.plusSeconds(120)
            listOf(first, plans.replan(first.id, ReplanRequest(on.lat, on.lon, percent - 0.25, distanceM = 500.0))!!)
        }
    }

    @Test
    fun `a charger that the driver left out is no stop again while others are in reach`() {
        val others = listOf(there, charger("Next", 75.0, 50.0), charger("Later", 100.0, 50.0))
        for (user in listOf(true, false)) for (plan in without(others, percent = 35.0, user)) {
            assertEquals(PlanStatus.OK, plan.plan.status, plan.plan.reason)
            assertEquals(emptyList(), plan.plan.stops.filter { it.charger?.name == "There" || it.name == "Fast" }.map { it.name }, "chosen by the user $user")
        }
    }

    @Test
    fun `it is one again when it is the only one in reach`() {
        for (user in listOf(true, false)) {
            val (first, second) = without(listOf(there, charger("Far", 150.0, 50.0)), percent = 20.0, user)
            assertEquals(PlanStatus.OK, first.plan.status, first.plan.reason)
            assertEquals("There", first.plan.stops[1].charger?.name)
            assertEquals("There", second.plan.stops[1].charger?.name, "also from the next plan, ${second.plan.reason}")
        }
    }

    /** The phone names the charger that the driver skipped with a tap in each replan. */
    private fun skipped(chargers: List<yabrp.server.planner.Charger>, percent: Double, vararg km: Double, user: Boolean = false, via: Stop? = null): List<PlanResponse> {
        val plans = Plans(
            ExternalSources(FakeRoutes(), FakeElevations(), FakeWeather(), object : PlaceSearch { override suspend fun search(text: String) = emptyList<Place>() }),
            "fake", FakeChargers(*chargers.toTypedArray()), 20.seconds, clock = { now },
        )
        return runBlocking {
            val stops = listOfNotNull(stop(0.0, "Home"), stop(50.0, "Fast").copy(chargeHere = true).takeIf { user }, stop(170.0, "End"))
            var plan = plans.create(PlanRequest(stops, if (user) 90.0 else 60.0, car.id), car)
            assertEquals("There", plan.plan.stops[1].charger?.name, "${plan.plan.status}")
            var before = 0.0
            km.mapIndexed { i, at ->
                now = now.plusSeconds(120)
                val here = at(at)
                plan = plans.replan(plan.id, ReplanRequest(here.lat, here.lon, percent - (at - km[0]) / 2, distanceM = (at - before) * 1000, via = via.takeIf { i == 0 }, skipped = setOf(there.id)))!!
                before = at
                plan
            }
        }
    }

    @Test
    fun `a charger that the driver skipped long before it is no stop again, in no later plan`() {
        val others = listOf(there, charger("Next", 75.0, 50.0), charger("Later", 100.0, 50.0))
        for (user in listOf(true, false)) for (plan in skipped(others, 55.0, 10.0, 15.0, 45.0, user = user)) {
            assertEquals(PlanStatus.OK, plan.plan.status, plan.plan.reason)
            assertEquals(emptyList(), plan.plan.stops.filter { it.charger?.name == "There" || it.name == "Fast" }.map { it.name }, "chosen by the user $user")
            assertEquals(null, plan.plan.note)
        }
    }

    @Test
    fun `a skipped charger comes back when no plan works without it, and the plan says so`() {
        for (user in listOf(true, false)) for (plan in skipped(listOf(there, charger("Far", 150.0, 50.0)), 40.0, 10.0, 12.0, user = user)) {
            assertEquals(PlanStatus.OK, plan.plan.status, plan.plan.reason)
            assertEquals("There", plan.plan.stops[1].charger?.name)
            assertEquals("You skipped There, but yabrp found no plan without it", plan.plan.note)
        }
    }

    @Test
    fun `who asks for a skipped charger gets it`() {
        val others = listOf(there, charger("Next", 75.0, 50.0), charger("Later", 100.0, 50.0))
        val plan = skipped(others, 55.0, 10.0, via = stop(50.0, "There").copy(chargeHere = true)).single()
        assertEquals("There", plan.plan.stops[1].charger?.name)
        assertEquals(null, plan.plan.note)
    }

    /** From a review: the place of the user has a charger near it, and the driver goes on without that charge. */
    @Test
    fun `a place stays when only its charger is left out`() {
        val made = make(stop(0.0, "Home"), lunch, stop(170.0, "End"))
        val got = mutableListOf<String>()
        for (km in listOf(40.0, 47.0)) {
            val here = at(km)
            val asked = runBlocking {
                plans.live(made.id, LiveRequest(listOf(LiveSample(now.seconds(), 60.0, lat = here.lat, lon = here.lon, speed = 90.0)), visits = mapOf(1 to StopVisit.SKIPPED)))
                stops(again(made, km, 60.0)).map { it.label }
            }
            println("REVIEW S-a ${made.plan.stops[1].name} charger ${made.plan.stops[1].charger?.id} walk ${made.plan.stops[1].walkM}, at $km km the next plan has $asked")
            got += asked.toString()
        }
        assertEquals(List(2) { "[Your position, Lunch, End]" }, got)
    }

    /** From a review: five minutes within a kilometre of the charger looked like having been there. */
    @Test
    fun `a queue before the charge stop does not take it out of the trip`() {
        for (minutes in listOf(0, 6, 15)) for (km in listOf(49.3, 49.6)) for (percent in listOf(30.0, 60.0)) {
            val made = make(stop(0.0, "Home"), stop(50.0, "Fast").copy(chargeHere = true, chargeToPercent = 80.0), stop(170.0, "End"))
            val phone = yabrp.shared.live.TripTracker(made.plan)
            fun drives(km: Double, kmh: Double, seconds: Long, percent: Double? = null) = runBlocking {
                now = now.plusSeconds(seconds)
                val sample = at(km).let { LiveSample(now.seconds(), percent, lat = it.lat, lon = it.lon, speed = kmh) }
                phone.add(sample)
                plans.live(made.id, LiveRequest(listOf(sample)))
            }
            drives(0.0, 50.0, 0, 90.0)
            for (i in 1..98) drives(i * 0.5, 90.0, 20)
            drives(49.2, 20.0, 20)
            repeat(minutes * 2) { drives(49.2, 0.0, 30) }
            drives(49.25, 30.0, 6)
            drives(km, 30.0, 6)
            val asked = stops(again(made, km, percent, driven = phone.status().distanceM / 1000)).map { it.label }
            assertEquals(listOf("Your position", "Fast", "End"), asked, "$minutes min, then at $km km with $percent%")
        }
    }

    @Test
    fun `to go to a place first moves the visit that is meant, and not another one at the same place`() {
        val near = ChargeNear(there.id)
        val made = make(stop(0.0, "Home"), lunch.copy(chargeNear = near), stop(100.0, "Museum"), stop(50.0, "Dinner").copy(stayMinutes = 65.0, chargeNear = near), stop(120.0, "End"))
        fun names(plan: PlanResponse) = stops(plan).map { it.label }

        assertEquals(listOf("Your position", "Lunch", "Museum", "Dinner", "End"), names(again(made, 10.0, 80.0, via = lunch.copy(chargeNear = near))))
        assertEquals(listOf("Your position", "Dinner", "Lunch", "Museum", "End"), names(again(made, 10.0, 80.0, via = stop(50.0, "Dinner").copy(chargeNear = near))))
        // The app can know only the name of the charger. Then it is the next visit, and lunch is over at 70 km.
        assertEquals(listOf("Your position", "Dinner", "Museum", "End"), names(again(made, 70.0, 80.0, via = stop(50.0, "There").copy(chargeNear = near))))
    }

    /** The phone can say something about the drive while the server is still working on its new plan. */
    private val walk = charger("Walk", 50.0, 50.0, eastKm = 0.3)
    private val stays = Plans(
        ExternalSources(FakeRoutes(), FakeElevations(), FakeWeather(), object : PlaceSearch { override suspend fun search(text: String) = emptyList<Place>() }),
        "fake", FakeChargers(walk, charger("Road", 120.0, 50.0)), 20.seconds, clock = { now },
    )

    /** What the app sends from the page of the next stop: the place of the charger, because it does not know the user's. */
    private fun wish(stop: Stop, km: Double = 20.0, percent: Double = 80.0, minutesThere: Long = 0, wish: Stop.() -> Stop): List<Stop> = runBlocking {
        val made = stays.create(PlanRequest(listOf(stop(0.0, "Home"), stop, stop(170.0, "End")), 90.0, car.id), car)
        assertEquals(PlanStatus.OK, made.plan.status, made.plan.reason)
        val seen = made.plan.stops[1]
        fun sample(km: Double, percent: Double) = at(km).let { LiveRequest(listOf(LiveSample(now.seconds(), percent, lat = it.lat, lon = it.lon))) }
        stays.live(made.id, sample(km, percent))
        now = now.plusSeconds(minutesThere * 60)
        val here = at(km)
        val new = stays.replan(made.id, ReplanRequest(here.lat, here.lon, percent, distanceM = km * 1000, via = Stop(seen.lat, seen.lon, seen.name).wish()))!!
        assertEquals(PlanStatus.OK, new.plan.status, new.plan.reason)
        stays.trace(new.id)!!.request.stops
    }

    @Test
    fun `every new wish for the next stop reaches the plan, and the others stay`() {
        for (near in listOf(ChargeNear(walk.id), ChargeNear())) {
            val mall = stop(50.0, "Mall").copy(stayMinutes = 65.0, minArrivalPercent = 20.0, chargeNear = near)
            val (_, all, end) = wish(mall) { copy(stayMinutes = 120.0, chargeToPercent = 100.0, minArrivalPercent = 30.0, chargeNear = near) }
            assertEquals(mall.copy(stayMinutes = 120.0, chargeToPercent = 100.0, minArrivalPercent = 30.0), all)
            assertEquals("End", end.label)
            assertEquals(mall.copy(chargeToPercent = 100.0), wish(mall) { copy(chargeToPercent = 100.0, chargeNear = near) }[1])
            val later = now.plusSeconds(4 * 3600).toKotlinInstant()
            assertEquals(mall.copy(stayMinutes = null, leaveAt = later), wish(mall) { copy(leaveAt = later, chargeNear = near) }[1])
        }
    }

    @Test
    fun `another choice for the charge leaves the stop once, at the place of the user`() {
        val mall = stop(50.0, "Mall").copy(stayMinutes = 65.0, chargeNear = ChargeNear(walk.id))
        assertEquals(listOf(mall.copy(chargeNear = ChargeNear())), wish(mall) { copy(chargeNear = ChargeNear()) }.drop(1).dropLast(1))
        assertEquals(listOf(mall.copy(chargeNear = null)), wish(mall) { this }.drop(1).dropLast(1))
        assertEquals(listOf(mall.copy(chargeNear = null, stayCharge = StayCharge.ALWAYS)), wish(mall) { copy(stayCharge = StayCharge.ALWAYS) }.drop(1).dropLast(1))
    }

    @Test
    fun `a wish during the stay leaves only the rest of it`() {
        val mall = stop(50.0, "Mall").copy(stayMinutes = 65.0, chargeNear = ChargeNear(walk.id))
        val stop = wish(mall, 50.0, 65.0, minutesThere = 30) { copy(chargeToPercent = 100.0, chargeNear = ChargeNear(walk.id)) }.drop(1).dropLast(1).single()
        assertEquals(mall.copy(stayMinutes = 35.0, chargeToPercent = 100.0), stop)
    }

    /** What the page of the next stop shows and sends. */
    @Test
    fun `the plan says what the user wants at a stop, and a wish can go back to none`() = runBlocking {
        val mall = stop(50.0, "Mall").copy(stayMinutes = 65.0)
        fun PlanResponse.mall() = plan.stops.single { it.name == "Mall" }
        suspend fun go(old: PlanResponse, km: Double, asks: StopAsks?): PlanResponse {
            val seen = old.mall()
            val here = at(km)
            return stays.replan(old.id, ReplanRequest(here.lat, here.lon, 90 - km / 2, distanceM = 1_000.0, via = Stop(seen.lat, seen.lon, seen.name).asking(asks), allWishes = true))!!.also { assertEquals(PlanStatus.OK, it.plan.status, it.plan.reason) }
        }
        val made = stays.create(PlanRequest(listOf(stop(0.0, "Home"), mall, stop(230.0, "End")), 90.0, car.id), car)
        assertEquals(walk.id, made.mall().charger?.id)
        assertEquals(StopAsks(stayMinutes = 65.0), made.mall().wishes, "the charger is the choice of the planner")
        val full = go(made, 1.0, made.mall().wishes!!.copy(chargeToPercent = 100.0))
        assertEquals(StopAsks(stayMinutes = 65.0, chargeToPercent = 100.0), full.mall().wishes)
        assertEquals(walk.id, full.mall().charger?.id)
        // A replan that is about something else, and the one after it.
        val on = at(3.0).let { stays.replan(full.id, ReplanRequest(it.lat, it.lon, 88.5, distanceM = 2_000.0))!! }
        assertEquals(full.mall().wishes, on.mall().wishes)
        val none = go(on, 4.0, null)
        assertEquals(null, none.mall().wishes)
        assertEquals(listOf("Mall"), stays.trace(none.id)!!.request.stops.drop(1).dropLast(1).map { it.label })
        assertEquals(null, stays.trace(none.id)!!.request.stops[1].run { stayMinutes ?: chargeToPercent })
        val always = go(none, 5.0, StopAsks(stayCharge = StayCharge.ALWAYS))
        assertEquals(StopAsks(stayCharge = StayCharge.ALWAYS), at(6.0).let { stays.replan(always.id, ReplanRequest(it.lat, it.lon, 87.0, distanceM = 1_000.0))!! }.mall().wishes, "not a charger that he never chose")
        // Nothing in the answer for a stop without a wish.
        assertTrue("wishes" !in Json { encodeDefaults = true }.encodeToString(none))
    }

    /** A road source that answers the first plan and then no more. The app waits only a little longer than the limit of one plan. */
    @Test
    fun `the plans of one replan share the time limit of one`() = runBlocking {
        var hangs = false
        val roads = FakeRoutes()
        val slow = object : RouteSource by roads {
            override suspend fun route(points: List<LatLon>, options: RouteOptions) = if (hangs) kotlinx.coroutines.awaitCancellation() else roads.route(points, options)
        }
        val plans = Plans(
            ExternalSources(slow, FakeElevations(), FakeWeather(), object : PlaceSearch { override suspend fun search(text: String) = emptyList<Place>() }),
            "fake", FakeChargers(there, charger("Next", 75.0, 50.0), charger("Later", 100.0, 50.0)), 3.seconds, clock = { now },
        )
        val made = plans.create(PlanRequest(listOf(stop(0.0, "Home"), stop(170.0, "End")), 60.0, car.id), car)
        val here = at(53.0)
        plans.live(made.id, LiveRequest(listOf(LiveSample(now.seconds(), 34.0, lat = here.lat, lon = here.lon, speed = 90.0)), visits = mapOf(1 to StopVisit.SKIPPED)))
        hangs = true
        val took = kotlin.time.measureTime { plans.replan(made.id, ReplanRequest(here.lat, here.lon, 34.0, distanceM = 53_000.0, skipped = setOf("test:Next"))) }
        assertTrue(took < 4.seconds, "$took")
    }

    /** "Always" without a stay: the charge is the stay, 20 minutes at least. */
    @Test
    fun `a new plan during a charge that the driver waits for goes on with the rest of it`() {
        fun there(plan: PlanResponse, percent: Double) = runBlocking { at(50.0).let { stays.live(plan.id, LiveRequest(listOf(LiveSample(now.seconds(), percent, lat = it.lat, lon = it.lon)))) } }
        fun new(plan: PlanResponse, percent: Double, km: Double) = runBlocking { at(50.0).let { stays.replan(plan.id, ReplanRequest(it.lat, it.lon, percent, distanceM = km * 1000))!! } }
        val made = runBlocking { stays.create(PlanRequest(listOf(stop(0.0, "Home"), stop(50.0, "Mall").copy(stayCharge = StayCharge.ALWAYS), stop(100.0, "End")), 90.0, car.id), car) }
        val whole = made.plan.stops[1].chargeMinutes
        assertEquals(20.0, whole, 1.0)
        there(made, 65.0)
        now = now.plusSeconds(10 * 60)
        val first = new(made, 75.0, 50.0)
        assertEquals(whole - 10, first.plan.stops.single { it.name == "Mall" }.chargeMinutes, 1.5)
        // And the plan after that one too.
        now = now.plusSeconds(5 * 60)
        val second = new(first, 80.0, 0.0)
        assertEquals(listOf("Your position", "End"), second.plan.stops.map { it.name }.filter { it != "Mall" })
        assertTrue((second.plan.stops.find { it.name == "Mall" }?.chargeMinutes ?: 0.0) <= 6.5, "${second.plan.stops}")
    }

    @Test
    fun `a finished plan reaches the driver, also when the status of the trip fails`() {
        var meanwhile: suspend () -> Unit = {}
        val roads = FakeRoutes()
        val busy = Plans(
            ExternalSources(object : RouteSource by roads { override suspend fun route(waypoints: List<LatLon>, options: RouteOptions) = roads.route(waypoints, options).also { meanwhile() } },
                FakeElevations(), FakeWeather(), object : PlaceSearch { override suspend fun search(text: String) = emptyList<Place>() }),
            "fake", FakeChargers(there), 20.seconds, clock = { now },
        )
        val made = runBlocking { busy.create(PlanRequest(listOf(stop(0.0, "Home"), lunch, stop(170.0, "End")), 90.0, car.id), car) }
        runBlocking {
            for (km in listOf(48.0, 49.0, 49.5, 50.2, 50.4, 50.6)) {
                now = now.plusSeconds(20)
                at(km).let { busy.live(made.id, LiveRequest(listOf(LiveSample(now.seconds(), 60.0, speed = 80.0, lat = it.lat, lon = it.lon)))) }
            }
            // The car is past the charger, and the phone knows first that it does not go back.
            meanwhile = { runCatching { busy.live(made.id, LiveRequest(emptyList(), visits = mapOf(1 to StopVisit.SKIPPED))) } }
            val here = at(50.6)
            val new = busy.replan(made.id, ReplanRequest(here.lat, here.lon, 60.0, distanceM = 50_600.0))
            assertEquals(PlanStatus.OK, new?.plan?.status)
        }
    }
}
