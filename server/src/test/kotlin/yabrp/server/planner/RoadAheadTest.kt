package yabrp.server.planner

import kotlinx.coroutines.test.runTest
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.Correction
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.Stop
import yabrp.shared.plan.Turn
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A replan for a car that does not wait. */
class RoadAheadTest {
    private val asked = mutableListOf<Pair<List<LatLon>, RouteOptions>>()

    /** A road north with a bend point every 5 km and a turn at each of them. */
    private val roads = object : RouteSource {
        override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
            asked += waypoints to options
            val legs = waypoints.zipWithNext { a, b ->
                val cuts = listOf(a.km) + (1..60).map { it * 5.0 }.filter { it > a.km + 0.01 && it < b.km - 0.01 } + b.km
                val steps = cuts.zipWithNext { from, to ->
                    val points = listOf(at(from), at((from + to) / 2, eastKm = 0.4), at(to))
                    val metres = points.zipWithNext(::distanceM).sum()
                    RouteStep(metres, metres / KMH_110, points, turn = Turn(0.0, "Turn at %.1f".format(from), "turn").takeIf { from != a.km }, pace = Pace(doubleArrayOf(metres), doubleArrayOf(metres / KMH_110)))
                }
                val seconds = steps.sumOf { it.staticDurationS }
                RouteLeg(steps.sumOf { it.distanceM }, seconds, seconds, steps)
            }
            return Route(legs.flatMap { it.steps }.flatMap { it.points }, legs)
        }
    }
    private val chargers = FakeChargers(charger("A", 60.0, 100.0), charger("B", 95.0, 100.0))

    private suspend fun planned(from: Stop, start: Double, replan: Replan? = null) =
        Planner(roads, FakeElevations(), FakeWeather(), chargers).planned(PlanRequest(listOf(from, stop(200.0, "End")), start, "car", preferences = Preferences()), testCar, replan)

    @Test
    fun `the new plan starts under the car and leaves the old road only ahead of it`() = runTest {
        val first = planned(stop(0.0), 90.0)
        val along = 22_000.0
        asked.clear()
        val here = at(21.7, eastKm = 0.3).let { Stop(it.lat, it.lon, "Your position") }
        val rest = planned(here, 70.0, Replan(Correction.NONE, first.drive, along, aheadM = 6_000.0)).plan
        assertEquals(PlanStatus.OK, rest.status, rest.reason)

        // The source plans from 6 km ahead, in the driving direction.
        assertTrue(asked.all { (waypoints, options) -> abs(waypoints.first().km - 27.5) < 0.6 && options.headingDeg != null && abs(options.headingDeg!!) < 30 }, "$asked")
        val oldLine = decodePolyline(first.plan.polyline)
        val newLine = decodePolyline(rest.polyline)
        assertTrue(distanceM(newLine.first(), LatLon(here.lat, here.lon)) < 700)
        // No gap in the line, and the kept part is the old road with its bends.
        assertTrue(newLine.zipWithNext(::distanceM).max() < 2_800)
        assertTrue(newLine.any { point -> oldLine.any { distanceM(it, point) < 3 } })
        // The turn at km 25 is on the kept road, the next ones on the new one.
        assertEquals(listOf("Turn at 25.0", "Turn at 30.0"), rest.turns.map { it.text }.take(2))
        assertTrue(rest.turns.zipWithNext().all { (a, b) -> a.lineM <= b.lineM } && rest.turns[0].lineM in 2_000.0..4_000.0, "${rest.turns.take(3)}")
        assertEquals(rest.totals!!.distanceM, rest.profile!!.distanceM.sum().toDouble(), 5.0)
        assertEquals(70.0, rest.battery.first().percent)
    }

    @Test
    fun `just before a stop there is no road to keep`() = runTest {
        val first = planned(stop(0.0), 60.0)
        val stop = first.plan.stops[1]
        asked.clear()
        planned(stop(stop.distanceM / 1000 - 1), 30.0, Replan(Correction.NONE, first.drive, stop.distanceM - 200, aheadM = 2_000.0))
        assertTrue(asked.isNotEmpty())
        assertNull(asked.first().second.headingDeg)
    }

    @Test
    fun `a plan made this way can be planned again`() = runTest {
        val first = planned(stop(0.0), 90.0)
        val second = planned(stop(21.0), 70.0, Replan(Correction.NONE, first.drive, 21_500.0, aheadM = 3_000.0))
        val third = planned(stop(41.0), 60.0, Replan(Correction.NONE, second.drive, 20_000.0, aheadM = 3_000.0)).plan
        assertEquals(PlanStatus.OK, third.status, third.reason)
        assertTrue(abs(decodePolyline(third.polyline).first().km - 41) < 1.2)
    }
}
