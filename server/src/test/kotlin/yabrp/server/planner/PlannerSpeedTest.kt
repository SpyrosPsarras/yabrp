package yabrp.server.planner

import yabrp.shared.geo.distanceM
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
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
        assertTrue(times.first() < 2.seconds, "$times")
    }
}
