package yabrp.server.plans

import yabrp.server.db.Database
import yabrp.shared.api.DriveDetails
import yabrp.shared.api.DrivePoint
import yabrp.shared.api.DriveSummary
import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import kotlin.math.abs
import kotlin.math.max

/** Design 9.1: long enough to learn, short enough to limit what is kept. */
private const val SAMPLE_DAYS = 30
private const val MOST_SAMPLES = 50_000
private const val SAMPLE_EVERY_S = 60.0
private const val DRIVE_DAYS = 365
private const val MOST_DRIVES = 500
private const val MOST_POINTS = 2_000
internal const val POINT_EVERY_M = 500.0
internal const val POINT_EVERY_S = 600.0
private const val DAY_S = 86_400.0

/** A sample as the database keeps it. */
data class Kept(val utc: Double, val soc: Double?, val power: Double?, val speed: Double?, val charging: Boolean, val dcfc: Boolean?, val battTemp: Double?)

/**
 * The live samples and drives of the owner, without any position: for the charge curve and the history. Everything here is in the backup,
 * and the user can delete it. Blocks the thread.
 */
class History(private val database: Database, private val clock: () -> Instant) {
    /** Keeps a sample a minute, and every change of the charging or of a battery point. Returns a charge that has just ended, oldest first. */
    fun add(samples: List<LiveSample>): List<Kept> = database.transaction { db ->
        var last = db.query("SELECT * FROM sample ORDER BY utc DESC LIMIT 1") { it.kept() }.firstOrNull()
        var endedAt: Double? = null
        for (sample in samples.sortedBy { it.utc }) {
            if (sample.soc == null && sample.power == null) continue
            val new = Kept(sample.utc ?: clock().seconds(), sample.soc, sample.power, sample.speed, sample.isCharging == 1, sample.isDcfc?.let { it == 1 }, sample.battTemp)
            val point = last?.soc?.let { old -> new.soc?.let { abs(it - old) >= 1 } } == true
            if (last != null && (new.utc <= last.utc || new.utc - last.utc < SAMPLE_EVERY_S && new.charging == last.charging && !point)) continue
            db.update(
                "INSERT INTO sample (utc, soc, power, speed, charging, dcfc, batt_temp, source) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                new.utc, new.soc, new.power, new.speed, if (new.charging) 1 else 0, new.dcfc?.let { if (it) 1 else 0 }, new.battTemp, sample.source,
            )
            // A charge ends with the first sample that does not charge.
            if (last?.charging == true && !new.charging) endedAt = new.utc
            last = new
        }
        db.update("DELETE FROM sample WHERE utc < ?", clock().seconds() - SAMPLE_DAYS * DAY_S)
        db.update("DELETE FROM sample WHERE rowid IN (SELECT rowid FROM sample ORDER BY utc DESC LIMIT -1 OFFSET ?)", MOST_SAMPLES)
        if (endedAt == null) emptyList() else db.query("SELECT * FROM sample WHERE utc < ? ORDER BY utc DESC LIMIT 1000", endedAt) { it.kept() }.takeWhile { it.charging }.reversed()
    }

