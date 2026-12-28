package yabrp.server.plans

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import yabrp.server.db.Database
import yabrp.shared.api.PlanResponse
import yabrp.shared.plan.VehicleProfile
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** [followed] says that a car can drive it. */
@Serializable
data class StoredPlan(val response: PlanResponse, val trace: PlanTrace, val vehicle: VehicleProfile, val createdMs: Long, val followed: Boolean)

/** The last plans, so that a restart does not lose them. Never use it for a plan with Google's data (design 9.1). Blocks the thread. */
class PlanStore(private val database: Database) {
    private val json = Json { ignoreUnknownKeys = true }

    fun save(plan: StoredPlan) {
        // The road of a long trip is some hundred kB as text.
        val bytes = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(json.encodeToString(plan).toByteArray()) } }.toByteArray()
        database.transaction { db ->
            db.prepareStatement("INSERT OR REPLACE INTO plan (id, saved) VALUES (?, ?)").use {
                it.setString(1, plan.response.id)
                it.setBytes(2, bytes)
                it.executeUpdate()
            }
            // The IDs are in the order of time.
            db.prepareStatement("DELETE FROM plan WHERE id NOT IN (SELECT id FROM plan ORDER BY id DESC LIMIT ?)").use {
                it.setInt(1, KEPT_PLANS)
                it.executeUpdate()
            }
        }
    }

    fun find(id: String): StoredPlan? = database.read { db ->
        db.prepareStatement("SELECT saved FROM plan WHERE id = ?").use {
            it.setString(1, id)
            it.executeQuery().use { row -> if (row.next()) row.getBytes(1) else null }
        }
    }?.let { bytes -> json.decodeFromString(GZIPInputStream(bytes.inputStream()).use { it.readBytes() }.decodeToString()) }
}
