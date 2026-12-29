package yabrp.server.vehicles

import kotlinx.serialization.json.Json
import yabrp.server.db.Database
import yabrp.shared.api.CarNumbers
import yabrp.shared.plan.ValueOrigin
import yabrp.shared.plan.VehicleProfile
import java.sql.Connection
import java.util.UUID

/** More than this is a mistake. */
private const val MOST_CARS = 50
private const val PREFIX = "own-"

/** Something the user must change about an own car, in words. */
class CarProblem(message: String) : Exception(message)

/** What is wrong with these numbers, for the user, or null. */
fun CarNumbers.problem(): String? = when {
    name.isBlank() || name.trim().length > 60 -> "The name must have 1 to 60 characters"
    usableKwh !in 5.0..250.0 -> "The usable battery must be 5 to 250 kWh"
    grossKwh !in usableKwh..300.0 -> "The whole battery must be at least the usable battery, and at most 300 kWh"
    referenceWhPerKm !in 80.0..600.0 -> "The consumption must be 8 to 60 kWh/100 km"
    massKg !in 500.0..5000.0 -> "The weight must be 500 to 5,000 kg"
    acKw !in 1.0..50.0 -> "Charging at home must be 1 to 50 kW"
    dcKw !in 10.0..1000.0 -> "The fastest charging must be 10 to 1,000 kW"
    plugs.isEmpty() -> "The car needs at least one plug"
    else -> null
}

fun VehicleProfile.numbers() = CarNumbers(name, usableKwh, grossKwh, referenceWhPerKm, massKg, acKw, dcKw, plugs)

/** Fields of a profile that [CarNumbers] sets, in the order of [values]. */
private val numberFields = listOf("usableKwh", "grossKwh", "referenceWhPerKm", "massKg", "acKw", "dcKw", "plugs")

private fun CarNumbers.values() = listOf(usableKwh, grossKwh, referenceWhPerKm, massKg, acKw, dcKw, plugs)

/** The other values guessed as for the cars of open-ev-data, with the generic knee of design 8.3. */
private val guessed = catalogue.first().let { it.copy(chargeKneePercent = 60.0, origins = it.origins.mapValues { ValueOrigin.ESTIMATE }) }

/** [numbers] on top of [start]. A number that differs from the start is the user's. */
fun ownProfile(id: String, numbers: CarNumbers, start: VehicleProfile?): VehicleProfile {
    val base = start ?: guessed
    val car = base.copy(
        id = id, name = numbers.name.trim(), usableKwh = numbers.usableKwh, grossKwh = numbers.grossKwh, referenceWhPerKm = numbers.referenceWhPerKm,
        massKg = numbers.massKg, acKw = numbers.acKw, dcKw = numbers.dcKw, plugs = numbers.plugs,
        // A measured curve belongs to the power it was measured with.
        chargeCurve = base.chargeCurve.takeIf { numbers.dcKw == base.dcKw },
    )
    val before = base.numbers().values()
    val mine = numberFields.filterIndexed { i, _ -> start == null || before[i] != numbers.values()[i] }
    return car.copy(origins = base.origins + mine.associateWith { ValueOrigin.OWN })
}

/** The cars that the user made, next to the catalogue. Blocks the thread. */
// shortcut: one user per server, as CarSettingsStore. Give each account its own when there are accounts (I8).
class OwnCars(private val database: Database) {
    private val json = Json { ignoreUnknownKeys = true }

    fun all(): List<VehicleProfile> = database.read { read(it) }

    /** A car of the catalogue or an own one. */
    fun find(id: String): VehicleProfile? = catalogue.find { it.id == id } ?: if (id.startsWith(PREFIX)) all().find { it.id == id } else null

    fun add(numbers: CarNumbers): VehicleProfile {
        val start = numbers.from?.let { find(it) ?: throw CarProblem("The car to start from does not exist") }
        return database.transaction { db ->
            if (read(db).size >= MOST_CARS) throw CarProblem("There are $MOST_CARS own cars. Delete some first")
            val car = check(db, ownProfile(PREFIX + UUID.randomUUID().toString().take(8), numbers, start), numbers)
            db.prepareStatement("INSERT INTO own_car (id, profile) VALUES (?, ?)").use {
                it.setString(1, car.id)
                it.setString(2, json.encodeToString(car))
                it.executeUpdate()
            }
            car
        }
    }

    /** Null when there is no own car with this ID. */
    fun change(id: String, numbers: CarNumbers): VehicleProfile? = database.transaction { db ->
        val old = read(db).find { it.id == id } ?: return@transaction null
        val car = check(db, ownProfile(id, numbers, old), numbers)
        db.prepareStatement("UPDATE own_car SET profile = ? WHERE id = ?").use {
            it.setString(1, json.encodeToString(car))
            it.setString(2, id)
            it.executeUpdate()
        }
        car
    }

    /** False when it is no own car, and then nothing changes. Old plans keep a copy of the car, so they still open and replan. */
    fun delete(id: String): Boolean = database.transaction { db ->
        val mine = db.prepareStatement("DELETE FROM own_car WHERE id = ?").use { it.setString(1, id); it.executeUpdate() } > 0
        if (mine) db.prepareStatement("DELETE FROM car_settings WHERE vehicle_id = ?").use { it.setString(1, id); it.executeUpdate() }
        mine
    }

    private fun check(db: Connection, car: VehicleProfile, numbers: CarNumbers): VehicleProfile {
        numbers.problem()?.let { throw CarProblem(it) }
        val name = car.name.lowercase()
        if ((catalogue + read(db)).any { it.id != car.id && it.name.lowercase() == name }) throw CarProblem("There is already a car with this name")
        return car
    }

    private fun read(db: Connection): List<VehicleProfile> = db.prepareStatement("SELECT profile FROM own_car ORDER BY rowid").use {
        it.executeQuery().use { row -> buildList { while (row.next()) add(json.decodeFromString<VehicleProfile>(row.getString(1))) } }
    }
}