    /**
     * Where the car is on its plan [planId], from each [statuses] of the trip, oldest first. A replan goes on with the drive of [replanOf].
     * The samples that came with them are from [since] to [until], also when none of them made a new point.
     */
    fun point(planId: String, replanOf: String?, from: String, to: String, vararg statuses: LiveStatus, since: Double = statuses.minOf { it.utc }, until: Double = statuses.maxOf { it.utc }) = database.transaction { db ->
        val drive = listOfNotNull(planId, replanOf).firstNotNullOfOrNull { plan ->
            db.query("SELECT drive_id FROM drive_point WHERE plan_id = ? LIMIT 1", plan) { it.getString(1) }.firstOrNull()
        } ?: planId
        data class Last(val plan: String, val planM: Double, val metres: Double, val percent: Double, val utc: Double)
        var last = db.query("SELECT plan_id, plan_m, metres, percent, utc FROM drive_point WHERE drive_id = ? ORDER BY utc DESC LIMIT 1", drive) {
            Last(it.getString(1), it.getDouble(2), it.getDouble(3), it.getDouble(4), it.getDouble(5))
        }.firstOrNull()
        var count = db.query("SELECT COUNT(*) FROM drive_point WHERE drive_id = ?", drive) { it.getInt(1) }.first()
        val before = count
        for (status in statuses) {
            // A position a little behind the last one is GPS, not a way back. A replan starts its metres again, the drive does not.
            val metres = when {
                last == null -> 0.0
                last.plan == planId -> last.metres + max(0.0, status.distanceM - last.planM)
                else -> last.metres + max(0.0, status.distanceM)
            }
            if (last != null) {
                if (status.utc <= last.utc) continue
                val moved = last.plan != planId || metres - last.metres >= POINT_EVERY_M || abs(status.batteryPercent - last.percent) >= 1 || status.utc - last.utc >= POINT_EVERY_S
                if (!moved || count >= MOST_POINTS) continue
            }
            db.update("INSERT INTO drive (id, from_name, to_name, from_utc, to_utc) VALUES (?, ?, ?, ?, ?) ON CONFLICT (id) DO UPDATE SET to_name = excluded.to_name", drive, from, to, minOf(since, status.utc), status.utc)
            db.update(
                "INSERT INTO drive_point (drive_id, plan_id, utc, plan_m, metres, percent, expected, live) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                drive, planId, status.utc, status.distanceM, metres, status.batteryPercent, status.expectedPercent, if (status.batteryLive) 1 else 0,
            )
            last = Last(planId, status.distanceM, metres, status.batteryPercent, status.utc)
            count++
        }
        // Also without a new point, so that forgetting the drive finds all of its samples.
        db.update("UPDATE drive SET from_utc = MIN(from_utc, ?), to_utc = MAX(to_utc, ?) WHERE id = ?", since, until, drive)
        if (count == before) return@transaction
        val old = db.query("SELECT drive_id FROM drive_point GROUP BY drive_id HAVING MAX(utc) < ?", clock().seconds() - DRIVE_DAYS * DAY_S) { it.getString(1) } +
            db.query("SELECT drive_id FROM drive_point GROUP BY drive_id ORDER BY MIN(utc) DESC LIMIT -1 OFFSET ?", MOST_DRIVES) { it.getString(1) }
        old.forEach { db.update("DELETE FROM drive WHERE id = ?", it) }
    }

    /** The newest first. */
    fun drives(): List<DriveSummary> = database.read { db -> db.query("$SUMMARY ORDER BY startUtc DESC") { it.summary() } }

    fun drive(id: String): DriveDetails? = database.read { db ->
        val drive = db.query("$SUMMARY HAVING d.id = ?", id) { it.summary() }.firstOrNull() ?: return@read null
        DriveDetails(drive, db.query("SELECT utc, metres, percent, expected, live FROM drive_point WHERE drive_id = ? ORDER BY utc", id) {
            DrivePoint(it.getDouble(1), it.getDouble(2), it.getDouble(3), it.getDouble(4), it.getInt(5) == 1)
        })
    }

    /** Also the samples of that time. False when there is no such drive. */
    fun forget(id: String): Boolean = database.transaction { db ->
        db.update("DELETE FROM sample WHERE utc BETWEEN (SELECT from_utc FROM drive WHERE id = ?) AND (SELECT to_utc FROM drive WHERE id = ?)", id, id)
        db.update("DELETE FROM drive WHERE id = ?", id) > 0
    }

    fun forgetAll() = database.transaction { db -> listOf("sample", "drive").forEach { db.update("DELETE FROM $it") } }

    private companion object {
        val SUMMARY = """
            SELECT d.id, d.from_name, d.to_name, MIN(p.utc) AS startUtc, MAX(p.utc), MAX(p.metres),
                (SELECT percent FROM drive_point WHERE drive_id = d.id ORDER BY utc LIMIT 1),
                (SELECT percent FROM drive_point WHERE drive_id = d.id ORDER BY utc DESC LIMIT 1),
                (SELECT expected FROM drive_point WHERE drive_id = d.id ORDER BY utc DESC LIMIT 1)
            FROM drive d JOIN drive_point p ON p.drive_id = d.id GROUP BY d.id
        """.trimIndent()

        fun ResultSet.summary() = DriveSummary(getString(1), getString(2), getString(3), getDouble(4), getDouble(5), getDouble(6), getDouble(7), getDouble(8), getDouble(9))

        fun ResultSet.double(name: String) = getDouble(name).takeUnless { wasNull() }

        fun ResultSet.kept() = Kept(getDouble("utc"), double("soc"), double("power"), double("speed"), getInt("charging") == 1, getInt("dcfc").takeUnless { wasNull() }?.let { it == 1 }, double("batt_temp"))

        fun <T> Connection.query(sql: String, vararg values: Any?, row: (ResultSet) -> T): List<T> = prepareStatement(sql).use {
            values.forEachIndexed { i, value -> it.setObject(i + 1, value) }
            it.executeQuery().use { rows -> buildList { while (rows.next()) add(row(rows)) } }
        }

        fun Connection.update(sql: String, vararg values: Any?): Int = prepareStatement(sql).use {
            values.forEachIndexed { i, value -> it.setObject(i + 1, value) }
            it.executeUpdate()
        }
    }
}
