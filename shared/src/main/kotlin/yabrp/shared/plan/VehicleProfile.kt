package yabrp.shared.plan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import yabrp.shared.car.CarFacts
import yabrp.shared.car.CarValues

/** What the planner knows about a car. Design 8.2 and 8.3. */
@Serializable
data class VehicleProfile(
    val id: String,
    val name: String,
    val grossKwh: Double,
    val usableKwh: Double,
    val healthPercent: Double = 100.0,
    val massKg: Double,
    val plugs: Set<VehiclePlug>,
    val acKw: Double,
    val dcKw: Double,
    /** At a steady 110 km/h, flat, 20 °C, no wind. */
    val referenceWhPerKm: Double,
    /** Part of the driving force at 110 km/h that is air drag. The rest is rolling. */
    val airShare: Double,
    val driveEfficiency: Double,
    val regenEfficiency: Double,
    val regenMaxKw: Double,
    /** Rolling resistance in rain, compared with a dry road. */
    val rainRollingFactor: Double,
    /** Heating or cooling power, sorted by temperature. */
    val auxTable: List<AuxPoint>,
    /** The default curve is flat up to here. */
    val chargeKneePercent: Double = 60.0,
    /** Replaces the default curve, sorted by battery %. */
    val chargeCurve: List<ChargePoint>? = null,
    val chargeEfficiency: Double,
    /** Where each number comes from, by field name. */
    val origins: Map<String, ValueOrigin> = emptyMap(),
    /** The dataset with its licence. Null for a profile made by hand. */
    val source: String? = null,
)

val VehicleProfile.facts get() = CarFacts(referenceWhPerKm, usableKwh * healthPercent / 100, grossKwh)

/** This car with the user's own numbers. */
fun VehicleProfile.with(values: CarValues) = copy(
    referenceWhPerKm = values.referenceWhPerKm ?: referenceWhPerKm,
    usableKwh = values.usableKwh ?: usableKwh,
    healthPercent = if (values.usableKwh != null) 100.0 else healthPercent,
    dcKw = dcKw * (values.chargeFactor ?: 1.0),
    chargeCurve = chargeCurve?.map { it.copy(kw = it.kw * (values.chargeFactor ?: 1.0)) },
)

@Serializable
enum class VehiclePlug { TYPE2, CCS2, CHADEMO }

@Serializable
data class AuxPoint(val temperatureC: Double, val kw: Double)

@Serializable
data class ChargePoint(val percent: Double, val kw: Double)

@Serializable
enum class ValueOrigin {
    @SerialName("specification") SPECIFICATION,
    /** What the dataset says. Nobody of yabrp has checked it. */
    @SerialName("open-ev-data") OPEN_EV_DATA,
    /** The open data of the Dutch vehicle register. */
    @SerialName("rdw") RDW,
    @SerialName("estimate") ESTIMATE,
    /** The user typed it for an own car. */
    @SerialName("own") OWN,
}
