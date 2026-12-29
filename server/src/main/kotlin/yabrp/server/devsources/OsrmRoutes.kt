package yabrp.server.devsources

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.google.SOURCE_UNAVAILABLE
import yabrp.server.google.orFail
import yabrp.server.planner.FerryGuess
import yabrp.server.planner.FerryLine
import yabrp.server.planner.LatLon
import yabrp.server.planner.Landing
import yabrp.server.planner.Pace
import yabrp.server.planner.Passing
import yabrp.server.planner.RoadDetour
import yabrp.server.planner.part
import yabrp.server.planner.Route
import yabrp.server.planner.RouteLeg
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.RouteStep
import yabrp.server.planner.SourceException
import yabrp.server.planner.headingDeg
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.nearest
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

private const val NAME = "The road server"
private const val PUBLIC = "https://routing.openstreetmap.de/routed-car"

/** OSRM moves a place to the nearest road, however far that is. Beyond this it is not the place the user meant. */
private const val MAX_SNAP_M = 5_000
private const val WRONG_ROAD_M = 60.0

/**
 * The server's profile drives at 80% of the speed limit (speed_reduction in its car.lua), 88 km/h on a 110 km/h motorway.
 * That hides a quarter of the energy there. With this factor the car drives at 94% of the limit.
 */
// shortcut: one factor for all roads, an estimate. Google has real speeds.
private const val TIME_FACTOR = 0.85

/** The same 80%, so that this gives the limit itself. The energy counts with the limit, and only the arrival with [TIME_FACTOR]. */
private const val LIMIT_FACTOR = 0.8
private const val PIECE_M = 150.0

/** No ship is closer to a road for long, and hardly any car on land is further away. */
private const val ON_WATER_M = 400.0

/** Ships sail around islands, so the way over a place beside the line may be this much longer. */
private const val BESIDE_LINE = 1.1
private const val BESIDE_LINE_M = 2_000.0

/** The course of a ferry on the map is close to the real one. */
private const val BESIDE_COURSE_M = 1_500.0

/** A port of OSRM and one of this list are the same within this. */
private const val SAME_PORT_M = 10_000

/**
 * [boarding] is how long before the departure the car has to be there. [around] is a place on the way without it, for the ferries that
 * OSRM takes by itself.
 */
private class Ferry(val name: String, val from: LatLon, val to: LatLon, val crossing: Int, val boarding: Int, val around: LatLon? = null) {
    val seconds get() = (crossing + boarding) * 60.0

    fun back() = Ferry(name, to, from, crossing, boarding, around)

    fun isAt(place: LatLon) = distanceM(place, from) < SAME_PORT_M || distanceM(place, to) < SAME_PORT_M
}

/**
 * Car ferries between Norway, Sweden, Denmark and Germany that ran in December 2026. OSRM leaves most of them out or gives them the
 * speed of a rowing boat. The operators' own sites have each line. The boarding times of Color Line and Scandlines are theirs, the others
 * are estimates. The crossing times of Kristiansand and Trelleborg are those of OpenStreetMap.
 * Not Langesund - Hirtshals: Fjord Line moved it to Kristiansand in 2023. Not Halmstad - Grenaa: Stena Line closed it in 2026.
 */
private val ferries = listOf(
    Ferry("Larvik - Hirtshals", LatLon(59.04, 10.05), LatLon(57.59, 9.97), 225, 60),
    Ferry("Kristiansand - Hirtshals", LatLon(58.14, 7.99), LatLon(57.59, 9.97), 195, 60),
    Ferry("Sandefjord - Strömstad", LatLon(59.12, 10.23), LatLon(58.94, 11.17), 150, 30),
    Ferry("Moss - Horten", LatLon(59.43, 10.65), LatLon(59.42, 10.49), 35, 15),
    Ferry("Gothenburg - Frederikshavn", LatLon(57.70, 11.94), LatLon(57.44, 10.54), 210, 45),
    Ferry("Helsingborg - Helsingør", LatLon(56.04, 12.69), LatLon(56.03, 12.62), 20, 15, around = LatLon(55.57, 12.85)),
    Ferry("Trelleborg - Rostock", LatLon(55.37, 13.16), LatLon(54.15, 12.10), 360, 60),
    Ferry("Trelleborg - Travemünde", LatLon(55.37, 13.16), LatLon(53.94, 10.86), 510, 60),
    Ferry("Gedser - Rostock", LatLon(54.57, 11.93), LatLon(54.15, 12.10), 120, 15),
    Ferry("Rødby - Puttgarden", LatLon(54.65, 11.35), LatLon(54.50, 11.23), 45, 15, around = LatLon(55.50, 9.47)),
)

