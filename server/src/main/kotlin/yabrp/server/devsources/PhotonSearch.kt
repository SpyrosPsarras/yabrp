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

private const val NAME = "The public Photon place search"

/**
 * Place search by Komoot. Data © OpenStreetMap contributors, ODbL.
 * Its terms: "You can use the API for your project, but please be fair - extensive usage will be throttled."
 * https://photon.komoot.io/
 */
class PhotonSearch(http: HttpClient) : PlaceSearch {
    private val server = PublicServer(NAME, http, Pace(limit = 1, window = 1_100.milliseconds))

    override suspend fun search(text: String): List<Place> {
        val reply = server.get("https://photon.komoot.io/api?q=${text.encodeURLParameter()}&limit=$MAX_PLACES")
        return orFail(NAME) { reply.getValue("features").jsonArray.map { place(it.jsonObject) } }
    }

    override suspend fun at(position: LatLon): Place? {
        val reply = server.get("https://photon.komoot.io/reverse?lat=${position.lat}&lon=${position.lon}")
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
        )
    }
}
