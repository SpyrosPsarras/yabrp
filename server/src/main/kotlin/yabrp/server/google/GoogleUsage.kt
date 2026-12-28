package yabrp.server.google

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import yabrp.server.db.Database
import yabrp.server.planner.SourceException
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

/** What Google bills, with the limits of design 6.7. The daily limits leave 4 calls a day for the key checks. */
enum class Sku(val daily: Int, val monthly: Int) {
    ROUTES_PRO(146, 4_500),
    ELEVATION(146, 4_500),
    GEOCODING(296, 9_000),
}

/** The spending guard. Google's days and months start at midnight US Pacific time. */
class GoogleUsage(private val database: Database, private val clock: Clock = Clock.systemUTC()) {
    /** Call this before each request. Counts it, or throws when the limit is reached. */
    suspend fun count(sku: Sku) = withContext(Dispatchers.IO) {
        val today = LocalDate.now(clock.withZone(ZoneId.of("America/Los_Angeles")))
        database.transaction { db ->
            val (day, month) = db.prepareStatement(
                "SELECT coalesce(sum(calls) FILTER (WHERE day = ?), 0), coalesce(sum(calls), 0) FROM google_usage WHERE sku = ? AND day >= ?",
            ).use {
                it.setString(1, today.toString())
                it.setString(2, sku.name)
                it.setString(3, today.withDayOfMonth(1).toString())
                it.executeQuery().use { row -> row.next(); row.getInt(1) to row.getInt(2) }
            }
            if (month >= sku.monthly) throw SourceException("GOOGLE_GUARD_LIMIT", "Monthly Google limit reached on this server")
            if (day >= sku.daily) throw SourceException("GOOGLE_GUARD_LIMIT", "Daily Google limit reached on this server")
            db.prepareStatement(
                "INSERT INTO google_usage (sku, day, calls) VALUES (?, ?, 1) ON CONFLICT DO UPDATE SET calls = calls + 1",
            ).use {
                it.setString(1, sku.name)
                it.setString(2, today.toString())
                it.executeUpdate()
            }
        }
        Unit
    }
}
