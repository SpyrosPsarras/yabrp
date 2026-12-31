package yabrp.server.plans

import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import org.slf4j.LoggerFactory
import yabrp.server.db.Database
import yabrp.shared.api.Saved
import yabrp.shared.api.SavedChange
import yabrp.shared.api.SavedEntry
import yabrp.shared.api.SavedItem
import yabrp.shared.api.SavedRules
import yabrp.shared.api.SavedSync
import yabrp.shared.api.SavedSyncReply
import java.security.SecureRandom
import java.sql.Connection
import java.sql.SQLException
import kotlin.time.Duration

/** A position from Google may stay for 29 days (design 9.1). */
private const val GOOGLE_KEEP_MS = 29 * 86_400_000L
private const val MOST_CHARACTERS = 32_000

private val log = LoggerFactory.getLogger("yabrp.server.saved")

enum class SavedKind { PLACES, TRIPS }

/** Home, Work, bookmarks and trips of the user, by name, from the page and the app, with the rules of [SavedRules]. Blocks the thread. */
// shortcut: one user per server, as CarSettingsStore. Give each account its own when there are accounts (I8).
// shortcut: deletions stay for ever. Each is a row of a name, so only somebody who deletes thousands needs a limit.
class SavedPlaces(private val database: Database, private val clock: () -> Long) {
    /** What the page shows, without the deletions. */
    fun all(): Saved {
        forgetGoogle()
        val items = database.read { db -> rows(db, "WHERE deleted = 0 ORDER BY rowid DESC") }
        fun of(kind: SavedKind) = items.filter { it.kind == kind.name.lowercase() }.map { SavedItem(it.name, it.value!!) }
        return Saved(of(SavedKind.PLACES), of(SavedKind.TRIPS))
    }

    /** The version of the last change, for the status. It is another after each change, and after a backup went back. */
    fun head(): String = database.read(::head)

    /** A change of the page, which is always kept. What is wrong with it, for the user, or null when it is kept. */
    fun put(kind: SavedKind, item: SavedItem): String? = database.transaction { db ->
        val key = kind.name.lowercase() to item.name
        val base = rows(db, "").find { (it.kind to it.name) == key }?.version
        merge(db, SavedSync(changes = listOf(SavedChange(key.first, key.second, item.value, base ?: "page")))).refused.firstOrNull()?.reason
    }

    /** False when there is none of this name. */
    fun forget(kind: SavedKind, name: String): Boolean = database.transaction { db ->
        val row = rows(db, "").find { it.kind == kind.name.lowercase() && it.name == name } ?: return@transaction false
        merge(db, SavedSync(changes = listOf(SavedChange(row.kind, name, null, row.version)))).changed.isNotEmpty()
    }

    /** The changes of the app, and what it takes from here. */
    fun sync(sync: SavedSync): SavedSyncReply {
        forgetGoogle()
        return database.transaction { db -> merge(db, sync).reply }
    }

    private fun merge(db: Connection, sync: SavedSync): SavedRules.Merged {
        val book = rows(db, "").associateBy { it.kind to it.name }
        val merged = SavedRules.merge(book, sync, ::newVersion, head(db), ::problem)
        for (entry in merged.changed) {
            db.prepareStatement("DELETE FROM saved WHERE kind = ? AND name = ?").use { it.setString(1, entry.kind.uppercase()); it.setString(2, entry.name); it.executeUpdate() }
            db.prepareStatement("INSERT INTO saved (kind, name, value, version, history, deleted) VALUES (?, ?, ?, ?, ?, ?)").use {
                it.setString(1, entry.kind.uppercase())
                it.setString(2, entry.name)
                it.setString(3, (entry.value ?: JsonNull).toString())
                it.setString(4, entry.version)
                it.setString(5, Json.encodeToString(entry.history))
                it.setInt(6, if (entry.value == null) 1 else 0)
                it.executeUpdate()
            }
        }
        return merged
    }

    /** [forgetGoogle] for ever. A database that fails once, for example a full disk, is asked again the next time. */
    suspend fun keepForgetting(every: Duration, forget: () -> Unit = ::forgetGoogle) {
        while (true) {
            try {
                forget()
            } catch (e: SQLException) {
                log.error("Old positions from Google are not forgotten yet", e)
            }
            delay(every)
        }
    }

    /** Takes away the positions from Google that are older than 29 days. The label stays, so the user can search for it again. */
    fun forgetGoogle() = database.transaction { db ->
        val old = db.prepareStatement("SELECT rowid, value FROM saved WHERE value LIKE '%googleMs%'").use {
            it.executeQuery().use { row -> buildList { while (row.next()) add(row.getLong(1) to Json.parseToJsonElement(row.getString(2))) } }
        }
        for ((id, value) in old) {
            val kept = withoutOld(value, clock())
            if (kept != value) db.prepareStatement("UPDATE saved SET value = ? WHERE rowid = ?").use { it.setString(1, kept.toString()); it.setLong(2, id); it.executeUpdate() }
        }
    }

    private fun rows(db: Connection, where: String) = db.prepareStatement("SELECT kind, name, value, version, history, deleted FROM saved $where").use {
        it.executeQuery().use { row ->
            buildList {
                while (row.next()) {
                    val value = if (row.getInt(6) == 1) null else Json.parseToJsonElement(row.getString(3))
                    add(SavedEntry(row.getString(1).lowercase(), row.getString(2), value, row.getString(4), Json.decodeFromString(row.getString(5))))
                }
            }
        }
    }

    private fun head(db: Connection) = db.prepareStatement("SELECT version FROM saved ORDER BY rowid DESC LIMIT 1").use { it.executeQuery().use { row -> if (row.next()) row.getString(1) else "" } }
}

private val random = SecureRandom()

private fun newVersion() = ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }

/** Why the page or the app cannot keep this, or null. A place of a trip can be without a position: the phone's own, or one from Google after 29 days. */
private fun problem(change: SavedChange): String? {
    val value = change.value ?: return null
    return when {
        change.kind !in setOf("places", "trips") -> "There is no such kind"
        change.name.isBlank() || change.name.length > 60 -> "The name must have 1 to 60 characters"
        value.toString().length > MOST_CHARACTERS -> "This is too long to keep"
        change.kind == "places" && !value.isPlace(positioned = true) -> "A place needs a label and a position"
        change.kind == "trips" && (value !is JsonArray || value.size !in 2..27 || value.any { it != JsonNull && !it.isPlace(positioned = false) }) ->
            "A trip needs 2 to 27 places"
        else -> null
    }
}

private fun JsonElement.isPlace(positioned: Boolean): Boolean {
    if (this !is JsonObject) return false
    val label = this["label"] as? JsonPrimitive
    fun number(name: String) = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
    val where = (number("lat") ?: Double.NaN) in -90.0..90.0 && (number("lon") ?: Double.NaN) in -180.0..180.0
    return label?.isString == true && (where || !positioned && "lat" !in this && "lon" !in this)
}

private fun withoutOld(value: JsonElement, nowMs: Long): JsonElement = when (value) {
    is JsonArray -> JsonArray(value.map { withoutOld(it, nowMs) })
    is JsonObject -> {
        val from = (value["googleMs"] as? JsonPrimitive)?.longOrNull
        if (from != null && nowMs - from > GOOGLE_KEEP_MS) JsonObject(value - setOf("lat", "lon", "placeId")) else value
    }
    else -> value
}
