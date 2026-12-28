package yabrp.server.db

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DatabaseTest {
    @TempDir
    lateinit var dir: Path

    private val database by lazy { Database(dir.resolve("test.db")) }

    private val cars = "CREATE TABLE car (id INTEGER PRIMARY KEY, name TEXT NOT NULL);"
    private val trips = "CREATE TABLE trip (id INTEGER PRIMARY KEY, car_id INTEGER NOT NULL REFERENCES car(id));"

    @Test
    fun `migrate applies the scripts in order and counts them in user_version`() {
        database.migrate(listOf(cars, "ALTER TABLE car ADD COLUMN plug TEXT;"))

        assertEquals(2, version())
        database.execute("INSERT INTO car (name, plug) VALUES ('Golf', 'CCS')")
    }

    @Test
    fun `migrate applies only new scripts to an existing database`() {
        database.migrate(listOf(cars))
        database.execute("INSERT INTO car (name) VALUES ('Golf')")

        database.migrate(listOf(cars, trips))

        assertEquals(2, version())
        assertEquals(1, count("car"))
    }

    @Test
    fun `a failing script leaves the version and tables from before it`() {
        assertFailsWith<SQLException> {
            database.migrate(listOf(cars, "$trips INSERT INTO missing VALUES (1);"))
        }

        assertEquals(1, version())
        assertEquals(0, count("sqlite_schema WHERE name = 'trip'"))
    }

    @Test
    fun `a copy is whole, also when somebody writes, and replaces the one before`() {
        database.migrate(listOf(cars))
        database.execute("INSERT INTO car (name) VALUES ('Golf')")
        val copy = dir.resolve("backup.db")
        repeat(2) { database.transaction { db -> db.createStatement().use { it.executeUpdate("INSERT INTO car (name) VALUES ('Half')") }; database.copyTo(copy) } }

        val restored = Database(copy).transaction { db -> db.createStatement().use { it.executeQuery("SELECT count(*) FROM car").use { row -> row.next(); row.getInt(1) } } }
        assertEquals(2, restored) // Golf and the first Half. The second one was not done yet.
        assertEquals(listOf("backup.db", "test.db"), dir.listDirectoryEntries().map { it.name }.filter { "journal" !in it }.sorted())
    }

    @Test
    fun `a long search does not hold up somebody who writes, and the copy has what was written`() {
        database.migrate(listOf(cars))
        repeat(2_000) { database.execute("INSERT INTO car (name) VALUES ('Golf $it')") }
        val copy = dir.resolve("backup.db")
        database.read { db ->
            db.createStatement().use { it.executeQuery("SELECT name FROM car").use { rows ->
                rows.next()
                // The search is in the middle. The writer gives up after 5 seconds.
                database.execute("INSERT INTO car (name) VALUES ('New')")
                database.copyTo(copy)
            } }
        }
        assertEquals(1, Database(copy).read { db -> db.createStatement().use { it.executeQuery("SELECT count(*) FROM car WHERE name = 'New'").use { row -> row.next(); row.getInt(1) } } })
    }

    @Test
    fun `migrate refuses a database from a newer server`() {
        database.migrate(listOf(cars, trips))

        assertFailsWith<IllegalStateException> { database.migrate(listOf(cars)) }

        assertEquals(2, version())
    }

    @Test
    fun `a script can hold a trigger`() {
        val trigger = "CREATE TRIGGER copy AFTER INSERT ON car BEGIN INSERT INTO trip (car_id) VALUES (new.id); END;"

        database.migrate(listOf("$cars\n$trips\n$trigger"))

        database.execute("INSERT INTO car (name) VALUES ('Golf')")
        assertEquals(1, count("trip"))
    }

    @Test
    fun `a transaction that throws changes nothing`() {
        database.migrate(listOf(cars))

        assertFailsWith<IllegalArgumentException> {
            database.transaction {
                it.execute("INSERT INTO car (name) VALUES ('Golf')")
                throw IllegalArgumentException()
            }
        }

        assertEquals(0, count("car"))
    }

    @Test
    fun `foreign keys are enforced`() {
        database.migrate(listOf(cars, trips))

        assertFailsWith<SQLException> { database.execute("INSERT INTO trip (car_id) VALUES (7)") }
    }

    @Test
    fun `the bundled migrations are listed, numbered without gaps and valid`() {
        val folder = Database::class.java.getResource("/migrations")!!.toURI().toPath()

        assertEquals(folder.listDirectoryEntries().map { it.name }.sorted(), migrationFiles)
        assertEquals(List(migrationFiles.size) { "%04d".format(it + 1) }, migrationFiles.map { it.substringBefore('_') })
        database.migrate()
        assertEquals(migrationFiles.size, version())
    }

    @Test
    fun `a database of the first release comes up to date and keeps its data`() {
        // Version 0.1.0.
        val released = listOf("0001_accounts.sql", "0002_vehicles.sql", "0003_chargers.sql", "0004_google_usage.sql", "0005_charger_import.sql", "0006_car_settings.sql", "0007_charger_age.sql", "0008_plans.sql")
        assertEquals(released, migrationFiles.take(released.size))
        database.migrate(released.map { Database::class.java.getResource("/migrations/$it")!!.readText() })
        database.execute("INSERT INTO car_settings (vehicle_id, changed_ms, settings) VALUES ('vw-e-golf-2019', 1, '{}')")

        database.migrate()

        assertEquals(migrationFiles.size, version())
        assertEquals(1, count("car_settings"))
        assertEquals(0, count("own_car"))
    }

    private fun Connection.execute(sql: String) = createStatement().use { it.executeUpdate(sql) }

    private fun Database.execute(sql: String) = transaction { it.execute(sql) }

    private fun version() = int("PRAGMA user_version")

    private fun count(table: String) = int("SELECT count(*) FROM $table")

    private fun int(sql: String) = database.transaction { db ->
        db.createStatement().use { it.executeQuery(sql).use { row -> row.next(); row.getInt(1) } }
    }
}
