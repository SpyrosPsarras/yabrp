package yabrp.server.planner

import kotlinx.serialization.json.Json
import yabrp.shared.plan.AuxPoint
import yabrp.shared.plan.ChargePoint
import yabrp.shared.plan.VehiclePlug
import yabrp.shared.plan.VehicleProfile

const val KMH_110 = 110 / 3.6
const val REFERENCE_WH_PER_KM = 200.0

/**
 * A car with round numbers. At 110 km/h, 1 km costs 200 Wh and that is 0.5%. A climb of 1 m costs 4 Wh, so 100 m is 1%.
 * It loses nothing in the motor. At 40 kW, charging 1% takes 36 seconds.
 */
val testCar = VehicleProfile(
    id = "test-car",
    name = "Test car",
    grossKwh = 42.0,
    usableKwh = 40.0,
    massKg = 4 * 3600 / 9.81,
    plugs = setOf(VehiclePlug.TYPE2, VehiclePlug.CCS2),
    acKw = 10.0,
    dcKw = 1000.0,
    referenceWhPerKm = REFERENCE_WH_PER_KM,
    airShare = 0.6,
    driveEfficiency = 1.0,
    regenEfficiency = 1.0,
    regenMaxKw = 1000.0,
    rainRollingFactor = 1.1,
    auxTable = listOf(AuxPoint(20.0, 0.0)),
    chargeCurve = listOf(ChargePoint(0.0, 1000.0), ChargePoint(100.0, 1000.0)),
    chargeEfficiency = 1.0,
)

fun eGolf(): VehicleProfile {
    val file = checkNotNull(VehicleProfile::class.java.classLoader.getResource("vehicles/vw-e-golf-2019.json"))
    return Json.decodeFromString(VehicleProfile.serializer(), file.readText())
}
