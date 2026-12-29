package yabrp.server.google

import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.planner.LatLon

/** [placeId] is Google's, other sources have none. */
data class Place(val address: String, val position: LatLon, val placeId: String?, val kind: String? = null)

const val MAX_PLACES = 5

interface PlaceSearch {
    /** At most [MAX_PLACES] places, the best match first. */
    suspend fun search(text: String): List<Place>

    /** What is at this position. Null when nothing has a name there. */
    suspend fun at(position: LatLon): Place? = null
}

/** Google's addresses may only show in a list without a map (3.1). */
class GoogleGeocoding(private val api: GoogleApi) : PlaceSearch {
    override suspend fun search(text: String): List<Place> = ask("address", text)

    override suspend fun at(position: LatLon) = ask("latlng", "${position.lat},${position.lon}").firstOrNull()

    private suspend fun ask(name: String, value: String): List<Place> = api.call(Sku.GEOCODING, { key ->
        get("https://maps.googleapis.com/maps/api/geocode/json") {
            parameter(name, value)
            parameter("key", key)
        }
    }) { reply ->
        reply.getValue("results").jsonArray.take(MAX_PLACES).map { it.jsonObject }.map { place ->
            val location = place.getValue("geometry").jsonObject.getValue("location").jsonObject
            Place(
                place.getValue("formatted_address").jsonPrimitive.content,
                LatLon(location.getValue("lat").jsonPrimitive.double, location.getValue("lng").jsonPrimitive.double),
                place.getValue("place_id").jsonPrimitive.content,
            )
        }
    }
}
