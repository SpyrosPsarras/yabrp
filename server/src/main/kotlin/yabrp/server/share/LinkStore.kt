package yabrp.server.share

import kotlinx.serialization.json.Json
import yabrp.server.db.Database
import yabrp.shared.api.ShareLink
import yabrp.shared.api.SharedPlan
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

/** More than this is a mistake. */
private const val MOST_LINKS = 100

/** The links of the owner. Blocks the thread. */
class LinkStore(private val database: Database) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun hash(secret: String) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))

    /** The only time that the path with the secret is known. Null when there are too many links. */
    fun add(plan: SharedPlan, nowMs: Long): ShareLink? {
        val random = SecureRandom()
        fun text(bytes: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))
        val (id, secret) = text(6) to text(16)
        return database.transaction { db ->
            // Expired ones go here, so the places in them do not stay.
            db.prepareStatement("DELETE FROM link WHERE expires_ms <= ?").use { it.setLong(1, nowMs); it.executeUpdate() }
            val count = db.createStatement().use { it.executeQuery("SELECT count(*) FROM link").use { row -> row.next(); row.getInt(1) } }
            if (count >= MOST_LINKS) return@transaction null
            db.prepareStatement("INSERT INTO link (id, secret_sha256, name, expires_ms, plan) VALUES (?, ?, ?, ?, ?)").use {
                it.setString(1, id)
                it.setString(2, hash(secret))
                it.setString(3, plan.name)
                it.setLong(4, plan.expiresMs)
                it.setString(5, json.encodeToString(plan))
                it.executeUpdate()
            }
            // Behind the #, so that it is in no log of a proxy and in no preview of a messenger.
            ShareLink(id, plan.name, plan.expiresMs, "/shared.html#$secret")
        }
    }

    fun all(nowMs: Long): List<ShareLink> = database.read { db ->
        db.prepareStatement("SELECT id, name, expires_ms FROM link WHERE expires_ms > ? ORDER BY expires_ms").use {
            it.setLong(1, nowMs)
            it.executeQuery().use { row -> buildList { while (row.next()) add(ShareLink(row.getString(1), row.getString(2), row.getLong(3))) } }
        }
    }

    fun find(secret: String, nowMs: Long): SharedPlan? = database.read { db ->
        db.prepareStatement("SELECT plan FROM link WHERE secret_sha256 = ? AND expires_ms > ?").use {
            it.setString(1, hash(secret))
            it.setLong(2, nowMs)
            it.executeQuery().use { row -> if (row.next()) json.decodeFromString<SharedPlan>(row.getString(1)) else null }
        }
    }

    fun remove(id: String) = database.transaction { db ->
        db.prepareStatement("DELETE FROM link WHERE id = ?").use { it.setString(1, id); it.executeUpdate() } > 0
    }
}
