package yabrp.server.planner

import kotlinx.coroutines.test.runTest
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A motorway with a charger every 5 km. Two of three are on the other side, 20 km further than they look. */
class RealDetoursTest {
    private val chargers = Array(80) { charger("C$it", 10.0 + it * 5, 50.0) }
    private val far = chargers.filterIndexed { i, _ -> i % 3 != 0 }.map { it.position }.toSet()
    private val roads = FakeRoutes { _, a, b -> abs(a.km - b.km) + 10 * listOf(a, b).count { it in far } }

    private class Telling(val roads: FakeRoutes, val far: Set<LatLon>) : RouteSource by roads {
        val asked = mutableListOf<List<Passing>>()
        override val knowsDetours get() = true
        override suspend fun detours(places: List<Passing>): List<RoadDetour> {
            asked += places
            return places.map { if (it.place in far) RoadDetour(20_000.0, 20_000 / (110 / 3.6)) else RoadDetour(0.0, 0.0) }
        }
    }

    private suspend fun plan(routes: RouteSource, replan: Replan? = null) = Planner(routes, FakeElevations(), FakeWeather(), FakeChargers(*chargers))
        .planned(PlanRequest(listOf(stop(0.0), stop(400.0, "End")), 90.0, "car"), eGolf(), replan).plan

    @Test
    fun `it finds the chargers on the right side with few requests`() = runTest {
        val telling = Telling(roads, far)
        val plan = plan(telling)
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertTrue(plan.stops.none { LatLon(it.lat, it.lon) in far }, "${plan.stops.map { it.name }}")
        assertTrue(telling.asked.size in 1..5 && telling.asked.all { it.size <= 30 }, "${telling.asked.map { it.size }}")
        // Each charger is asked for once.
        telling.asked.flatten().map { it.place }.let { assertEquals(it.size, it.toSet().size) }
        assertTrue(telling.asked.flatten().all { it.before.km <= it.place.km && it.after.km >= it.place.km && it.after.km - it.before.km <= 20.5 && abs(it.roadM / 1000 - (it.after.km - it.before.km)) < 0.1 })
        // The road confirms it at once.
        assertTrue(roads.calls.size <= 3, "${roads.calls.size}")
        val blind = plan(FakeRoutes { _, a, b -> abs(a.km - b.km) + 10 * listOf(a, b).count { it in far } })
        assertTrue(plan.totals!!.totalMinutes <= blind.totals!!.totalMinutes + 0.1, "${plan.totals} ${blind.totals}")
    }

    @Test
    fun `without an answer it plans as before`() = runTest {
        val silent = object : RouteSource by roads {
            var asked = 0
            override val knowsDetours get() = true
            override suspend fun detours(places: List<Passing>): List<RoadDetour> {
                asked++
                throw SourceException("DOWN", "no answer")
            }
        }
        assertEquals(PlanStatus.OK, plan(silent).status)
        assertEquals(1, silent.asked)
    }

    @Test
    fun `what the answers say about the guesses counts for the other chargers too`() = runTest {
        // Every charger is 3 km further than it looks. Without that knowledge each search runs to those that nobody has asked for.
        val all = Array(200) { charger("D$it", 5.0 + it * 2, 50.0) }
        val longer = FakeRoutes { _, a, b -> abs(a.km - b.km) + 1.5 * listOf(a, b).count { place -> all.any { it.position == place } } }
        val asked = mutableListOf<Int>()
        val telling = object : RouteSource by longer {
            override val knowsDetours get() = true
            override suspend fun detours(places: List<Passing>): List<RoadDetour> {
                asked += places.size
                return places.map { RoadDetour(3_000.0, 3_000 / (110 / 3.6)) }
            }
        }
        val plan = Planner(telling, FakeElevations(), FakeWeather(), FakeChargers(*all)).planned(PlanRequest(listOf(stop(0.0), stop(400.0, "End")), 90.0, "car"), eGolf()).plan
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertTrue(asked.size <= 3, "$asked")
    }
}
