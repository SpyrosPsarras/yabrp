package yabrp.server.vehicles

import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.shared.api.CarNumbers
import yabrp.shared.plan.ValueOrigin
import yabrp.shared.plan.VehiclePlug
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnCarsTest {
    @TempDir
    lateinit var dir: Path
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private val empty = CarNumbers("My van", 70.0, 75.0, 280.0, 2400.0, 11.0, 120.0, setOf(VehiclePlug.TYPE2, VehiclePlug.CCS2))

    @Test
    fun `a car from the catalogue keeps its values, and only the changed numbers are the user's`() {
        val golf = catalogue.first()
        val car = ownProfile("own-1", golf.numbers().copy(name = "Our Golf", referenceWhPerKm = 200.0), golf)
        assertEquals(200.0, car.referenceWhPerKm)
        assertEquals(golf.auxTable, car.auxTable)
        assertEquals(golf.chargeKneePercent, car.chargeKneePercent)
        assertEquals(ValueOrigin.OWN, car.origins["referenceWhPerKm"])
        assertEquals(ValueOrigin.SPECIFICATION, car.origins["massKg"])
        assertEquals(golf.origins.keys, car.origins.keys)
    }

    @Test
    fun `an empty car has the user's numbers and guesses for the rest`() {
        val car = ownProfile("own-1", empty, null)
        assertEquals(70.0, car.usableKwh)
        assertEquals(60.0, car.chargeKneePercent)
        assertEquals(null, car.source)
        for (field in listOf("usableKwh", "grossKwh", "referenceWhPerKm", "massKg", "acKw", "dcKw", "plugs")) assertEquals(ValueOrigin.OWN, car.origins[field], field)
        assertEquals(ValueOrigin.ESTIMATE, car.origins["airShare"])
    }

    @Test
    fun `impossible numbers have a reason`() {
        assertNull(empty.problem())
        for (bad in listOf(empty.copy(name = " "), empty.copy(usableKwh = 2.0), empty.copy(grossKwh = 60.0), empty.copy(referenceWhPerKm = 15.0), empty.copy(massKg = 50.0), empty.copy(acKw = 0.0), empty.copy(dcKw = 5000.0), empty.copy(plugs = emptySet()))) {
            assertNotNull(bad.problem(), "$bad")
        }
    }

    @Test
    fun `cars are made, changed and deleted, with their settings, and the backup has them`() {
        val cars = OwnCars(database)
        val van = cars.add(empty)
        assertTrue(van.id.startsWith("own-"))
        assertEquals(van, cars.find(van.id))
        assertEquals("vw-e-golf-2019", cars.find("vw-e-golf-2019")?.id)
        assertEquals("There is already a car with this name", assertFailsWith<CarProblem> { cars.add(empty.copy(name = "my VAN")) }.message)
        assertFailsWith<CarProblem> { cars.add(empty.copy(name = catalogue.first().name)) }
        assertFailsWith<CarProblem> { cars.add(empty.copy(from = "horse")) }
        assertEquals(300.0, cars.change(van.id, empty.copy(referenceWhPerKm = 300.0))?.referenceWhPerKm)
        assertNull(cars.change("vw-e-golf-2019", empty))

        database.copyTo(dir.resolve("backup.db"))
        assertEquals(listOf(van.id), OwnCars(Database(dir.resolve("backup.db"))).all().map { it.id })

        database.transaction { db -> db.createStatement().use { it.executeUpdate("INSERT INTO car_settings VALUES ('${van.id}', 1, '{}')") } }
        assertTrue(cars.delete(van.id))
        assertNull(cars.find(van.id))
        assertEquals(0, database.read { db -> db.createStatement().use { it.executeQuery("SELECT count(*) FROM car_settings").use { row -> row.next(); row.getInt(1) } } })
        assertTrue(!cars.delete(van.id))
    }

    @Test
    fun `a car of the catalogue cannot be deleted, and keeps its settings`() = kotlinx.coroutines.runBlocking {
        val settings = yabrp.server.plans.CarSettingsStore(database)
        val mine = yabrp.shared.car.CarSettings(automatic = false, referenceWhPerKm = 210.0, changedMs = 123)
        for (id in listOf("vw-e-golf-2019", "own-nobody")) {
            settings.put(id, mine)
            assertEquals(false, OwnCars(database).delete(id))
            assertEquals(mine, settings.get(id))
        }
    }
}
