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
import yabrp.shared.api.SavedKnown
import yabrp.shared.api.SavedSync
import yabrp.shared.api.SavedSyncReply

/** What the phone knows of the join of its saved places and trips with those of the server, by the rules of SavedRules. Keys are [savedKey]. */
@Serializable
data class SavedJoin(
    /** The version of the server's last change after the last join. Another one in the status is a change there. */
    val head: String? = null,
    /** The version of each entry as the phone last got it from the server. */
    val versions: Map<String, String> = emptyMap(),
    /** Each entry as the server had it, to send it back as it was: the phone does not keep every field of the page. */
    val raw: Map<String, JsonElement> = emptyMap(),
    /** Changed on the phone and not yet on the server. */
    val waiting: Set<String> = emptySet(),
    /** Refused by the server, with the reason. They stay on the phone only, until they change again. */
    val refused: Map<String, String> = emptyMap(),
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

private fun JsonElement.trip(): List<Place?>? = runCatching { jsonArray.map { stop -> if (stop == JsonNull) null else stop.place() ?: return null } }.getOrNull()

/** The phone's entries: those that changed or that the server [ask]s for with their value, the others with their version only. */
fun outgoing(state: AppState, join: SavedJoin, ask: Set<String> = emptySet()): SavedSync {
    val live = state.places.map { (name, place) -> Triple("places", name, lazy { place.saved() }) } + state.trips.map { Triple("trips", it.name, lazy { it.saved() }) }
    val known = mutableListOf<SavedKnown>()
    val changes = mutableListOf<SavedChange>()
    for ((kind, name, value) in live) {
        val key = savedKey(kind, name)
        val version = join.versions[key]
        when {
            key in join.waiting -> changes += SavedChange(kind, name, value.value, version)
            key in join.refused -> known += SavedKnown(kind, name, null)
            version == null || key in ask -> changes += SavedChange(kind, name, join.raw[key] ?: value.value, version)
            else -> known += SavedKnown(kind, name, version)
        }
    }
    val names = live.map { savedKey(it.first, it.second) }.toSet()
    // A deletion of an entry that the server never had needs nobody.
    for (key in join.waiting - names) join.versions[key]?.let { changes += SavedChange(key.substringBefore('/'), key.substringAfter('/'), null, it) }
    return SavedSync(known, changes)
}

/** The answer of the server in the places and trips of [state]. What the phone changed meanwhile ([again]) and what the server refused stay as they are. */
fun taking(state: AppState, join: SavedJoin, reply: SavedSyncReply, sent: SavedSync, again: Set<String>): Pair<AppState, SavedJoin> {
    var places = state.places
    var trips = state.trips
    val versions = join.versions.toMutableMap()
    val raw = join.raw.toMutableMap()
    val refusedNow = reply.refused.associate { savedKey(it.kind, it.name) to it.reason }
    val sentKeys = sent.changes.map { savedKey(it.kind, it.name) }.toSet()
    // A deletion that the server did not have, or that it took: the phone forgets its version.
    for (change in sent.changes) if (change.value == null) savedKey(change.kind, change.name).let { versions -= it; raw -= it }
    val taken = mutableSetOf<String>()
    for (entry in reply.entries) {
        val key = savedKey(entry.kind, entry.name)
        if (key in again || key in refusedNow) continue
        taken += key
        val value = entry.value
        if (value == null) {
            if (entry.kind == "places") places = places - entry.name else trips = trips.filter { it.name != entry.name }
            versions -= key
            raw -= key
            continue
        }
        when (entry.kind) {
            "places" -> places = places + (entry.name to (value.place() ?: continue))
            "trips" -> {
                val stops = value.trip() ?: continue
                trips = if (trips.any { it.name == entry.name }) trips.map { if (it.name == entry.name) SavedTrip(entry.name, stops) else it } else listOf(SavedTrip(entry.name, stops)) + trips
            }
            else -> continue
        }
        versions[key] = entry.version
        raw[key] = value
    }
    val refused = (join.refused - taken) + refusedNow
    val waiting = (join.waiting - sentKeys) + again - refusedNow.keys
    return state.copy(places = places, trips = trips) to SavedJoin(reply.head, versions, raw, waiting, refused)
}
