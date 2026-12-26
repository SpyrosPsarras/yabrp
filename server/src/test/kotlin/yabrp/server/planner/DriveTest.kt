package yabrp.server.planner

import kotlinx.coroutines.runBlocking
import yabrp.shared.plan.AuxPoint
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.Preferences
import java.time.Instant
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a plan gives to the live correction, and how a trip goes on after a replan. */
class DriveTest {
    private val hills = FakeElevations { 300 + 250 * sin(it.km / 6) }
    private val calm = Weather(20.0, 0.0, 0.0, 0.0)

    private fun planned(
        startKm: Double, endKm: Double, vararg chargers: Charger, start: Double = 90.0, replan: Replan? = null,
        routes: RouteSource = FakeRoutes(), elevations: ElevationSource = hills, weather: Weather = calm, preferences: Preferences = Preferences(),
        vehicle: yabrp.shared.plan.VehicleProfile = testCar,
    ) = runBlocking {
        Planner(routes, elevations, FakeWeather(weather), FakeChargers(*chargers))
            .planned(PlanRequest(listOf(stop(startKm, "Start"), stop(endKm, "End")), start, "car", preferences = preferences), vehicle, replan)
    }

    private fun EnergyProfile.total(from: Int = 0, to: Int = distanceM.size) =
        (from until to).sumOf { airWh[it] + rollWh[it] + hillWh[it] + heatWh[it] }

    @Test
    fun `the parts add up to the energy of the model, and air and rolling are what grows with a worse car`() {
        val car = testCar.copy(driveEfficiency = 0.8, regenEfficiency = 0.5, regenMaxKw = 30.0, auxTable = listOf(AuxPoint(20.0, 1.0)))
        val worse = car.copy(referenceWhPerKm = 0.1 * (REFERENCE_WH_PER_KM - 1000 / 110.0) + REFERENCE_WH_PER_KM)
        for (climb in listOf(0.0, 80.0, -20.0, -60.0, -200.0)) {
            val part = Consumption(car).segment(1000.0, 3600 / 110.0, climb, 0.0, calm)
            assertEquals(Consumption(car).segmentWh(1000.0, 3600 / 110.0, climb, 0.0, calm), part.wh(Correction.NONE), 1e-9)
            assertEquals(Consumption(worse).segmentWh(1000.0, 3600 / 110.0, climb, 0.0, calm), part.wh(Correction(driving = 1.1)), 1e-6, "climb $climb")
        }
    }

    @Test
    fun `the profile tells the same battery as the plan`() {
        val plan = planned(0.0, 260.0, charger("A", 100.0, 100.0), charger("B", 130.0, 100.0)).plan
        val profile = plan.profile!!
        assertEquals(PlanStatus.OK, plan.status)
        assertEquals(profile.distanceM.size + 1, profile.heightM.size)
        assertEquals(300, profile.heightM.first())
        var piece = 0
        var battery = plan.stops.first().departurePercent!!
        for (stop in plan.stops.drop(1)) {
            val from = piece
            var metres = 0
            while (piece < profile.distanceM.size && metres < stop.distanceM - 5) metres += profile.distanceM[piece++]
            assertEquals(stop.distanceM, metres.toDouble(), 5.0, "a piece ends at each stop")
            assertEquals(stop.arrivalPercent!!, battery - profile.total(from, piece) / profile.batteryWh * 100, 0.05)
            battery = stop.departurePercent ?: 0.0
        }
        assertEquals(profile.distanceM.size, piece)
        assertTrue(profile.distanceM.max() <= 600, "${profile.distanceM.max()}")
        assertEquals(listOf(null, 10.0, 10.0), plan.stops.map { it.minimumPercent })
    }

    @Test
    fun `a plan without a checked road has no profile`() {
        assertNull(planned(0.0, 400.0).plan.profile)
    }

    @Test
    fun `the plan uses the correction and keeps it out of the profile`() {
        val flat = FakeElevations()
        val normal = planned(0.0, 100.0, elevations = flat).plan
        val corrected = planned(0.0, 100.0, elevations = flat, replan = Replan(Correction(driving = 1.2, speed = 1.0, trust = 0.8), null)).plan
        // 100 km are 50%, so 60% with the correction.
        assertEquals(40.0, normal.stops.last().arrivalPercent!!, 0.01)
        assertEquals(30.0, corrected.stops.last().arrivalPercent!!, 0.01)
        assertEquals(1.2, corrected.correction.driving)
        assertEquals(normal.profile, corrected.profile)
    }

    @Test
    fun `a replan on the same road asks for no height again`() {
        val first = planned(0.0, 260.0, charger("A", 100.0, 100.0), charger("B", 130.0, 100.0))
        val again = FakeElevations { error("asked again") }
        val rest = planned(50.0, 260.0, charger("A", 100.0, 100.0), charger("B", 130.0, 100.0), start = 60.0, elevations = again, replan = Replan(Correction.NONE, first.drive))
        assertEquals(PlanStatus.OK, rest.plan.status, rest.plan.reason)
        assertEquals(210_000.0, rest.plan.totals!!.distanceM, 1.0)
    }

    @Test
    fun `a replan with a low battery still finds the near charger, and says that it is below the minimum`() {
        fun low(start: Double, replan: Replan?) =
            planned(0.0, 100.0, charger("Near", 10.0, 100.0), charger("Far", 14.0, 100.0), start = start, elevations = FakeElevations(), replan = replan).plan
        assertEquals(PlanStatus.INVALID, low(12.0, null).status)
        for (start in listOf(12.0, 9.0)) {
            val plan = low(start, Replan(Correction.NONE, null))
            assertEquals(PlanStatus.OK, plan.status, plan.reason)
            assertEquals(start - 5, plan.stops[1].arrivalPercent!!, 0.01)
            assertContains(assertNotNull(plan.note), "below your 10%")
        }
        assertNull(low(80.0, Replan(Correction.NONE, null)).note)
        assertEquals(PlanStatus.NOTFOUND, low(2.0, Replan(Correction.NONE, null)).status)
    }

    @Test
    fun `new weather changes the last 20 km and the road ahead`() = runBlocking {
        val first = planned(0.0, 100.0, elevations = FakeElevations())
        val old = first.plan.profile!!
        val weather = FakeWeather(calm.copy(windMs = 10.0))
        val now = Instant.parse("2026-12-26T12:00:00Z")
        val new = first.drive!!.refresh(weather, old, 50_000.0, now)

        assertEquals(old.distanceM, new.distanceM)
        val (points, times) = weather.calls.single()
        assertEquals(20, points.size)
        assertTrue(abs(points.first().km - 50) < 0.6)
        assertEquals(now, times.first())
        assertEquals(50 / 110.0 * 3600, java.time.Duration.between(now, times.last()).seconds.toDouble(), 30.0)
        // The pieces are 600 m here.
        assertEquals(old.total(0, 50), new.total(0, 50))
        assertTrue(new.total(52) > old.total(52) * 1.3)
        assertEquals(old.rollWh, new.rollWh)
    }
}