/**
 * Roads from an [own] OSRM server or the one of FOSSGIS, without traffic. Data © OpenStreetMap contributors, ODbL.
 * The terms of FOSSGIS: a user agent that names the application, and for requests of people 10 a minute on average, for all users of
 * the application together. One household stays below that, all of them together may not.
 * https://fossgis.de/arbeitsgruppen/osm-server/nutzungsbedingungen/
 */
class OsrmRoutes(
    http: HttpClient,
    cache: Path? = null,
    own: String? = null,
    /** The ferries near a place, from the map. The sea lines of this file count too. */
    private val ferryLines: suspend (LatLon) -> List<FerryLine> = { emptyList() },
) : RouteSource {
    override val credit = "Roads: © OpenStreetMap contributors, ODbL 1.0, https://www.openstreetmap.org/copyright. " +
        "Report a mistake on https://www.openstreetmap.org/fixthemap. Routing: OSRM${if (own == null) " server of FOSSGIS" else ""}"
    private val url = own?.trimEnd('/') ?: PUBLIC
    private val server = if (own != null) PublicServer(NAME, http, null) else PublicServer(NAME, http, Pace(limit = 1, window = 1_100.milliseconds), cache, Pace(limit = 100, window = 10.minutes))

    override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
        require(waypoints.size >= 2) { "A route needs an origin and a destination" }
        if (options.avoidTolls || options.avoidHighways) {
            throw SourceException(SOURCE_UNAVAILABLE, "$NAME cannot avoid tolls or motorways. Switch these options off")
        }
        if (options.ferry != null) return withFerry(waypoints, options.ferry, options.headingDeg)
        val road = ask(waypoints, options.headingDeg)
        return if (options.avoidFerries) withoutFerries(waypoints, road, options.headingDeg) else road
    }

    override suspend fun others(from: LatLon, to: LatLon): List<Route> {
        val reply = server.get("$url/route/v1/driving/${from.lon},${from.lat};${to.lon},${to.lat}?overview=false&steps=true&geometries=polyline&alternatives=2")
        return orFail(NAME) { read(reply).drop(1) }
    }

    // shortcut: one ferry for the whole trip, so not out and back.
    override suspend fun ferries(waypoints: List<LatLon>): List<FerryGuess> {
        // One request for the roads between all stops and ports.
        val places = waypoints + ferries.flatMap { listOf(it.from, it.to) }
        val reply = server.get(
            "$url/table/v1/driving/${places.joinToString(";") { "${it.lon},${it.lat}" }}?annotations=duration,distance",
        )
        return orFail(NAME) {
            fun table(name: String) = reply.getValue(name).jsonArray.map { row -> row.jsonArray.map { it.jsonPrimitive.doubleOrNull ?: 1e9 } }
            val (seconds, metres) = table("durations") to table("distances")
            fun List<List<Double>>.trip() = (1..waypoints.lastIndex).sumOf { this[it - 1][it] }
            val offMap = reply["destinations"]?.jsonArray.orEmpty().map { metres(it.jsonObject) > MAX_SNAP_M }
            ferries.mapIndexedNotNull { index, ferry ->
                val port = waypoints.size + 2 * index
                // An own server may have a smaller map.
                if (offMap.getOrElse(port) { false } || offMap.getOrElse(port + 1) { false }) return@mapIndexedNotNull null
                val (leg, from, to) = (1..waypoints.lastIndex).flatMap { listOf(Triple(it, port, port + 1), Triple(it, port + 1, port)) }
                    .minBy { (leg, from, to) -> seconds[leg - 1][from] + seconds[to][leg] - seconds[leg - 1][leg] }
                fun List<List<Double>>.with() = trip() + this[leg - 1][from] + this[to][leg] - this[leg - 1][leg]
                FerryGuess(ferry.name, metres.with(), seconds.with() * TIME_FACTOR + ferry.seconds)
            }.sortedBy { it.seconds }
        }
    }

    /** OSRM moves a place on the water to the nearest road, which can be on an island or behind the ship. */
    override suspend fun landing(here: LatLon, headingDeg: Double?, next: LatLon): Landing? {
        class Way(val name: String, val from: LatLon, val to: LatLon, val seconds: Double)
        val seas = ferries.filter { distanceM(it.from, here) + distanceM(here, it.to) < BESIDE_LINE * distanceM(it.from, it.to) + BESIDE_LINE_M }
            .map { Way(it.name, it.from, it.to, it.crossing * 60.0) }
        val mapped = ferryLines(here).filter { it.line.size > 1 && it.line.nearest(here).distanceM < BESIDE_COURSE_M }.map { Way(it.name, it.line.first(), it.line.last(), it.seconds) }
        val ways = (mapped + seas).flatMap { listOf(it, Way(it.name, it.to, it.from, it.seconds)) }
        if (ways.isEmpty()) return null
        val reply = server.get("$url/nearest/v1/driving/${here.lon},${here.lat}?number=1")
        val toRoad = orFail(NAME) { metres(reply.getValue("waypoints").jsonArray.first().jsonObject) }
        if (toRoad < ON_WATER_M) return null
        fun off(ferry: Way) = if (headingDeg == null) distanceM(ferry.to, next) else abs((headingDeg(here, ferry.to) - headingDeg + 540).mod(360.0) - 180)
        return ways.minBy(::off).let { ferry ->
            val left = distanceM(here, ferry.to)
            Landing(ferry.name, ferry.to, ferry.seconds * left / (left + distanceM(ferry.from, here)))
        }
    }

    override val knowsDetours get() = true

    /** One road through all of them. The table service would fit better, but the public server answers it only every 10 seconds. */
    override suspend fun detours(places: List<Passing>): List<RoadDetour> {
        val points = places.flatMap { listOf(it.before, it.place, it.after) }
        // The places overlap, so the way goes back from one to the next, and it has to turn round there.
        val reply = server.get("$url/route/v1/driving/${points.joinToString(";") { "${it.lon},${it.lat}" }}?overview=false&steps=false&continue_straight=false")
        return orFail(NAME) {
            val legs = reply.getValue("routes").jsonArray.first().jsonObject.getValue("legs").jsonArray.map { it.jsonObject }
            places.mapIndexed { i, place ->
                fun through(name: String) = legs[3 * i].getValue(name).jsonPrimitive.double + legs[3 * i + 1].getValue(name).jsonPrimitive.double
                RoadDetour(max(0.0, through("distance") - place.roadM), max(0.0, through("duration") * TIME_FACTOR - place.roadS))
            }
        }
    }

    /** The ferry goes into the leg where it saves the most road. */
    private suspend fun withFerry(waypoints: List<LatLon>, name: String, heading: Double?): Route {
        val ways = ferries.filter { it.name == name }.flatMap { listOf(it, it.back()) }
        val (crossed, ferry) = waypoints.zipWithNext().flatMapIndexed { leg, (from, to) ->
            ways.map { Triple(leg, it, distanceM(from, it.from) + distanceM(it.to, to) - distanceM(from, to)) }
        }.minBy { it.third }
        val sea = RouteStep(
            distanceM(ferry.from, ferry.to), ferry.seconds, listOf(ferry.from, ferry.to), ferry = true, name = ferry.name, boardingS = ferry.boarding * 60.0,
        )
        val legs = via(waypoints, mapOf(crossed to listOf(ferry.from, ferry.to)), heading)
        return route(legs.map { parts -> if (parts.size == 1) parts.single() else leg(parts.first().steps + sea + parts.last().steps) })
    }

    private suspend fun withoutFerries(waypoints: List<LatLon>, road: Route, heading: Double?): Route {
        fun ferryOf(leg: RouteLeg) = leg.steps.find { it.ferry }
        val around = road.legs.withIndex().mapNotNull { (index, leg) ->
            val step = ferryOf(leg) ?: return@mapNotNull null
            index to listOfNotNull(ferries.find { ferry -> ferry.around != null && ferry.isAt(step.points.first()) && ferry.isAt(step.points.last()) }?.around)
        }.toMap()
        if (around.isEmpty()) return road
        val legs = via(waypoints, around, heading).map { parts -> leg(parts.flatMap { it.steps }) }
        if (legs.any { ferryOf(it) != null }) throw SourceException(SOURCE_UNAVAILABLE, "$NAME knows no way without a ferry. Allow ferries")
        return route(legs)
    }

    /** The legs between the waypoints, each in parts when it has to pass other places. */
    private suspend fun via(waypoints: List<LatLon>, places: Map<Int, List<LatLon>>, heading: Double?): List<List<RouteLeg>> {
        val legs = ask(waypoints.flatMapIndexed { index, point -> listOf(point) + places[index].orEmpty() }, heading).legs.iterator()
        return List(waypoints.size - 1) { index -> List(1 + places[index].orEmpty().size) { legs.next() } }
    }

    /** With [heading], the car starts in that direction and not with a U-turn. */
    private suspend fun ask(waypoints: List<LatLon>, heading: Double?): Route {
        if (heading == null) return ask(waypoints, "")
        val road = try {
            ask(waypoints, "&bearings=${heading.roundToInt().mod(360)},45" + ";".repeat(waypoints.size - 1))
        } catch (e: SourceException) {
            if (e.code != "GOOGLE_NO_ROUTE") throw e
            null
        }
        // It takes a far road when no near one goes that way.
        return road?.takeIf { distanceM(it.points.first(), waypoints.first()) < WRONG_ROAD_M } ?: ask(waypoints, "")
    }

    private suspend fun ask(waypoints: List<LatLon>, direction: String): Route {
        val places = waypoints.joinToString(";") { "${it.lon},${it.lat}" }
        // The car stops at each waypoint, so it can turn round there.
        val reply = server.get(
            "$url/route/v1/driving/$places?overview=false&steps=true&geometries=polyline&annotations=duration,distance&continue_straight=false$direction",
        )
        return orFail(NAME) { read(reply).first() }
    }

    /** The best road first. */
    private fun read(reply: JsonObject): List<Route> {
        val code = reply.getValue("code").jsonPrimitive.content
        val offRoad = reply["waypoints"]?.jsonArray.orEmpty().any { metres(it.jsonObject) > MAX_SNAP_M }
        if (code == "NoRoute" || code == "NoSegment" || offRoad) {
            throw SourceException("GOOGLE_NO_ROUTE", "$NAME found no road between these places")
        }
        return reply.getValue("routes").jsonArray.map { road -> route(road.jsonObject.getValue("legs").jsonArray.map { leg(it.jsonObject) }) }
    }

    private fun route(legs: List<RouteLeg>): Route {
        val points = legs.flatMap { it.steps }.flatMap { it.points }
        return Route(points.filterIndexed { index, point -> index == 0 || point != points[index - 1] }, legs)
    }

    private fun leg(steps: List<RouteStep>): RouteLeg {
        val seconds = steps.sumOf { it.staticDurationS }
        return RouteLeg(steps.sumOf { it.distanceM }, seconds, seconds, steps)
    }

    private fun leg(leg: JsonObject): RouteLeg {
        val limits = leg["annotation"]?.jsonObject?.let(::limits)
        var passed = 0.0
        val steps = leg.getValue("steps").jsonArray.map { it.jsonObject }.filter { metres(it) > 0 }.let { all -> all.mapIndexed { i, step -> step to all.getOrNull(i + 1) } }.map { (step, after) ->
            val from = passed
            passed += metres(step)
            val ferry = step.getValue("mode").jsonPrimitive.content == "ferry"
            val line = decodePolyline(step.getValue("geometry").jsonPrimitive.content)
            RouteStep(metres(step), step.getValue("duration").jsonPrimitive.double * if (ferry) 1.0 else TIME_FACTOR, line, ferry, step["name"]?.jsonPrimitive?.content?.takeIf { ferry && it.isNotEmpty() }, turn = turn(step, after), road = roadNumber(step), pace = if (ferry) null else limits?.part(from, passed))
        }
        val seconds = steps.sumOf { it.staticDurationS }
        return RouteLeg(metres(leg), seconds, seconds, steps)
    }

    /** The speed limits of a leg. The server rounds each few metres to 0.1 s, so it takes pieces of at least [PIECE_M]. */
    private fun limits(annotation: JsonObject): Pace {
        val metres = annotation.getValue("distance").jsonArray.map { it.jsonPrimitive.double }
        val seconds = annotation.getValue("duration").jsonArray.map { it.jsonPrimitive.double }
        val (ends, times) = mutableListOf<Double>() to mutableListOf<Double>()
        var along = 0.0
        var time = 0.0
        for (i in metres.indices) {
            along += metres[i]
            time += seconds[i] * LIMIT_FACTOR
            if (i == metres.lastIndex || along - (ends.lastOrNull() ?: 0.0) >= PIECE_M) {
                ends += along
                times += time
            }
        }
        return Pace(ends.toDoubleArray(), times.toDoubleArray())
    }

    private fun metres(part: JsonObject) = part.getValue("distance").jsonPrimitive.double
}
