package yabrp.server.planner

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.VehiclePlug
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.time.measureTimedValue

class PlannerSpeedTest {
    /** 2 km steps with a point every 50 m, as detailed as a real route. */
    private val routes = object : RouteSource {
        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
            val legs = waypoints.zipWithNext { a, b ->
                val pieces = maxOf(1, (distanceM(a, b) / 50).toInt())
                val line = List(pieces + 1) { between(a, b, it.toDouble() / pieces) }
                val steps = line.windowed(41, 40, partialWindows = true).filter { it.size > 1 }.map {
                    val distance = distanceM(it.first(), it.last())
                    RouteStep(distance, distance / KMH_110, it)
                }
                val time = steps.sumOf { it.staticDurationS }
                RouteLeg(steps.sumOf { it.distanceM }, time * 1.05, time, steps)
            }
            return Route(legs.flatMap { leg -> leg.steps.flatMap { it.points } }, legs)
        }
    }

    @Test
    fun `500 km with 300 chargers plans in under 2 seconds`() {
        val random = Random(1)
        val chargers = FakeChargers(*Array(300) {
            charger("C$it", random.nextDouble(500.0), listOf(50.0, 100.0, 150.0).random(random), random.nextDouble(-4.0, 4.0))
        })
        val times = List(5) {
            val (plan, time) = measureTimedValue {
                plan(
                    stop(0.0), stop(500.0), chargers = chargers, routes = routes, vehicle = eGolf(),
                    elevations = FakeElevations { 200 + 150 * sin(it.km / 8) }, preferences = Preferences(minChargerKw = 50.0),
                )
            }
            assertEquals(PlanStatus.OK, plan.status)
            assertEquals(3, plan.alternatives.size)
            assertTrue(abs(plan.totals!!.distanceM - 500_000) < 50_000)
            time
        }
        println("500 km, 300 chargers: first run ${times.first()}, then ${times.drop(1)}")
        // The first run also loads the classes, and a build machine has other work. So the limit is for the best of the later ones.
        assertTrue(times.first() < 15.seconds, "$times")
        assertTrue(times.drop(1).min() < 2.seconds, "$times")
    }

    /** As dense as the roads of Germany and the Netherlands: a station every 500 m, two of three only with slow sockets. */
    private val dense = Random(2).let { random ->
        FakeChargers(*Array(3_200) {
            val km = random.nextDouble(1_600.0)
            val side = random.nextDouble(-4.0, 4.0)
            if (it % 3 > 0) charger("AC$it", km, listOf(3.7, 11.0, 22.0).random(random), side, Plug.TYPE2)
            else charger("DC$it", km, listOf(50.0, 150.0, 300.0).random(random), side)
        })
    }

    private suspend fun long(onValid: (Plan) -> Unit = {}): Plan {
        val request = PlanRequest(listOf(stop(0.0), stop(1_600.0)), 90.0, "vw-e-golf-2019")
        return Planner(routes, FakeElevations { 200 + 150 * sin(it.km / 8) }, FakeWeather(), dense).planned(request, eGolf(), onValid = { onValid(it.plan) }).plan
    }

    @Test
    fun `1600 km with 3200 chargers plans in under 10 seconds, without slow sockets`() {
        val (plan, time) = measureTimedValue { runBlocking { long() } }

        println("1600 km, 3200 chargers: $time, ${plan.totals}")
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertEquals(emptyList(), plan.stops.filter { it.charger?.plug == VehiclePlug.TYPE2 })
        assertTrue(time < 10.seconds, "$time")
    }

    @Test
    fun `a long plan survives chargers on the wrong side of the motorway`() {
        // One charger in 12 is 25 km further than it looks, both ways. A plan has 15 to 20 stops, so most first plans meet one.
        val plans = List(10) { seed ->
            val random = Random(seed)
            val chargers = Array(1_500) { charger("C$it", random.nextDouble(1_600.0), listOf(50.0, 150.0, 300.0).random(random), random.nextDouble(-0.2, 0.2)) }
            val far = chargers.filter { random.nextInt(12) == 0 }.map { it.position }.toSet()
            val roads = FakeRoutes { _, a, b -> abs(a.km - b.km) + 25 * listOf(a, b).count { it in far } }
            plan(stop(0.0), stop(1_600.0), chargers = FakeChargers(*chargers), routes = roads, vehicle = eGolf()).also { assertTrue(roads.calls.size <= 9) }
        }

        assertEquals(List(10) { PlanStatus.OK }, plans.map { it.status }, plans.mapNotNull { it.reason }.joinToString())
        assertTrue(plans.count { it.alternatives.isNotEmpty() } >= 8, "${plans.map { it.alternatives.size }}")
        for (plan in plans) for (other in plan.alternatives) assertTrue(other.totals.totalMinutes > plan.totals!!.totalMinutes - 1.1)
    }

    @Test
    fun `a plan that is stopped stops at once and leaves the best plan so far`() {
        var best: Plan? = null
        val time = measureTime {
            runBlocking(Dispatchers.Default) {
                val planning = launch { long { if (best == null) best = it.also { this@launch.cancel() } } }
                planning.join()
                assertTrue(planning.isCancelled)
            }
        }
        assertEquals(PlanStatus.OK, best!!.status)
        assertTrue(time < 5.seconds, "$time")

        // In the middle of the search, before there is any plan.
        val stopped = measureTime {
            runBlocking(Dispatchers.Default) { assertNull(withTimeoutOrNull(100.milliseconds) { long() }) }
        }
        assertTrue(stopped < 1.seconds, "$stopped")
    }
}
