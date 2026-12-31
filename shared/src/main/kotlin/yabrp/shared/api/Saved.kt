package yabrp.shared.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Home, Work and bookmarks, and saved trips, as the page wrote them. The newest first. */
@Serializable
data class Saved(val places: List<SavedItem> = emptyList(), val trips: List<SavedItem> = emptyList())

/**
 * [value] is a place, or for a trip the list of its places, each as the page keeps it: at least `label`, `lat` and `lon`. A place from
 * Google also has `googleMs`, and after 29 days the server takes away its position (design 9.1).
 */
@Serializable
data class SavedItem(val name: String, val value: JsonElement)

/**
 * A saved place or trip on the server. [kind] is "places" or "trips". [value] as in [SavedItem], null when it was deleted. Each change on
 * the server gives it a new [version], and [history] has the versions before, the newest last.
 */
@Serializable
data class SavedEntry(val kind: String, val name: String, val value: JsonElement?, val version: String, val history: List<String> = emptyList())

/** An entry that the phone has. [version] is the one it last got from the server. Null keeps it on the phone only, as one that the server refused. */
@Serializable
data class SavedKnown(val kind: String, val name: String, val version: String? = null)

/** A change of the phone to an entry whose version was [base] (null: none). [value] null deletes it. */
@Serializable
data class SavedChange(val kind: String, val name: String, val value: JsonElement? = null, val base: String? = null)

/** Every entry that the phone has without a change, and its changes. */
@Serializable
data class SavedSync(val known: List<SavedKnown> = emptyList(), val changes: List<SavedChange> = emptyList())

/** An entry that the server does not keep, and why. It stays on the phone only. */
@Serializable
data class SavedRefusal(val kind: String, val name: String, val reason: String)

/**
 * What the phone takes: each entry with its version, null [SavedEntry.value] for a deletion. [ask] are the entries whose version the server
 * does not know, for example after a backup went back: the phone sends them again with their value. [head] is the version of the last change.
 */
@Serializable
data class SavedSyncReply(val head: String, val entries: List<SavedEntry>, val ask: List<SavedKnown> = emptyList(), val refused: List<SavedRefusal> = emptyList())

/**
 * The rules of the join of the phone with the server, without any clock.
 *
 * 1. A change of the page on the server is always kept.
 * 2. A change of the phone to the version that the server has is kept.
 * 3. When both changed, both values stay: the phone's comes as "Name (phone)", or "Name (phone 2)" and so on when that is taken. A value
 *    that the server has under the name or one of these comes no second time. A deletion loses against a change on the other side.
 * 4. The phone takes an entry of the server only when it descends from the version that the phone has. A version that the server does not
 *    know, after a backup went back, counts as a change of both.
 */
object SavedRules {
    const val MOST_LIVE = 200
    private const val LONGEST_NAME = 60
    private const val HISTORY = 50
    const val FULL = "There are $MOST_LIVE saved places and trips. Forget some first"
    private val PHONE = Regex(" \\(phone( \\d+)?\\)$")

    /** A place from Google loses its position after 29 days, on each side by itself. Without it, it is still the same place. */
    fun same(a: JsonElement?, b: JsonElement?) = a == b || a != null && b != null && withoutGoogle(a) == withoutGoogle(b)

    private fun withoutGoogle(value: JsonElement): JsonElement = when (value) {
        is JsonArray -> JsonArray(value.map(::withoutGoogle))
        is JsonObject -> if ("googleMs" in value) JsonObject(value - setOf("lat", "lon", "placeId")) else value
        else -> value
    }

    private fun root(name: String) = generateSequence(name) { PHONE.find(it)?.let { found -> it.removeRange(found.range) } }.last()

    /** A copy cuts a long name, so two names belong together when their beginning is the same. */
    private fun family(name: String) = root(name).take(LONGEST_NAME - " (phone 999)".length)

    class Merged(val changed: List<SavedEntry>, val refused: List<SavedRefusal>, val reply: SavedSyncReply)

    /** [sync] on [book], with a new version from [version] for each change. [problem] says why a value cannot be kept, or null. */
    fun merge(book: Map<Pair<String, String>, SavedEntry>, sync: SavedSync, version: () -> String, head: String, problem: (SavedChange) -> String?): Merged {
        val now = book.toMutableMap()
        val changed = LinkedHashMap<Pair<String, String>, SavedEntry>()
        val refused = mutableListOf<SavedRefusal>()
        var last = head
        fun write(kind: String, name: String, value: JsonElement?) {
            val old = now[kind to name]
            val new = SavedEntry(kind, name, value, version(), old?.let { (it.history + it.version).takeLast(HISTORY) }.orEmpty())
            now[kind to name] = new
            changed[kind to name] = new
            last = new.version
        }
        fun full() = now.values.count { it.value != null } >= MOST_LIVE
        for (change in sync.changes) {
            val key = change.kind to change.name
            val row = now[key]
            val same = row != null && row.version == change.base
            val value = change.value
            if (value == null) {
                if (same && row?.value != null) write(change.kind, change.name, null)
                continue
            }
            problem(change)?.let { refused += SavedRefusal(change.kind, change.name, it); continue }
            // "Home (phone)" belongs to Home. Its copies are "Home (phone 2)" and so on, never "Home (phone) (phone)".
            val root = root(change.name)
            val copies = (1..now.size + 1).map { n -> " (phone${if (n == 1) "" else " $n"})".let { tail -> root.take(LONGEST_NAME - tail.length) + tail } }
            val twins = now.values.filter { it.kind == change.kind && same(it.value, value) && it.name != change.name && family(it.name) == family(change.name) }
            val target = when {
                same(row?.value, value) -> null
                // The phone's own entry gets the value, and a copy of it elsewhere goes: it is here now.
                same -> change.name
                // The server has this value already under a name of this family, for example from a join whose answer got lost, or from another phone.
                twins.isNotEmpty() -> null
                row?.value == null -> change.name
                else -> copies.first { now[change.kind to it]?.value == null }
            }
            when {
                target == null -> {}
                now[change.kind to target]?.value == null && full() -> refused += SavedRefusal(change.kind, change.name, FULL)
                else -> {
                    write(change.kind, target, value)
                    if (target == change.name) twins.forEach { write(it.kind, it.name, null) }
                }
            }
        }
        // The phone takes what it sent, what it lacks, and what changed after its version. It sends again what the server does not know.
        val sent = sync.changes.map { it.kind to it.name }.toSet()
        val has = sync.known.associateBy { it.kind to it.name }
        val entries = mutableListOf<SavedEntry>()
        val ask = mutableListOf<SavedKnown>()
        for ((key, row) in now) {
            val known = has[key]
            when {
                key in sent || known == null -> if (row.value != null || key in sent) entries += row
                known.version == null || known.version == row.version -> {}
                known.version in row.history -> entries += row
                else -> ask += known
            }
        }
        // An entry of the phone that the server does not have at all.
        for ((key, known) in has) if (key !in now && known.version != null) ask += known
        // A change that the server has no entry for: its value is under another name already, or it deleted what the server never had.
        for (change in sync.changes) if ((change.kind to change.name) !in now) entries += SavedEntry(change.kind, change.name, null, "")
        return Merged(changed.values.toList(), refused, SavedSyncReply(last, entries.map { it.copy(history = emptyList()) }, ask, refused))
    }
}
