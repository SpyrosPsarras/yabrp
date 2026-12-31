package yabrp.server.chargers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import yabrp.server.db.Database
import yabrp.server.planner.Charger
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.shared.api.Network
import java.sql.Connection
import java.time.Instant
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot

internal const val METRES_PER_DEGREE = 6_371_008.8 * PI / 180

/** The line is looked up in pieces of this length, so that the boxes around them stay small. */
private const val PIECE_M = 10_000.0

/** Chargers in SQLite. A country has the chargers of one source, so sources cannot list the same charger twice. */
class ChargerStore(private val database: Database) : ChargerSource {
    /**
     * Replaces all chargers of [country], or changes nothing when it throws. [asOf] is when the source gave them, which can be long
     * before now. Blocks the thread.
     */
    fun replace(country: String, chargers: List<Charger>, asOf: Instant = Instant.now()) {
        require(chargers.any { it.usable }) { "No charger with a known plug and power" }
        database.transaction { db ->
            db.prepareStatement("DELETE FROM charger WHERE country = ?").use {
                it.setString(1, country)
                it.executeUpdate()
            }
            // A station on a border can be in the list of both countries.
            db.prepareStatement("DELETE FROM charger WHERE id = ?").use { delete ->
                for (charger in chargers) {
                    delete.setString(1, charger.id)
                    delete.executeUpdate()
                }
            }
            insert(db, country, chargers)
            db.prepareStatement("INSERT OR REPLACE INTO charger_import (country, imported, checked) VALUES (?, ?, ?)").use {
                it.setString(1, country)
                it.setLong(2, asOf.epochSecond)
                it.setLong(3, Instant.now().epochSecond)
                it.executeUpdate()
            }
        }
    }

    /** How many stations a plan can use, and how old the data of the oldest country is. */
    suspend fun summary(): Pair<Int, Instant?> = withContext(Dispatchers.IO) {
        database.read { db ->
            db.createStatement().use { query ->
                query.executeQuery(
                    "SELECT (SELECT count(DISTINCT charger_row) FROM charger_connector WHERE power_known), (SELECT min(imported) FROM charger_import)",
                ).use {
                    it.next()
                    val imported = it.getLong(2).takeUnless { _ -> it.wasNull() }
                    it.getInt(1) to imported?.let(Instant::ofEpochSecond)
                }
            }
        }
    }

    /** The countries that have chargers, each with the time when yabrp last asked its source. */
    suspend fun countries(): Map<String, Instant> = times("checked")

    /** The countries, each with the time when its source gave the data. */
    suspend fun ages(): Map<String, Instant> = times("imported")

    private suspend fun times(column: String) = withContext(Dispatchers.IO) {
        database.read { db ->
            db.createStatement().use { query ->
                query.executeQuery("SELECT country, $column FROM charger_import").use {
                    buildMap { while (it.next()) put(it.getString(1), Instant.ofEpochSecond(it.getLong(2))) }
                }
            }
        }
    }

    /** The networks with the most stations first. */
    suspend fun networks(): List<Network> = withContext(Dispatchers.IO) {
        database.read { db ->
            db.createStatement().use { query ->
                query.executeQuery("SELECT network, count(*) FROM charger WHERE network IS NOT NULL AND network != '' GROUP BY network COLLATE NOCASE ORDER BY 2 DESC, 1 LIMIT 300").use {
                    buildList { while (it.next()) add(Network(it.getString(1), it.getInt(2))) }
                }
            }
        }
    }

    private fun insert(db: Connection, country: String, chargers: List<Charger>) {
        val columns = "row_id, id, country, name, lat, lon, network, source, attribution, updated"
        val first = db.createStatement().use { query ->
            query.executeQuery("SELECT coalesce(max(row_id), 0) + 1 FROM charger").use { it.next(); it.getLong(1) }
        }
        db.prepareStatement("INSERT INTO charger ($columns) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)").use { station ->
            db.prepareStatement("INSERT INTO charger_connector (charger_row, plug, power_kw, count, ids, power_known) VALUES (?, ?, ?, ?, ?, ?)").use { connector ->
                chargers.forEachIndexed { index, charger ->
                    val row = first + index
                    listOf(
                        row, charger.id, country, charger.name, charger.position.lat, charger.position.lon,
                        charger.network, charger.source, charger.attribution, charger.updated?.toString(),
                    ).forEachIndexed { column, value -> station.setObject(column + 1, value) }
                    station.executeUpdate()
                    for (it in charger.connectors) {
                        connector.setLong(1, row)
                        connector.setString(2, it.plug.name)
                        connector.setDouble(3, it.powerKw)
                        connector.setObject(4, it.count)
                        connector.setString(5, it.ids.joinToString(" "))
                        connector.setBoolean(6, it.powerKnown)
                        connector.executeUpdate()
                    }
                }
            }
        }
    }

