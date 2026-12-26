package yabrp.server.google

import io.ktor.client.request.get
import io.ktor.client.request.parameter
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.LatLon
import yabrp.shared.geo.encodePolyline

/** The most points that one call takes (F26). */
private const val MAX_POINTS = 512

/** Google's terms do not allow keeping these heights on disk (F1). */
class GoogleElevation(private val api: GoogleApi) : ElevationSource {
    override val credit = "Google Maps"

    override suspend fun elevations(points: List<LatLon>): List<Double> = points.chunked(MAX_POINTS).flatMap { part ->
        api.call(Sku.ELEVATION, { key ->
            get("https://maps.googleapis.com/maps/api/elevation/json") {
                parameter("locations", "enc:" + encodePolyline(part))
                parameter("key", key)
            }
        }) { reply ->
            val heights = reply.getValue("results").jsonArray.map { it.jsonObject.getValue("elevation").jsonPrimitive.double }
            heights.also { check(it.size == part.size) }
        }
    }
}
