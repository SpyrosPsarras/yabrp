package yabrp.server.google

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.SourceException
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GoogleUsageTest {
    @TempDir
    lateinit var dir: Path

    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }

    @Test
    fun `the daily limit stops the next call and each SKU has its own`() {
        stored(Sku.ROUTES_PRO, "2026-07-10", 145)
        call(Sku.ROUTES_PRO, "2026-07-10T12:00:00Z")

        val error = assertFailsWith<SourceException> { call(Sku.ROUTES_PRO, "2026-07-10T12:00:00Z") }

        assertEquals("GOOGLE_GUARD_LIMIT", error.code)
        assertEquals("Daily Google limit reached on this server", error.message)
        call(Sku.ELEVATION, "2026-07-10T12:00:00Z")
    }

    @Test
    fun `a refused call is not counted`() {
        stored(Sku.ELEVATION, "2026-07-10", 146)

        assertFailsWith<SourceException> { call(Sku.ELEVATION, "2026-07-10T12:00:00Z") }

        val calls = database.transaction { db ->
            db.createStatement().use { it.executeQuery("SELECT calls FROM google_usage").use { row -> row.next(); row.getInt(1) } }
        }
        assertEquals(146, calls)
    }

    @Test
    fun `a day starts at midnight Pacific time in summer and in winter`() {
        // Summer time is UTC-7, winter time UTC-8.
        for ((midnight, dayBefore) in listOf("2026-07-10T07:00:00Z" to "2026-07-09", "2026-12-10T08:00:00Z" to "2026-12-09")) {
            val before = Instant.parse(midnight).minusSeconds(1).toString()
            stored(Sku.GEOCODING, dayBefore, 295)
            call(Sku.GEOCODING, before)
            assertFailsWith<SourceException> { call(Sku.GEOCODING, before) }

            call(Sku.GEOCODING, midnight)
        }
    }

    @Test
    fun `the monthly limit stops calls until the month ends in Pacific time`() {
        // 30 days of 146 calls are 4,380. The last day of October has room for 120 more.
        for (day in 1..30) stored(Sku.ROUTES_PRO, "2026-10-%02d".format(day), 146)
        stored(Sku.ROUTES_PRO, "2026-10-31", 119)
        call(Sku.ROUTES_PRO, "2026-11-01T06:59:59Z")

        val error = assertFailsWith<SourceException> { call(Sku.ROUTES_PRO, "2026-11-01T06:59:59Z") }

        assertEquals("Monthly Google limit reached on this server", error.message)
        call(Sku.ROUTES_PRO, "2026-11-01T07:00:00Z")
    }

    private fun call(sku: Sku, at: String) = runBlocking {
        GoogleUsage(database, Clock.fixed(Instant.parse(at), ZoneOffset.UTC)).count(sku)
    }

    private fun stored(sku: Sku, day: String, calls: Int) = database.storeUsage(sku, day, calls)
}

/** Puts earlier calls in the table. Making them one by one takes minutes on a busy disk. */
internal fun Database.storeUsage(sku: Sku, day: String, calls: Int) = transaction { db ->
    db.createStatement().use { it.executeUpdate("INSERT INTO google_usage VALUES ('$sku', '$day', $calls)") }
}
