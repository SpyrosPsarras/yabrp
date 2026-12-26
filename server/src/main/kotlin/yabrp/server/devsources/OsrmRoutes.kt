package yabrp.server.devsources

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.google.SOURCE_UNAVAILABLE
import yabrp.server.google.decodePolyline
import yabrp.server.google.orFail
import yabrp.server.planner.LatLon
import yabrp.server.planner.Route
import yabrp.server.planner.RouteLeg
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.RouteStep
import yabrp.server.planner.SourceException
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

private const val NAME = "The public OSRM test server"

/** OSRM moves a place to the nearest road, however far that is. Beyond this it is not the place the user meant. */
private const val MAX_SNAP_M = 5_000

/**
 * The server's profile drives at 80% of the speed limit (speed_reduction in its car.lua), 88 km/h on a 110 km/h motorway.
 * That hides a quarter of the energy there. With this factor the car drives at 94% of the limit.
 */
// shortcut: one factor for all roads, an estimate. Google has real speeds.
private const val TIME_FACTOR = 0.85

/**
 * Roads from the OSRM server of FOSSGIS, without traffic. Data © OpenStreetMap contributors, ODbL.
 * Its policy: a user agent that names the application, one request a second, no heavy use.
 * https://fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/
 */
class OsrmRoutes(http: HttpClient, cache: Path? = null) : RouteSource {
    override val credit = "Roads: © OpenStreetMap contributors, ODbL 1.0, https://www.openstreetmap.org/copyright. Routing: OSRM server of FOSSGIS"
    private val server = PublicServer(NAME, http, Pace(limit = 1, window = 1_100.milliseconds), cache)

    override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
        require(waypoints.size >= 2) { "A route needs an origin and a destination" }
        if (options.avoidTolls || options.avoidHighways || options.avoidFerries) {
            throw SourceException(SOURCE_UNAVAILABLE, "$NAME cannot avoid tolls, motorways or ferries. Switch these options off")
        }
        val places = waypoints.joinToString(";") { "${it.lon},${it.lat}" }
        val reply = server.get(
            "https://routing.openstreetmap.de/routed-car/route/v1/driving/$places?overview=false&steps=true&geometries=polyline",
        )
        return orFail(NAME) { read(reply) }
    }

    private fun read(reply: JsonObject): Route {
        val code = reply.getValue("code").jsonPrimitive.content
        val offRoad = reply["waypoints"]?.jsonArray.orEmpty().any { metres(it.jsonObject) > MAX_SNAP_M }
        if (code == "NoRoute" || code == "NoSegment" || offRoad) {
            throw SourceException("GOOGLE_NO_ROUTE", "$NAME found no road between these places")
        }
        val legs = reply.getValue("routes").jsonArray.first().jsonObject.getValue("legs").jsonArray.map { leg(it.jsonObject) }
        val points = legs.flatMap { it.steps }.flatMap { it.points }
        return Route(points.filterIndexed { index, point -> index == 0 || point != points[index - 1] }, legs)
    }

    private fun leg(leg: JsonObject): RouteLeg {
        val steps = leg.getValue("steps").jsonArray.map { it.jsonObject }.filter { metres(it) > 0 }.map { step ->
            val ferry = step.getValue("mode").jsonPrimitive.content == "ferry"
            val line = decodePolyline(step.getValue("geometry").jsonPrimitive.content)
            RouteStep(metres(step), step.getValue("duration").jsonPrimitive.double * if (ferry) 1.0 else TIME_FACTOR, line, ferry)
        }
        val seconds = steps.sumOf { it.staticDurationS }
        return RouteLeg(metres(leg), seconds, seconds, steps)
    }

    private fun metres(part: JsonObject) = part.getValue("distance").jsonPrimitive.double
}
