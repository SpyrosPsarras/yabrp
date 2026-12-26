package yabrp.server.planner

import java.time.Instant

data class LatLon(val lat: Double, val lon: Double)

/** One road step as the route source reports it. The time is without traffic. */
data class RouteStep(
    val distanceM: Double,
    val staticDurationS: Double,
    val points: List<LatLon>,
    val ferry: Boolean = false,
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
)

data class Weather(
    val temperatureC: Double,
    /** At the height of the car. */
    val windMs: Double,
    /** Where the wind comes from, 0 is north, 90 is east. */
    val windFromDeg: Double,
    val rainMmPerHour: Double,
)

enum class Plug { TYPE2, CCS2, CHADEMO, OTHER }

data class Connector(val plug: Plug, val powerKw: Double, val count: Int?)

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
)

/** The outside world, as the planner sees it. */
interface RouteSource {
    /** What a plan must show when it used this source. Null when there is nothing to credit. */
    val credit: String? get() = null

    /** The waypoints are origin, stops in order, destination. Returns one leg per pair. */
    suspend fun route(waypoints: List<LatLon>, options: RouteOptions = RouteOptions()): Route
}

interface ElevationSource {
    val credit: String? get() = null

    /** Metres above sea level, one value per point, in the same order. */
    suspend fun elevations(points: List<LatLon>): List<Double>
}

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
