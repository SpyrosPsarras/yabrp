package yabrp.server.planner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import yabrp.shared.plan.AuxPoint
import yabrp.shared.plan.VehicleProfile
import kotlin.test.Test
import kotlin.test.assertEquals

class ConsumptionTest {
    private val calm = Weather(temperatureC = 20.0, windMs = 0.0, windFromDeg = 0.0, rainMmPerHour = 0.0)

    /** One km north. */
    private fun VehicleProfile.km(kmh: Double = 110.0, climbM: Double = 0.0, weather: Weather = calm) =
        Consumption(this).segmentWh(1000.0, 3600 / kmh, climbM, headingDeg = 0.0, weather)

    @Test
    fun `the reference point gives exactly the reference consumption`() {
        assertEquals(190.0, eGolf().km(), 1e-9)
        assertEquals(200.0, testCar.km(), 1e-9)
        assertEquals(200.0, testCar.copy(auxTable = listOf(AuxPoint(20.0, 2.0)), driveEfficiency = 0.8).km(), 1e-9)
    }

    @Test
    fun `air drag grows with the square of the speed`() {
        assertEquals(200 * (0.4 + 0.6 / 4), testCar.km(kmh = 55.0), 1e-9)
    }

    @Test
    fun `head wind costs and tail wind helps`() {
        val north = calm.copy(windMs = KMH_110, windFromDeg = 0.0)
        assertEquals(200 * (0.4 + 0.6 * 4), testCar.km(weather = north), 1e-9)
        assertEquals(200 * 0.4, testCar.km(weather = north.copy(windFromDeg = 180.0)), 1e-9)
        assertEquals(200.0, testCar.km(weather = north.copy(windFromDeg = 90.0)), 1e-9)
    }

    @Test
    fun `cold air is thicker`() {
        assertEquals(200 * (0.4 + 0.6 * 293.15 / 263.15), testCar.km(weather = calm.copy(temperatureC = -10.0)), 1e-9)
    }

    @Test
    fun `rain adds rolling resistance`() {
        assertEquals(200 * (0.4 * 1.1 + 0.6), testCar.km(weather = calm.copy(rainMmPerHour = 2.0)), 1e-9)
    }

    @Test
    fun `a climb costs its height and the descent gives it back`() {
        assertEquals(200.0 + 400, testCar.km(climbM = 100.0), 1e-9)
        assertEquals(200.0 - 400, testCar.km(climbM = -100.0), 1e-9)
    }

    @Test
    fun `the motor loses energy both ways`() {
        val car = testCar.copy(driveEfficiency = 0.8, regenEfficiency = 0.5)
        // The force at the wheels is 160 Wh per km, because the reference is measured at the battery.
        assertEquals((160.0 + 400) / 0.8, car.km(climbM = 100.0), 1e-9)
        assertEquals((160.0 - 400) * 0.5, car.km(climbM = -100.0), 1e-9)
    }

    @Test
    fun `regeneration never beats its maximum power`() {
        val car = testCar.copy(regenMaxKw = 11.0)
        assertEquals(-11_000.0 / 110, car.km(climbM = -100.0), 1e-9)
    }

    @Test
    fun `heating runs by the clock, between the points of the table`() {
        val car = testCar.copy(auxTable = listOf(AuxPoint(0.0, 3.0), AuxPoint(20.0, 1.0)))
        fun ferryHour(temperature: Double) =
            Consumption(car).segmentWh(20_000.0, 3600.0, 50.0, 0.0, calm.copy(temperatureC = temperature), ferry = true)
        assertEquals(3000.0, ferryHour(-15.0), 1e-9)
        assertEquals(2000.0, ferryHour(10.0), 1e-9)
        assertEquals(1000.0, ferryHour(35.0), 1e-9)
    }

    @Test
    fun `the e-Golf file marks every number as specification or estimate`() {
        val text = checkNotNull(javaClass.classLoader.getResource("vehicles/vw-e-golf-2019.json")).readText()
        val fields = Json.parseToJsonElement(text).jsonObject.keys - setOf("id", "name", "origins")
        assertEquals(fields, eGolf().origins.keys)
    }
}
