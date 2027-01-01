package yabrp.server.planner

import kotlinx.coroutines.runBlocking
import yabrp.shared.plan.Correction
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Stop
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/** Arrive by: the plan says when to leave. 1 km takes 33 seconds, 1% at 40 kW takes 36 seconds. */
class ArriveByTest {
    private val now = Instant.parse("2026-06-01T06:00:00Z")
    private val start = stop(0.0, "Start")
    private val end = stop(240.0, "End")
    private val b = charger("B", km = 150.0, kw = 40.0)

    private fun plan(vararg stops: Stop, by: Instant, weather: WeatherSource = FakeWeather(), routes: RouteSource = FakeRoutes(), chargers: ChargerSource = FakeChargers(b)): Plan = runBlocking {
        Planner(routes, FakeElevations(), weather, chargers) { now }
            .plan(PlanRequest(stops.toList(), 90.0, testCar.id, preferences = testLimits, arriveBy = by.toKotlinInstant()), testCar)
    }

    private val Plan.leave get() = leaveAt!!.toJavaInstant()
    private val Plan.arrival get() = leave.plusMillis((totals!!.totalMinutes * 60_000).toLong())

    @Test
    fun `it arrives by the time, with charging and a stay, and says when to leave`() {
        val by = Instant.parse("2026-06-01T18:00:00Z")
        val plan = plan(start, stop(100.0, "Lunch").copy(stayMinutes = 45.0), end, by = by)
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertEquals(listOf("Start", "Lunch", "B", "End"), plan.names)
        assertTrue(plan.arrival <= by && plan.arrival > by.minusSeconds(120), "arrives ${plan.arrival}")
        assertNull(plan.lateMinutes)
        assertEquals(by.toKotlinInstant(), plan.arriveBy)
    }

    @Test
    fun `the forecast is that of the real hours`() {
        val weather = FakeWeather()
        val by = Instant.parse("2026-06-01T18:00:00Z")
        val plan = plan(start, end, by = by, weather = weather)
        // The last plan asked for the weather from the time to leave on.
        assertEquals(plan.leave.epochSecond.toDouble(), weather.calls.last().second.first().epochSecond.toDouble(), 120.0)
    }

    @Test
    fun `a stop with a time to leave counts too, also when it makes the time impossible`() {
        val mill = Instant.parse("2026-06-01T12:00:00Z")
        val stops = arrayOf(start, stop(55.0, "Mill").copy(leaveAt = mill.toKotlinInstant()), stop(100.0, "End"))
        // From the mill the last 45 km take 25 minutes.
        val easy = plan(*stops, by = mill.plusSeconds(45 * 60))
        assertTrue(easy.arrival <= mill.plusSeconds(45 * 60) && easy.arrival > mill.plusSeconds(43 * 60), "arrives ${easy.arrival}")
        val hard = plan(*stops, by = mill.plusSeconds(15 * 60))
        assertEquals(10.0, hard.lateMinutes!!, 1.0)
        // 55 km at 110 km/h are 30 minutes.
        assertTrue(hard.leave.plusSeconds(30 * 60) <= mill, "leaves ${hard.leave}")
    }

    @Test
    fun `nobody leaves early to wait at a stop that has a time`() {
        val mill = Instant.parse("2026-06-01T12:00:00Z")
        for (late in listOf(20L, -60L, -180L)) for (charges in listOf(false, true)) {
            // With the charge the way to the mill is longer than the battery.
            val km = if (charges) 200.0 else 55.0
            val plan = plan(start, stop(km, "Mill").copy(leaveAt = mill.toKotlinInstant()), stop(km + 45, "End"), by = mill.plusSeconds(late * 60))
            assertEquals(PlanStatus.OK, plan.status, plan.reason)
            val wait = plan.stops.single { it.name == "Mill" }.waitMinutes
            assertTrue(wait < 3, "waits $wait minutes at the mill, by $late")
            assertEquals(25.0 - late, plan.lateMinutes!!, 3.0)
        }
    }

    @Test
    fun `too late, it leaves now and says by how much`() {
        val plan = plan(start, stop(100.0, "End"), by = now.plusSeconds(600))
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        assertEquals(now, plan.leave)
        // 100 km take 55 minutes.
        assertEquals(45.0, plan.lateMinutes!!, 1.0)
    }

    @Test
    fun `the rounds ask for no road, height or charger twice`() {
        val once = FakeRoutes()
        plan(start, end, by = Instant.parse("2026-06-01T18:00:00Z"), routes = once)
        val normal = FakeRoutes()
        runBlocking { Planner(normal, FakeElevations(), FakeWeather(), FakeChargers(b)) { now }.plan(PlanRequest(listOf(start, end), 90.0, testCar.id, preferences = testLimits), testCar) }
        assertEquals(normal.calls.size, once.calls.size)
    }

    @Test
    fun `a replan keeps the wish and plans from now, as fast as it can`() = runBlocking {
        val by = Instant.parse("2026-06-01T18:00:00Z")
        val request = PlanRequest(listOf(start, stop(100.0, "End")), 60.0, testCar.id, now.toKotlinInstant(), testLimits, arriveBy = by.toKotlinInstant())
        val plan = Planner(FakeRoutes(), FakeElevations(), FakeWeather(), FakeChargers()) { now }.planned(request, testCar, Replan(Correction.NONE, null)).plan
        assertEquals(by.toKotlinInstant(), plan.arriveBy)
        assertNull(plan.leaveAt)
        assertNull(plan.lateMinutes)
    }

    @Test
    fun `a plan that does not work keeps the wish and says why`() {
        val plan = plan(start, stop(400.0, "Far"), by = Instant.parse("2026-06-01T18:00:00Z"), chargers = FakeChargers())
        assertTrue(plan.status != PlanStatus.OK)
        assertEquals(Instant.parse("2026-06-01T18:00:00Z").toKotlinInstant(), plan.arriveBy)
    }
}
