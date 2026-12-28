package yabrp.shared.car

import yabrp.shared.plan.ChargePoint
import yabrp.shared.plan.VehiclePlug
import yabrp.shared.plan.VehicleProfile
import yabrp.shared.plan.with
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChargeLearningTest {
    private fun CarSettings.after(vararg seen: Double) = seen.fold(this) { now, it -> now.learnCharge(it, 1_000) }

    @Test
    fun `one fast charge changes nothing, two make it a little faster`() {
        val one = CarSettings().after(1.04)
        assertNull(one.values().chargeFactor)
        assertEquals(1, one.charge!!.charges)
        val two = one.after(1.04)
        val factor = two.values().chargeFactor!!
        assertTrue(factor > 1.0 && factor <= 1.02, "$factor")
    }

    @Test
    fun `a fast charge after a slow one does not make it faster than before`() {
        val slow = CarSettings().after(0.8)
        assertEquals(slow.charge!!.factor, slow.after(1.3).charge!!.factor)
    }

    @Test
    fun `slower moves at most 5 percent a charge, and it stays within its limits`() {
        val once = CarSettings().after(0.3)
        assertEquals(0.95, once.values().chargeFactor!!, 1e-9)
        assertEquals(0.5, CarSettings().after(*DoubleArray(40) { 0.3 }).values().chargeFactor!!, 1e-9)
        assertEquals(1.1, CarSettings().after(*DoubleArray(40) { 1.5 }).values().chargeFactor!!, 1e-9)
    }

    @Test
    fun `reset forgets it, and the server refuses an impossible number`() {
        val learned = CarSettings().after(0.8, 0.8)
        assertNotNull(learned.values().chargeFactor)
        assertNull(learned.forgetCharge(2_000).values().chargeFactor)
        val car = CarFacts(190.0, 32.0, 35.8)
        assertNull(car.problem(CarValues(chargeFactor = 0.9)))
        assertNotNull(car.problem(CarValues(chargeFactor = 1.5)))
    }

    @Test
    fun `the factor scales the power of the curve and nothing else`() {
        val car = VehicleProfile(
            "car", "Car", 35.8, 32.0, massKg = 1600.0, plugs = setOf(VehiclePlug.CCS2), acKw = 7.2, dcKw = 40.0, referenceWhPerKm = 190.0, airShare = 0.6,
            driveEfficiency = 0.9, regenEfficiency = 0.7, regenMaxKw = 40.0, rainRollingFactor = 1.1, auxTable = emptyList(),
            chargeCurve = listOf(ChargePoint(50.0, 40.0), ChargePoint(100.0, 4.0)), chargeEfficiency = 0.92,
        )
        val slower = car.with(CarValues(chargeFactor = 0.9))
        assertEquals(36.0, slower.dcKw, 1e-9)
        assertEquals(listOf(36.0, 3.6), slower.chargeCurve!!.map { it.kw }.map { Math.round(it * 10) / 10.0 })
        assertEquals(7.2, slower.acKw)
        assertEquals(car, car.with(CarValues()))
    }
}
