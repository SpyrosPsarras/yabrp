package yabrp.server.planner

import yabrp.shared.api.ShownAverage
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.with
import yabrp.shared.car.CarValues
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShownTest {
    private val car = eGolf()

    @Test
    fun `155 in summer without a speed is a normal car, and no reason to change the 190`() {
        val reply = shown(ShownAverage(155.0), car)
        // ev-database estimates 149 for a mixed drive in mild weather.
        assertEquals(149.0, reply.profileWhPerKm, 6.0)
        assertTrue(reply.referenceWhPerKm in 190.0..206.0 && reply.doubtWhPerKm > 20, "$reply")
        assertFalse(reply.differs)
        assertContains(reply.text, "19 kWh/100 km")
        assertContains(reply.text, "speed")
    }

    @Test
    fun `at a steady 110 on a mild day the average is the reference itself`() {
        for (reference in listOf(170.0, 190.0, 230.0)) {
            val at110 = shown(ShownAverage(reference, 500.0, 110.0, 20.0), car)
            assertEquals(reference, at110.referenceWhPerKm, 0.5)
        }
    }

    @Test
    fun `with speed, distance and temperature it is surer and can say that the car differs`() {
        val reply = shown(ShownAverage(190.0, 800.0, 70.0, 15.0), car)
        assertTrue(reply.differs && reply.referenceWhPerKm > 225 && reply.doubtWhPerKm < 35, "$reply")
        assertTrue(reply.adviceWhPerKm > 200 && reply.adviceWhPerKm < reply.referenceWhPerKm - 5, "$reply")
        assertTrue(shown(ShownAverage(190.0, 60.0, 70.0, 15.0), car).doubtWhPerKm > reply.doubtWhPerKm)
    }

    @Test
    fun `a slow average is unsure, so it never makes an absurd number`() {
        assertFalse(shown(ShownAverage(155.0, 3000.0, 60.0, 18.0), car).differs)
        assertTrue(shown(ShownAverage(155.0, 3000.0, 45.0, 18.0), car).adviceWhPerKm < 215)
    }

    @Test
    fun `cold and slow explain a high average`() {
        val winter = shown(ShownAverage(200.0, 300.0, 40.0, -10.0), car)
        val summer = shown(ShownAverage(200.0, 300.0, 40.0, 20.0), car)
        assertTrue(winter.referenceWhPerKm < summer.referenceWhPerKm - 50, "$winter $summer")
    }

    @Test
    fun `the answer stays inside the limits of the car`() {
        assertTrue(shown(ShownAverage(80.0, 500.0, 90.0, 20.0), car).referenceWhPerKm >= 190 * 0.6)
        assertTrue(shown(ShownAverage(400.0, 500.0, 60.0, 20.0), car).referenceWhPerKm <= 190 * 1.7)
    }

    @Test
    fun `a plan uses the user's numbers, and tells them`() {
        val flat = FakeElevations()
        fun arrive(values: CarValues) = plan(stop(0.0), stop(60.0, "End"), elevations = flat, vehicle = car.with(values), preferences = Preferences())
        val usual = arrive(CarValues())
        assertEquals(190.0, usual.referenceWhPerKm)
        val used = 90 - usual.stops.last().arrivalPercent!!
        val thirsty = arrive(CarValues(referenceWhPerKm = 228.0))
        assertEquals(228.0, thirsty.referenceWhPerKm)
        assertEquals(used * 1.2, 90 - thirsty.stops.last().arrivalPercent!!, 0.3)
        val small = arrive(CarValues(usableKwh = 28.0))
        assertEquals(28_000.0, small.profile!!.batteryWh)
        assertEquals(used * 32 / 28, 90 - small.stops.last().arrivalPercent!!, 0.01)
        assertTrue(abs(small.profile!!.airWh.sum() - usual.profile!!.airWh.sum()) < 2)
    }
}
