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
