package yabrp.server.planner

import yabrp.shared.plan.Turn
import yabrp.shared.plan.PlugsNow
import java.time.Instant

typealias LatLon = yabrp.shared.geo.LatLon

/**
 * How fast the road allows a car to go, piece by piece: metres and seconds from the start of the step to the end of each piece.
 * The energy follows this speed. The time that a source gives for the step is longer, because nobody drives at the limit all the way.
 */
class Pace(val metres: DoubleArray, val seconds: DoubleArray)

/** One road step as the route source reports it. The time is without traffic. */
data class RouteStep(
    val distanceM: Double,
    val staticDurationS: Double,
    val points: List<LatLon>,
    /** A ferry or a car train. */
    val ferry: Boolean = false,
    /** Only for a ferry, when the source may show it. */
    val name: String? = null,
    /** The part of the time before a ferry leaves, when the source knows it. */
    val boardingS: Double = 0.0,
    /** What the driver does at the start of the step. Its place on the line comes later. */
    val turn: Turn? = null,
    /** The number of the road. */
    val road: String? = null,
    /** Null when the source only knows one speed for the step. */
    val pace: Pace? = null,
)

/** The road between two waypoints. [durationS] includes traffic when the source knows it. */
data class RouteLeg(
    val distanceM: Double,
    val durationS: Double,
    val staticDurationS: Double,
    val steps: List<RouteStep>,
)

data class Route(val points: List<LatLon>, val legs: List<RouteLeg>)

data class RouteOptions(
    val departure: Instant? = null,
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false,
    val avoidFerries: Boolean = false,
    /** One of [RouteSource.ferries]. The route has to take it. */
    val ferry: String? = null,
    /** The driving direction at the start, 0 is north. Null when the car stands. */
    val headingDeg: Double? = null,
)

/** A ferry that could be on the way, with the whole trip as it would be with it. */
data class FerryGuess(val name: String, val roadM: Double, val seconds: Double)

data class Weather(
    val temperatureC: Double,
    /** At the height of the car. */
    val windMs: Double,
    /** Where the wind comes from, 0 is north, 90 is east. NaN is always from ahead. */
    val windFromDeg: Double,
    val rainMmPerHour: Double,
)

enum class Plug { TYPE2, CCS2, CHADEMO, OTHER }

data class Connector(
    val plug: Plug,
    val powerKw: Double,
    val count: Int?,
    /** The official IDs of these plugs, when they are fast and the source has them. */
    val ids: List<String> = emptyList(),
    /** Which of them are free. */
    val now: PlugsNow? = null,
    /** False when the source has no power. Then [powerKw] is [ASSUMED_KW], and only a driver who picks this charger gets it. */
    val powerKnown: Boolean = true,
)

/** What a fast charger without a known power counts with. In OpenStreetMap nine of ten that say it have this or more. */
const val ASSUMED_KW = 50.0

data class Charger(
    /** Source name and source ID, for example "nobil:NOR_01234". */
    val id: String,
    val name: String,
    val position: LatLon,
    val network: String?,
    val connectors: List<Connector>,
    val source: String,
    val attribution: String,
    val updated: Instant?,
) {
    /** A plan can use it by itself. */
    val usable get() = connectors.any { it.powerKnown }
}

/** The outside world, as the planner sees it. */
interface RouteSource {
    /** What a plan must show when it used this source. Null when there is nothing to credit. */
    val credit: String? get() = null

    /** The waypoints are origin, stops in order, destination. Returns one leg per pair. */
    suspend fun route(waypoints: List<LatLon>, options: RouteOptions = RouteOptions()): Route

    /** Other good roads than the one of [route], when the source knows any. */
    suspend fun others(from: LatLon, to: LatLon): List<Route> = emptyList()

    /** The ferries that [route] leaves out by itself, best guess first. */
    suspend fun ferries(waypoints: List<LatLon>): List<FerryGuess> = emptyList()

    /** For a car on board of a ferry: where it gets off. Null on land. Without [headingDeg] the ship goes to the port nearer to [next]. */
    suspend fun landing(here: LatLon, headingDeg: Double?, next: LatLon): Landing? = null

    /** Whether [detours] works. Only for a source that takes many places in one cheap request. */
    val knowsDetours: Boolean get() = false

    /** What the road through each of the places is longer than the one past it. The places are in the order of the road. */
    suspend fun detours(places: List<Passing>): List<RoadDetour> = emptyList()
}

/** A car ferry with its course on the map, from port to port. It sails both ways. [seconds] is the crossing. */
data class FerryLine(val name: String, val line: List<LatLon>, val seconds: Double)

/** The [port] that the ship gets to in so many [seconds]. */
data class Landing(val ferry: String, val port: LatLon, val seconds: Double)

/** A place beside a road that comes from [before] and goes on to [after], [roadM] and [roadS] later. */
data class Passing(val before: LatLon, val place: LatLon, val after: LatLon, val roadM: Double, val roadS: Double)

/** There and back. */
data class RoadDetour(val distanceM: Double, val seconds: Double)

interface ElevationSource {
    val credit: String? get() = null

    /** Metres above sea level, one value per point, in the same order. */
    suspend fun elevations(points: List<LatLon>): List<Double>

    /** Where the road is not on the ground. [along] are the metres of each point. Null when nobody knows. */
    suspend fun tunnels(line: List<LatLon>, along: List<Double>): Tunnels? = null
}

/** The tunnels and bridges of a road, in metres from its start. Not [complete] when it passes a country without data. */
class Tunnels(val stretches: List<ClosedFloatingPointRange<Double>>, val complete: Boolean)

interface WeatherSource {
    val credit: String? get() = null

    /** One value per point, for the time the car passes it. */
    suspend fun weather(points: List<LatLon>, times: List<Instant>): List<Weather>
}

interface ChargerSource {
    /** Chargers within [distanceM] of the line. */
    suspend fun near(line: List<LatLon>, distanceM: Double): List<Charger>

    /** Says for the user which countries on the line have no charger data yet. Null when all have. */
    suspend fun missing(line: List<LatLon>): String? = null
}

/** A source failed. [code] is one of the error codes of design 8.6. */
class SourceException(val code: String, message: String, cause: Throwable? = null) : Exception(message, cause)
