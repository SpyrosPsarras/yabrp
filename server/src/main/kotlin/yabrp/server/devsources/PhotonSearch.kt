package yabrp.server.devsources

import io.ktor.client.HttpClient
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.google.MAX_PLACES
import yabrp.server.google.Place
import yabrp.server.google.PlaceSearch
import yabrp.server.google.orFail
import yabrp.server.planner.LatLon
import kotlin.time.Duration.Companion.milliseconds

private const val NAME = "The place search"
private const val PUBLIC = "https://photon.komoot.io"

/**
 * Place search with Photon, an [own] server or the one of Komoot. Data © OpenStreetMap contributors, ODbL.
 * The terms of Komoot: "You can use the API for your project, but please be fair - extensive usage will be throttled."
 * https://photon.komoot.io/
 */
class PhotonSearch(http: HttpClient, own: String? = null) : PlaceSearch {
    private val url = own?.trimEnd('/') ?: PUBLIC
    private val server = PublicServer(NAME, http, if (own == null) Pace(limit = 1, window = 1_100.milliseconds) else null)

    override suspend fun search(text: String): List<Place> {
        val reply = server.get("$url/api?q=${text.encodeURLParameter()}&limit=$MAX_PLACES")
        return orFail(NAME) { reply.getValue("features").jsonArray.map { place(it.jsonObject) } }
    }

    override suspend fun at(position: LatLon): Place? {
        val reply = server.get("$url/reverse?lat=${position.lat}&lon=${position.lon}")
        return orFail(NAME) { reply.getValue("features").jsonArray.firstOrNull()?.let { place(it.jsonObject) } }?.takeIf { it.address.isNotEmpty() }
    }

    private fun place(feature: JsonObject): Place {
        val properties = feature.getValue("properties").jsonObject
        fun text(vararg names: String) = names.mapNotNull { properties[it]?.jsonPrimitive?.contentOrNull }.joinToString(" ")
        val name = text("name")
        val city = if (name == text("city")) "" else text("postcode", "city")
        val (lon, lat) = feature.getValue("geometry").jsonObject.getValue("coordinates").jsonArray.map { it.jsonPrimitive.double }
        return Place(
            listOf(name, text("street", "housenumber"), city, text("country")).filter { it.isNotEmpty() }.distinct().joinToString(", "),
            LatLon(lat, lon),
            placeId = null,
            kind(text("osm_key"), text("osm_value")),
        )
    }
}

/** What sort of place, in plain words, from the tags of OpenStreetMap. */
private fun kind(key: String, value: String): String? = when {
    key == "place" -> value
    key == "highway" -> "road"
    key == "building" || value == "house" -> "address"
    key == "boundary" -> "area"
    value == "yes" || value.isEmpty() -> null
    else -> value
}?.replace('_', ' ')
