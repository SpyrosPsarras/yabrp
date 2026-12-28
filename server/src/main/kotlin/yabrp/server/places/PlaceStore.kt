package yabrp.server.places

import yabrp.server.db.Database
import yabrp.server.db.migrate
import java.nio.file.Path
import java.time.Instant

enum class PlaceKind { TOILETS, RESTAURANT, CAFE, FAST_FOOD, HOTEL, SPEED_CAMERA }

data class OsmPlace(val osm: String, val kind: PlaceKind, val name: String?, val lat: Double, val lon: Double, val maxSpeed: String? = null, val direction: String? = null)

/** The places of OpenStreetMap, in places.db. */
class PlaceStore(val file: Path) {
    private val database = Database(file).apply { migrate(listOf(checkNotNull(PlaceStore::class.java.getResource("/places.sql")).readText())) }

    /** Replaces all places of [country], or changes nothing when it throws. Blocks the thread. */
    fun replace(country: String, places: List<OsmPlace>, asOf: Instant = Instant.now()) = database.transaction { db ->
        for (delete in listOf("DELETE FROM place_position WHERE row_id IN (SELECT row_id FROM place WHERE country = ?)", "DELETE FROM place WHERE country = ?")) {
            db.prepareStatement(delete).use { it.setString(1, country); it.executeUpdate() }
        }
        val first = db.createStatement().use { query -> query.executeQuery("SELECT coalesce(max(row_id), 0) + 1 FROM place").use { it.next(); it.getLong(1) } }
        db.prepareStatement("INSERT INTO place VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)").use { row ->
            db.prepareStatement("INSERT INTO place_position VALUES (?, ?, ?, ?, ?)").use { position ->
                places.forEachIndexed { i, it ->
                    listOf(first + i, it.osm, country, it.kind.name, it.name, it.lat, it.lon, it.maxSpeed, it.direction).forEachIndexed { column, value -> row.setObject(column + 1, value) }
                    row.executeUpdate()
                    listOf(first + i, it.lat, it.lat, it.lon, it.lon).forEachIndexed { column, value -> position.setObject(column + 1, value) }
                    position.executeUpdate()
                }
            }
        }
        db.prepareStatement("INSERT OR REPLACE INTO place_import VALUES (?, ?)").use { it.setString(1, country); it.setLong(2, asOf.epochSecond); it.executeUpdate() }
        Unit
    }

    /** The countries that are here, each with the time of its import. */
    fun countries(): Map<String, Instant> = database.read { db ->
        db.createStatement().use { query ->
            query.executeQuery("SELECT country, imported FROM place_import").use { buildMap { while (it.next()) put(it.getString(1), Instant.ofEpochSecond(it.getLong(2))) } }
        }
    }
}
