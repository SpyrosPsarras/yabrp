package yabrp.android

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import yabrp.shared.api.SavedChange
import yabrp.shared.api.SavedSyncReply

/** What the phone knows of the join of its saved places and trips with those of a server, by the rules of SavedRules. */
@Serializable
data class SavedJoin(
    /** The store of the server and its stamp after the last join. Another store or a lower stamp is a new or reset server, which gets everything again. */
    val store: String? = null,
    val stamp: Long = 0,
    /** When the phone last changed each entry, by [savedKey], also a deletion. An entry from before has no time, which is old. */
    val times: Map<String, Long> = emptyMap(),
    /** Changed on the phone and not yet on the server. */
    val waiting: Set<String> = emptySet(),
)

fun savedKey(kind: String, name: String) = "$kind/$name"

/** At most [most] characters, with … when it is cut. The server keeps names of 60. */
fun cut(text: String, most: Int) = if (text.length > most) text.take(most - 1) + "…" else text

/** A place as the page keeps it. A time to leave belongs to one day, and stays on the phone. Free plugs and places nearby are of one moment. */
fun Place.saved(): JsonElement = json.encodeToJsonElement(Place.serializer(), copy(wish = wish.copy(leaveAt = null), charger = charger?.copy(now = null, near = emptyList())))

/** A place of the page or of the phone. The page knows only the ID of a charger, and writes the time to leave as text, which the phone leaves out. */
fun JsonElement.place(): Place? = runCatching {
    val all = jsonObject.toMutableMap()
    val label = (all["label"] as? JsonPrimitive)?.content ?: return null
    (all["charger"] as? JsonObject)?.takeIf { "plug" !in it }?.let { charger ->
        all["charger"] = buildJsonObject {
            put("id", charger["id"] ?: return null)
            put("name", label)
            put("network", JsonNull)
            put("plug", "CCS2")
            put("powerKw", 0.0)
            put("attribution", "")
            put("powerKnown", false)
        }
    }
    (all["wish"] as? JsonObject)?.let { wish -> all["wish"] = JsonObject(wish - "leaveAt") }
    json.decodeFromJsonElement(Place.serializer(), JsonObject(all))
}.getOrNull()

private fun SavedTrip.saved(): JsonElement = JsonArray(stops.map { it?.saved() ?: JsonNull })

/** The entries to send: all of them for a [fresh] join, otherwise those that wait, with the deletions. */
fun outgoing(state: AppState, join: SavedJoin, fresh: Boolean): List<SavedChange> {
    fun time(kind: String, name: String) = join.times[savedKey(kind, name)] ?: 0
    val live = state.places.map { (name, place) -> SavedChange("places", name, place.saved(), time("places", name)) } +
        state.trips.map { SavedChange("trips", it.name, it.saved(), time("trips", it.name)) }
    if (fresh) return live
    val keys = live.map { savedKey(it.kind, it.name) }.toSet()
    val gone = (join.waiting - keys).map { key -> SavedChange(key.substringBefore('/'), key.substringAfter('/'), null, join.times[key] ?: 0) }
    return live.filter { savedKey(it.kind, it.name) in join.waiting } + gone
}

/**
 * The answer of the server in the places and trips of [state]. An entry that the phone changed again meanwhile stays as it is, and waits.
 * A [fresh] join deletes nothing on the phone.
 */
fun taking(state: AppState, join: SavedJoin, reply: SavedSyncReply, sent: List<SavedChange>, fresh: Boolean): Pair<AppState, SavedJoin> {
    var places = state.places
    var trips = state.trips
    val times = join.times.toMutableMap()
    val live = state.places.keys.map { savedKey("places", it) } + state.trips.map { savedKey("trips", it.name) }
    // Still to send: what changed during the call. A deletion from before the first join stays on the phone only.
    val again = join.waiting.filter { key -> sent.none { savedKey(it.kind, it.name) == key && it.changedMs == (join.times[key] ?: 0) } && (!fresh || key in live) }.toSet()
    for (change in reply.changes) {
        val key = savedKey(change.kind, change.name)
        if (key in again || fresh && change.value == null) continue
        val value = change.value
        when (change.kind) {
            "places" -> places = if (value == null) places - change.name else value.place()?.let { places + (change.name to it) } ?: places
            "trips" -> trips = if (value == null) trips.filter { it.name != change.name } else runCatching { value.jsonArray.map { it.takeIf { stop -> stop != JsonNull }?.place() } }.getOrNull()
                ?.let { stops -> trips.find { it.name == change.name }?.let { old -> trips.map { if (it === old) SavedTrip(change.name, stops) else it } } ?: (listOf(SavedTrip(change.name, stops)) + trips) } ?: trips
        }
        times[key] = change.changedMs
    }
    val refused = sent.filter { it.name in reply.refused }.map { savedKey(it.kind, it.name) }
    return state.copy(places = places, trips = trips) to SavedJoin(reply.store, reply.stamp, times, again - refused.toSet())
}
