package yabrp.server.plans

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import yabrp.server.db.Database
import yabrp.shared.car.CarSettings
import java.sql.Connection

/** The consumption and battery of each car, so that the phone and the web page have the same. */
// shortcut: one user per server. Give each account its own when plans get owners (I8, I9).
class CarSettingsStore(private val database: Database) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun get(vehicleId: String): CarSettings = withContext(Dispatchers.IO) { database.read { read(it, vehicleId) } } ?: CarSettings()

    /** Keeps the newer one and returns it. Without [knowsCharge] they come from an older app, and what the charges taught stays. */
    suspend fun put(vehicleId: String, settings: CarSettings, knowsCharge: Boolean = true): CarSettings = withContext(Dispatchers.IO) {
        database.transaction { db ->
            val old = read(db, vehicleId)
            val new = if (knowsCharge) settings else settings.copy(charge = old?.charge)
            val newest = old?.newer(new) ?: new
            db.prepareStatement("INSERT OR REPLACE INTO car_settings (vehicle_id, changed_ms, settings) VALUES (?, ?, ?)").use {
                it.setString(1, vehicleId)
                it.setLong(2, newest.changedMs)
                it.setString(3, json.encodeToString(newest))
                it.executeUpdate()
            }
            newest
        }
    }

    /** The car whose settings changed last. */
    suspend fun newestVehicle(): String? = withContext(Dispatchers.IO) {
        database.read { db -> db.prepareStatement("SELECT vehicle_id FROM car_settings ORDER BY changed_ms DESC LIMIT 1").use { it.executeQuery().use { row -> if (row.next()) row.getString(1) else null } } }
    }

    private fun read(db: Connection, vehicleId: String): CarSettings? = db.prepareStatement("SELECT settings FROM car_settings WHERE vehicle_id = ?").use {
        it.setString(1, vehicleId)
        it.executeQuery().use { row -> if (row.next()) json.decodeFromString<CarSettings>(row.getString(1)) else null }
    }
}
