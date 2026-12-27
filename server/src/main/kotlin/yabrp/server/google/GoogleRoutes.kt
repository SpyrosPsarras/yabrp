package yabrp.server.google

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import yabrp.server.planner.LatLon
import yabrp.server.planner.Route
import yabrp.server.planner.RouteLeg
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.RouteStep
import yabrp.server.planner.SourceException
import yabrp.shared.geo.decodePolyline
import java.time.Clock
import kotlin.math.roundToInt

/** Design 8.4 step 1. Tolls or traffic on polylines would bill Enterprise (F14). */
private val fieldMask = listOf(
    "routes.polyline.encodedPolyline",
    "routes.legs.distanceMeters",
    "routes.legs.duration",
    "routes.legs.staticDuration",
    "routes.legs.steps.distanceMeters",
    "routes.legs.steps.staticDuration",
    "routes.legs.steps.polyline.encodedPolyline",
    "routes.legs.steps.navigationInstruction.maneuver",
).joinToString(",")

/** Origin, 25 stops and destination, the most that one call takes (F5). */
private const val MAX_WAYPOINTS = 27

class GoogleRoutes(private val api: GoogleApi, private val clock: Clock = Clock.systemUTC()) : RouteSource {
    override val credit = "Google Maps"

    override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
        require(waypoints.size >= 2) { "A route needs an origin and a destination" }
        var departure = options.departure
        val parts = waypoints.windowed(MAX_WAYPOINTS, MAX_WAYPOINTS - 1, partialWindows = true).filter { it.size > 1 }.map { part ->
            part(part, options.copy(departure = departure, headingDeg = options.headingDeg.takeIf { part.first() == waypoints.first() })).also { route ->
                departure = departure?.plusSeconds(route.legs.sumOf { it.durationS }.toLong())
            }
        }
        return Route(parts.first().points + parts.drop(1).flatMap { it.points.drop(1) }, parts.flatMap { it.legs })
    }

    private suspend fun part(waypoints: List<LatLon>, options: RouteOptions): Route {
        val body = buildJsonObject {
            put("origin", waypoint(waypoints.first(), options.headingDeg))
            put("destination", waypoint(waypoints.last()))
            putJsonArray("intermediates") { waypoints.subList(1, waypoints.size - 1).forEach { add(waypoint(it)) } }
            put("travelMode", "DRIVE")
            put("routingPreference", "TRAFFIC_AWARE")
            put("polylineQuality", "HIGH_QUALITY")
            // Google refuses a departure in the past and uses the current time without one.
            options.departure?.takeIf { it > clock.instant() }?.let { put("departureTime", it.toString()) }
            putJsonObject("routeModifiers") {
                put("avoidTolls", options.avoidTolls)
                put("avoidHighways", options.avoidHighways)
                put("avoidFerries", options.avoidFerries)
            }
        }
        return api.call(Sku.ROUTES_PRO, { key ->
            post("https://routes.googleapis.com/directions/v2:computeRoutes") {
                header("X-Goog-Api-Key", key)
                header("X-Goog-FieldMask", fieldMask)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        }) { reply ->
            val route = reply["routes"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: throw SourceException("GOOGLE_NO_ROUTE", "Google found no road between these places")
            val legs = route.getValue("legs").jsonArray.map { leg(it.jsonObject) }
            check(legs.size == waypoints.size - 1)
            Route(line(route), legs)
        }
    }

    private fun waypoint(point: LatLon, headingDeg: Double? = null) = buildJsonObject {
        putJsonObject("location") {
            putJsonObject("latLng") {
                put("latitude", point.lat)
                put("longitude", point.lon)
            }
            headingDeg?.let { put("heading", it.roundToInt().mod(360)) }
        }
    }

    private fun leg(leg: JsonObject) = RouteLeg(
        distanceM = metres(leg),
        durationS = seconds(leg["duration"]),
        staticDurationS = seconds(leg["staticDuration"]),
        // A step without length has no speed.
        steps = leg["steps"]?.jsonArray.orEmpty().map { it.jsonObject }.filter { metres(it) > 0 }.map { step ->
            val maneuver = step["navigationInstruction"]?.jsonObject?.get("maneuver")?.jsonPrimitive?.content
            RouteStep(metres(step), seconds(step["staticDuration"]), line(step), maneuver == "FERRY" || maneuver == "FERRY_TRAIN")
        },
    )

    /** Google leaves out a zero. */
    private fun metres(part: JsonObject) = part["distanceMeters"]?.jsonPrimitive?.double ?: 0.0

    private fun seconds(duration: JsonElement?) = duration?.jsonPrimitive?.content?.removeSuffix("s")?.toDouble() ?: 0.0

    private fun line(part: JsonObject) =
        decodePolyline(part.getValue("polyline").jsonObject.getValue("encodedPolyline").jsonPrimitive.content)
}
