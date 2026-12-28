package yabrp.server.planner

import yabrp.shared.plan.ChargePoint
import yabrp.shared.plan.VehiclePlug
import kotlin.test.Test
import kotlin.test.assertEquals

class ChargingTest {
    @Test
    fun `a flat curve takes energy divided by power`() {
        val at40 = Charging(testCar, VehiclePlug.CCS2, 40.0)
        assertEquals(1440.0, at40.seconds(20.0, 60.0), 1e-9)
        assertEquals(18.0, at40.seconds(20.25, 20.75), 1e-9)
        assertEquals(2880.0, Charging(testCar, VehiclePlug.CCS2, 20.0).seconds(20.0, 60.0), 1e-9)
    }

    @Test
    fun `charging losses and battery health count`() {
        val car = testCar.copy(chargeEfficiency = 0.8, healthPercent = 90.0)
        assertEquals(1440.0 * 0.9 / 0.8, Charging(car, VehiclePlug.CCS2, 40.0).seconds(20.0, 60.0), 1e-9)
    }

    @Test
    fun `a rising curve is summed in steps of 1 percent`() {
        val car = testCar.copy(chargeCurve = listOf(ChargePoint(0.0, 10.0), ChargePoint(100.0, 110.0)))
        // 400 Wh at 10.5 kW, then 400 Wh at 11.5 kW.
        assertEquals(1440 / 10.5 + 1440 / 11.5, Charging(car, VehiclePlug.CCS2, 500.0).seconds(0.0, 2.0), 1e-9)
    }

    @Test
    fun `the default curve is flat to the knee, 60 percent after 5 points, 5 percent when full`() {
        val curve = eGolf().curve()
        assertEquals(listOf(40.0, 40.0, 24.0, 13.0, 2.0), listOf(0.0, 75.0, 80.0, 90.0, 100.0).map { curve.kwAt(it) })
    }

    @Test
    fun `AC is limited by the car and ignores the DC curve`() {
        // 3.2 kWh at 7.2 kW.
        assertEquals(3.2 / 7.2 * 3600 / 0.92, Charging(eGolf(), VehiclePlug.TYPE2, 22.0).seconds(90.0, 100.0), 1e-9)
    }

    @Test
    fun `nothing to charge takes no time`() {
        assertEquals(0.0, Charging(testCar, VehiclePlug.CCS2, 40.0).seconds(60.0, 50.0))
    }
}
