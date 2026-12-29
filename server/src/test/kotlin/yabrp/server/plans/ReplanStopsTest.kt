package yabrp.server.plans

import kotlinx.coroutines.runBlocking
import yabrp.server.google.ExternalSources
import yabrp.server.google.Place
import yabrp.server.google.PlaceSearch
import yabrp.server.planner.FakeChargers
import yabrp.server.planner.FakeElevations
import yabrp.server.planner.FakeRoutes
import yabrp.server.planner.FakeWeather
import yabrp.server.planner.at
import yabrp.server.planner.charger
import yabrp.server.planner.stop
import yabrp.server.planner.testCar
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ReplanRequest
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.ChargePoint
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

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
}
