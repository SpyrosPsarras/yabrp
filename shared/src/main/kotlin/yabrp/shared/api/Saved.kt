package yabrp.shared.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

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
 * One saved place or trip in the join of the app with the server. [kind] is "places" or "trips". [value] as in [SavedItem], null when it
 * was deleted. [changedMs] is when its device changed it, and [stamp] grows with each change on the server.
 */
@Serializable
data class SavedChange(val kind: String, val name: String, val value: JsonElement? = null, val changedMs: Long = 0, val stamp: Long = 0)

/** What the app changed since it last had the server's [since]. With [join] it sends everything, the first time with this server. */
@Serializable
data class SavedSync(val since: Long = 0, val join: Boolean = false, val changes: List<SavedChange> = emptyList())

/** Everything that changed on the server after [SavedSync.since], with the deletions. [refused] are the names that the server does not keep. */
@Serializable
data class SavedSyncReply(val store: String, val stamp: Long, val changes: List<SavedChange>, val refused: List<String> = emptyList())

/**
 * The rules of the join, the same for the app and the page.
 *
 * 1. The newest change of an entry wins, also a deletion. A deletion stays on the server, so an older copy cannot bring the entry back.
 * 2. The first join of a phone with a server loses nothing: an entry of the phone whose name the server has with another value comes as
 *    "Name (phone)", and a deletion on the server does not hold against it.
 */
object SavedRules {
    const val MOST_LIVE = 200
    private const val LONGEST_NAME = 60

    /**
     * The entries of [book] that [sync] changes, each with the next stamp. [problem] says why a value cannot be kept, or null. A change from
     * the future counts as [nowMs].
     */
    fun merge(book: Map<Pair<String, String>, SavedChange>, sync: SavedSync, nowMs: Long, problem: (SavedChange) -> String?): Pair<List<SavedChange>, List<String>> {
        val now = book.toMutableMap()
        var stamp = book.values.maxOfOrNull { it.stamp } ?: 0
        val changed = LinkedHashMap<Pair<String, String>, SavedChange>()
        val refused = mutableListOf<String>()
        fun write(change: SavedChange) {
            val key = change.kind to change.name
            val new = change.copy(stamp = ++stamp)
            now[key] = new
            changed[key] = new
        }
        for (asked in sync.changes) {
            val change = asked.copy(changedMs = minOf(asked.changedMs, nowMs))
            val old = now[change.kind to change.name]
            if (change.value == null) {
                if (old?.value != null && change.changedMs >= old.changedMs) write(change)
                continue
            }
            val live = now.values.count { it.value != null }
            val wrong = problem(change) ?: if (old?.value == null && live >= MOST_LIVE) "There are $MOST_LIVE saved places and trips. Forget some first" else null
            when {
                wrong != null -> refused += change.name
                old?.value == null -> if (old == null || sync.join || change.changedMs >= old.changedMs) write(change)
                old.value == change.value -> {}
                sync.join -> {
                    val name = "${change.name.take(LONGEST_NAME - 8)} (phone)"
                    if (now[change.kind to name]?.value != change.value) write(change.copy(name = name))
                }
                change.changedMs >= old.changedMs -> write(change)
            }
        }
        return changed.values.toList() to refused
    }
}