    /** The chargers with these IDs that are here. */
    suspend fun find(ids: Set<String>): List<Charger> = withContext(Dispatchers.IO) {
        database.read { db ->
            val rows = db.prepareStatement("SELECT row_id FROM charger WHERE id = ?").use { query ->
                ids.mapNotNullTo(linkedSetOf()) { id ->
                    query.setString(1, id)
                    query.executeQuery().use { if (it.next()) it.getLong(1) else null }
                }
            }
            read(db, rows)
        }
    }

    /** Leaves out stations without a known plug, because nobody can plan a stop there. */
    override suspend fun near(line: List<LatLon>, distanceM: Double): List<Charger> = withContext(Dispatchers.IO) {
        database.read { db ->
            read(db, rowsNear(db, line, distanceM, ::ensureActive))
        }
    }

    private fun rowsNear(db: Connection, line: List<LatLon>, distanceM: Double, check: () -> Unit): Set<Long> {
        val rows = linkedSetOf<Long>()
        val inBox = """
            SELECT row_id, lat, lon FROM charger_position JOIN charger USING (row_id)
            WHERE north >= ? AND south <= ? AND east >= ? AND west <= ?
        """
        db.prepareStatement(inBox).use { query ->
            for (piece in pieces(line)) {
                val south = piece.minOf { it.lat } - distanceM / METRES_PER_DEGREE
                val north = piece.maxOf { it.lat } + distanceM / METRES_PER_DEGREE
                // A degree of longitude is shortest at the edge nearest to a pole.
                val margin = distanceM / METRES_PER_DEGREE / minOf(shrink(south), shrink(north))
                query.setDouble(1, south)
                query.setDouble(2, north)
                // shortcut: a line across the 180th meridian finds nothing on the other side, fix it for Fiji.
                query.setDouble(3, piece.minOf { it.lon } - margin)
                query.setDouble(4, piece.maxOf { it.lon } + margin)
                query.executeQuery().use {
                    while (it.next()) {
                        check()
                        val row = it.getLong(1)
                        if (row !in rows && distance(LatLon(it.getDouble(2), it.getDouble(3)), piece) <= distanceM) {
                            rows += row
                        }
                    }
                }
            }
        }
        return rows
    }

    private fun read(db: Connection, rows: Set<Long>): List<Charger> =
        db.prepareStatement("SELECT plug, power_kw, count, ids, power_known FROM charger_connector WHERE charger_row = ?").use { plugs ->
            db.prepareStatement("SELECT * FROM charger WHERE row_id = ?").use { station ->
                rows.mapNotNull { row ->
                    plugs.setLong(1, row)
                    val connectors = plugs.executeQuery().use {
                        buildList {
                            while (it.next()) {
                                val count = it.getInt(3).takeUnless { _ -> it.wasNull() }
                                add(Connector(Plug.valueOf(it.getString(1)), it.getDouble(2), count, it.getString(4).split(' ').filter(String::isNotEmpty), powerKnown = it.getBoolean(5)))
                            }
                        }
                    }
                    if (connectors.isEmpty()) return@mapNotNull null
                    station.setLong(1, row)
                    station.executeQuery().use {
                        it.next()
                        Charger(
                            id = it.getString("id"),
                            name = it.getString("name"),
                            position = LatLon(it.getDouble("lat"), it.getDouble("lon")),
                            network = it.getString("network"),
                            connectors = connectors,
                            source = it.getString("source"),
                            attribution = it.getString("attribution"),
                            updated = it.getString("updated")?.let(Instant::parse),
                        )
                    }
                }
            }
        }
}

/** How much shorter a degree of longitude is at [lat] than at the equator. */
private fun shrink(lat: Double) = cos(lat * PI / 180).coerceAtLeast(0.01)

/** Cuts the line into pieces of about [PIECE_M]. Each piece starts at the last point of the one before. */
private fun pieces(line: List<LatLon>): List<List<LatLon>> {
    val pieces = mutableListOf<List<LatLon>>()
    var start = 0
    var length = 0.0
    for (index in 1 until line.size) {
        length += distance(line[index], listOf(line[index - 1]))
        if (length >= PIECE_M) {
            pieces += line.subList(start, index + 1)
            start = index
            length = 0.0
        }
    }
    if (start < line.size - 1 || line.size == 1) pieces += line.subList(start, line.size)
    return pieces
}

/** Metres from [point] to the nearest place on [line], on a flat map around the point. */
internal fun distance(point: LatLon, line: List<LatLon>): Double {
    val shrink = shrink(point.lat)
    fun x(it: LatLon) = (it.lon - point.lon) * shrink * METRES_PER_DEGREE
    fun y(it: LatLon) = (it.lat - point.lat) * METRES_PER_DEGREE
    var fromX = x(line[0])
    var fromY = y(line[0])
    var nearest = hypot(fromX, fromY)
    for (index in 1 until line.size) {
        val dx = x(line[index]) - fromX
        val dy = y(line[index]) - fromY
        val square = dx * dx + dy * dy
        val along = if (square == 0.0) 0.0 else (-(fromX * dx + fromY * dy) / square).coerceIn(0.0, 1.0)
        nearest = minOf(nearest, hypot(fromX + along * dx, fromY + along * dy))
        fromX += dx
        fromY += dy
    }
    return nearest
}
