package yabrp.server.planner

import yabrp.shared.plan.Correction
import yabrp.shared.plan.Preferences
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The energy counts with the speed limit of each piece of road, the arrival with the time of the route source. */
class PaceTest {
    private val calm = Weather(20.0, 0.0, 0.0, 0.0)

    /** 10 km at 50, then 30 km at [fast] km/h, in one step. The source needs 10% more time than the limits allow. */
    private fun route(fast: Double = 110.0): Route {
        val pace = Pace(doubleArrayOf(10_000.0, 40_000.0), doubleArrayOf(10_000 / (50 / 3.6), 10_000 / (50 / 3.6) + 30_000 / (fast / 3.6)))
        val time = pace.seconds.last() * 1.1
        return Route(listOf(at(0.0), at(40.0)), listOf(RouteLeg(40_000.0, time, time, listOf(RouteStep(40_000.0, time, listOf(at(0.0), at(40.0)), pace = pace)))))
    }

    private fun Track.kmh(km: Double) = along.indexOfFirst { it >= km * 1000 }.let { (along[it + 1] - along[it]) / (moving[it + 1] - moving[it]) * 3.6 }
    private fun Track.wh() = road(Consumption(testCar), Heights(DoubleArray(points.size), BooleanArray(points.size - 1)), Correction.NONE) { calm }.used.last()

    @Test
    fun `each piece has its own speed, and the arrival takes longer`() {
        val track = cut(route(), Preferences())
        assertEquals(50.0, track.kmh(5.0), 0.01)
        assertEquals(110.0, track.kmh(30.0), 0.01)
        assertEquals(track.moving.last() * 1.1, track.seconds.last(), 0.01)
    }

    @Test
    fun `the energy is that of the limits, more than of one average speed`() {
        val pieces = cut(route(), Preferences()).wh()
        val average = route().let { r -> r.copy(legs = r.legs.map { leg -> leg.copy(steps = leg.steps.map { it.copy(pace = null) }) }) }
        assertEquals(10 * 200 * (0.4 + 0.6 * (50.0 / 110) * (50.0 / 110)) + 30 * 200.0, pieces, 1.0)
        assertTrue(pieces > cut(average, Preferences()).wh() * 1.1)
    }

    @Test
    fun `without a limit it is 130, unless the driver has an own maximum`() {
        assertEquals(130.0, cut(route(140.0), Preferences()).kmh(30.0), 0.01)
        assertEquals(140.0, cut(route(140.0), Preferences(maxSpeedKmh = 150.0)).kmh(30.0), 0.01)
        assertEquals(100.0, cut(route(140.0), Preferences(maxSpeedKmh = 100.0)).kmh(30.0), 0.01)
        val slow = cut(route(140.0), Preferences(maxSpeedKmh = 100.0))
        assertEquals(50.0, slow.kmh(5.0), 0.01)
        assertTrue(slow.seconds.last() > cut(route(140.0), Preferences()).seconds.last())
    }

    @Test
    fun `the setting is a share of the limit`() {
        assertEquals(99.0, cut(route(), Preferences(speedPercent = 90.0)).kmh(30.0), 0.01)
        assertEquals(143.0, cut(route(140.0), Preferences(speedPercent = 110.0)).kmh(30.0), 0.01)
    }

    @Test
    fun `the known road of a replan keeps both times`() {
        for (preferences in listOf(Preferences(), Preferences(speedPercent = 80.0), Preferences(maxSpeedKmh = 90.0))) {
            val track = cut(route(), preferences)
            val again = cut(track.rest(listOf(at(0.0), at(40.0)), 0.0, preferences), preferences)
            assertTrue(abs(again.moving.last() - track.moving.last()) < 1 && abs(again.seconds.last() - track.seconds.last()) < 1, "$preferences")
        }
    }
}
