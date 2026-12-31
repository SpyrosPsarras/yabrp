package yabrp.server.vehicles

import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import yabrp.shared.api.CarKind
import yabrp.shared.api.CarValue
import yabrp.shared.api.VehicleDetails
import yabrp.shared.plan.ValueOrigin
import yabrp.shared.plan.VehiclePlug
import yabrp.shared.plan.VehicleProfile
import kotlin.math.roundToInt

private const val OWN = "vw-e-golf-2019"

/** What tools/cars/build.py made of open-ev-data, or of the documents of the makers. */
@Serializable
private class Dataset(val source: String, val cars: List<Car>)

/** [estimates] are the fields that do not come from the source, [rdw] those from the Dutch vehicle register. */
@Serializable
private class Car(
    val id: String, val name: String, val grossKwh: Double, val usableKwh: Double, val massKg: Double, val plugs: Set<VehiclePlug>, val acKw: Double, val dcKw: Double,
    val referenceWhPerKm: Double, val regenMaxKw: Double, val estimates: Set<String>, val rdw: Set<String> = emptySet(),
    val make: String, val model: String, val version: String, val firstYear: Int, val lastYear: Int, val wltpKm: Double,
)

private fun resource(name: String) = checkNotNull(VehicleProfile::class.java.classLoader.getResource("vehicles/$name")) { "The file vehicles/$name is missing" }.readText()

/** Fields of a profile that hold no number of the car. */
private val noNumber = setOf("id", "name", "origins", "source", "healthPercent", "chargeCurve")

/** Each file with the origin of what it says. */
private val files by lazy {
    listOf("open-ev-data.json" to ValueOrigin.OPEN_EV_DATA, "older-cars.json" to ValueOrigin.SPECIFICATION).map { (name, origin) -> Json.decodeFromString<Dataset>(resource(name)) to origin }
}

/** Where each car of the [catalogue] stands, by its ID: the make comes from the data and not from the name. */
val carKinds: Map<String, CarKind> by lazy { files.flatMap { it.first.cars }.associate { it.id to CarKind(it.make, it.model, it.version, it.firstYear, it.lastYear) } + (OWN to CarKind("Volkswagen", "e-Golf", "", 2019, 2019)) }

/** The range of each car in the WLTP test, by its ID. The consumption comes from it, and plans never use it themselves. The e-Golf has a measured consumption. */
private val ranges: Map<String, CarValue> by lazy {
    files.flatMap { (data, origin) ->
        data.cars.map { car ->
            car.id to CarValue("Range in the official test", "${car.wltpKm.roundToInt()} km", if ("wltpKm" in car.rdw) ValueOrigin.RDW else if ("wltpKm" in car.estimates) ValueOrigin.ESTIMATE else origin)
        }
    }.toMap()
}

/** The cars that come with the server. The e-Golf is made by hand. The others are from open-ev-data, and from before 2023 from the documents of the makers. */
val catalogue: List<VehicleProfile> = Json.decodeFromString<VehicleProfile>(resource("$OWN.json")).let { own ->
    val fields = VehicleProfile.serializer().descriptor.elementNames.toSet() - noNumber
    val known = setOf("grossKwh", "usableKwh", "massKg", "plugs", "acKw", "dcKw")
    listOf(own) + files.flatMap { (data, origin) -> data.cars.map { Triple(it, data.source, origin) } }.map { (car, source, origin) ->
        // The rest is guessed as for the e-Golf. Only the knee is the generic one of design 8.3, because it is about its small battery.
        own.copy(
            id = car.id, name = car.name, grossKwh = car.grossKwh, usableKwh = car.usableKwh, massKg = car.massKg, plugs = car.plugs, acKw = car.acKw, dcKw = car.dcKw,
            referenceWhPerKm = car.referenceWhPerKm, regenMaxKw = car.regenMaxKw, chargeKneePercent = 60.0, source = source + if (car.rdw.isEmpty()) "" else ". ${mapOf("massKg" to "Weight", "wltpKm" to "Range").filterKeys { it in car.rdw }.values.joinToString(" and ")}: RDW, CC0",
            origins = fields.associateWith {
                when (it) {
                    in car.rdw -> ValueOrigin.RDW
                    in known - car.estimates -> origin
                    else -> ValueOrigin.ESTIMATE
                }
            },
        )
    }
}

/** All values in words, each with its origin. */
fun details(car: VehicleProfile): VehicleDetails {
    fun number(value: Double) = ((value * 10).roundToInt() / 10.0).toString().removeSuffix(".0")
    fun row(field: String, name: String, value: String) = CarValue(name, value, car.origins[field] ?: ValueOrigin.ESTIMATE)
    val plugs = car.plugs.sorted().joinToString { mapOf(VehiclePlug.TYPE2 to "Type 2", VehiclePlug.CCS2 to "CCS", VehiclePlug.CHADEMO to "CHAdeMO").getValue(it) }
    return VehicleDetails(
        car.id, car.name, car.source,
        listOfNotNull(
            row("usableKwh", "Usable battery", "${number(car.usableKwh)} kWh"),
            row("grossKwh", "Whole battery", "${number(car.grossKwh)} kWh"),
            row("referenceWhPerKm", "Consumption at 110 km/h", "${number(car.referenceWhPerKm / 10)} kWh/100 km"),
            ranges[car.id],
            row("massKg", "Weight", "${number(car.massKg)} kg"),
            row("plugs", "Plugs", plugs),
            row("dcKw", "Fastest charging", "${number(car.dcKw)} kW"),
            row("chargeKneePercent", "At full charging power up to", "${number(car.chargeKneePercent)}%"),
            row("acKw", "Charging at home", "${number(car.acKw)} kW"),
            row("chargeEfficiency", "Lost while charging", "${number(100 - car.chargeEfficiency * 100)}%"),
            row("airShare", "Air drag at 110 km/h", "${number(car.airShare * 100)}% of the force"),
            row("driveEfficiency", "Lost in the motor", "${number(100 - car.driveEfficiency * 100)}%"),
            row("regenEfficiency", "Comes back when it brakes", "${number(car.regenEfficiency * 100)}%, up to ${number(car.regenMaxKw)} kW"),
            row("rainRollingFactor", "Rolling in the rain", "${number(car.rainRollingFactor * 100 - 100)}% more"),
            row("auxTable", "Heating at 0 °C", "${number(car.auxTable.first { it.temperatureC == 0.0 }.kw)} kW"),
        ),
    )
}
