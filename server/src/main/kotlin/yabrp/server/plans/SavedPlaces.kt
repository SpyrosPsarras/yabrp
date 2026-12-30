package yabrp.server.plans

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import yabrp.server.db.Database
import java.sql.SQLException
import kotlin.time.Duration
import yabrp.shared.api.Saved
import yabrp.shared.api.SavedItem

/** A position from Google may stay for 29 days (design 9.1). */
private const val GOOGLE_KEEP_MS = 29 * 86_400_000L
private const val MOST = 200
private const val MOST_CHARACTERS = 32_000

private val log = LoggerFactory.getLogger("yabrp.server.saved")

enum class SavedKind { PLACES, TRIPS }

/** Home, Work, bookmarks and trips of the user, by name, as the page wrote them. Blocks the thread. */
// shortcut: one user per server, as CarSettingsStore. Give each account its own when there are accounts (I8).
class SavedPlaces(private val database: Database, private val clock: () -> Long) {
    fun all(): Saved {
        forgetGoogle()
        val items = database.read { db ->
            db.prepareStatement("SELECT kind, name, value FROM saved ORDER BY rowid DESC").use {
                it.executeQuery().use { row -> buildList { while (row.next()) add(row.getString(1) to SavedItem(row.getString(2), Json.parseToJsonElement(row.getString(3)))) } }
            }
        }
        return Saved(items.filter { it.first == SavedKind.PLACES.name }.map { it.second }, items.filter { it.first == SavedKind.TRIPS.name }.map { it.second })
    }

    /** The newest comes first. What is wrong with it, for the user, or null when it is kept. */
    fun put(kind: SavedKind, item: SavedItem): String? {
        val value = item.value
        val text = value.toString()
        val problem = when {
            item.name.isBlank() || item.name.length > 60 -> "The name must have 1 to 60 characters"
            text.length > MOST_CHARACTERS -> "This is too long to keep"
            kind == SavedKind.PLACES && !value.isPlace() -> "A place needs a label and a position"
            kind == SavedKind.TRIPS && (value !is JsonArray || value.size !in 2..27 || value.any { it != JsonNull && !it.isPlace() }) ->
                "A trip needs 2 to 27 places"
            else -> null
        }
        if (problem != null) return problem
        return database.transaction { db ->
            db.prepareStatement("DELETE FROM saved WHERE kind = ? AND name = ?").use { it.setString(1, kind.name); it.setString(2, item.name); it.executeUpdate() }
            val count = db.prepareStatement("SELECT count(*) FROM saved").use { it.executeQuery().use { row -> row.next(); row.getInt(1) } }
            if (count >= MOST) return@transaction "There are $MOST saved places and trips. Forget some first"
            db.prepareStatement("INSERT INTO saved (kind, name, value) VALUES (?, ?, ?)").use {
                it.setString(1, kind.name)
                it.setString(2, item.name)
                it.setString(3, text)
                it.executeUpdate()
            }
            null
        }
    }

    /** False when there is none of this name. */
    fun forget(kind: SavedKind, name: String): Boolean = database.transaction { db ->
        db.prepareStatement("DELETE FROM saved WHERE kind = ? AND name = ?").use { it.setString(1, kind.name); it.setString(2, name); it.executeUpdate() } > 0
    }

    /** [forgetGoogle] for ever. A database that fails once, for example a full disk, is asked again the next time. */
    suspend fun keepForgetting(every: Duration) {
        while (true) {
            try {
                forgetGoogle()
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
}

private fun JsonElement.isPlace(): Boolean {
    if (this !is JsonObject) return false
    val label = this["label"] as? JsonPrimitive
    fun number(name: String) = (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
    return label?.isString == true && (number("lat") ?: Double.NaN) in -90.0..90.0 && (number("lon") ?: Double.NaN) in -180.0..180.0
}

private fun withoutOld(value: JsonElement, nowMs: Long): JsonElement = when (value) {
    is JsonArray -> JsonArray(value.map { withoutOld(it, nowMs) })
    is JsonObject -> {
        val from = (value["googleMs"] as? JsonPrimitive)?.longOrNull
        if (from != null && nowMs - from > GOOGLE_KEEP_MS) JsonObject(value - setOf("lat", "lon", "placeId")) else value
    }
    else -> value
}
