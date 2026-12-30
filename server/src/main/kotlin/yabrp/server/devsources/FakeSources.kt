package yabrp.server.devsources

import yabrp.server.google.Place
import yabrp.server.google.PlaceSearch
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.LatLon
import yabrp.server.planner.Route
import yabrp.server.planner.RouteLeg
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.RouteStep
import yabrp.server.planner.Weather
import yabrp.server.planner.WeatherSource
import yabrp.shared.plan.Turn
import java.time.Instant
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// A made-up world for tests without a network. The same question always gets the same answer.

/** Winding roads with a point about every 250 m and a new speed about every 5 km. Traffic adds 10%. */
object FakeRoutes : RouteSource {
    private val speedsKmh = listOf(80, 110, 60, 90)

    override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
        require(waypoints.size >= 2) { "A route needs an origin and a destination" }
        val legs = waypoints.zipWithNext(::leg)
        val points = legs.flatMap { it.steps }.flatMap { it.points }
        return Route(points.filterIndexed { index, point -> index == 0 || point != points[index - 1] }, legs)
    }

    /** A few turns on each leg, for the turn card of the app: right at a quarter, left at half way, a roundabout at three quarters. */
    private val turns = listOf(
        Turn(0.0, "Turn right", "turn", "right"),
        Turn(0.0, "Turn left", "turn", "left"),
        Turn(0.0, "At the roundabout, take the 2nd exit", "roundabout", "right", exit = 2, angle = 0),
    )

    private fun leg(from: LatLon, to: LatLon): RouteLeg {
        val parts = (distanceM(from, to) / 250).toInt() + 1
        val line = List(parts + 1) { if (it == 0) from else if (it == parts) to else between(from, to, it.toDouble() / parts) }
        // A turn starts a step of its own. The speed stays that of the 5 km around it.
        val cuts = if (parts < 8) emptyMap() else turns.withIndex().associate { (i, turn) -> parts * (i + 1) / 4 to turn }
        val steps = (0 until parts step 20).flatMapIndexed { index, start ->
            val end = minOf(start + 20, parts)
            val edges = listOf(start) + cuts.keys.filter { it in start + 1 until end } + end
            edges.zipWithNext { a, b ->
                val points = line.subList(a, b + 1)
                val metres = points.zipWithNext(::distanceM).sum()
                RouteStep(metres, metres / (speedsKmh[index % speedsKmh.size] / 3.6), points, turn = if (a == 0) Turn(0.0, "Drive", "depart") else cuts[a])
            }
        }
        val seconds = steps.sumOf { it.staticDurationS }
        return RouteLeg(steps.sumOf { it.distanceM }, seconds * 1.1, seconds, steps)
    }

    /** One wide bend to the side, with small bends on it. */
    private fun between(from: LatLon, to: LatLon, share: Double): LatLon {
        val side = 0.1 * sin(PI * share) + 0.01 * sin(20 * PI * share)
        val narrow = cos(Math.toRadians(from.lat))
        val (north, east) = to.lat - from.lat to to.lon - from.lon
        return LatLon(from.lat + north * share - east * narrow * side, from.lon + east * share + north / narrow * side)
    }
}

/** Hills between 100 and 500 m, about 35 km apart. */
object FakeElevation : ElevationSource {
    override suspend fun elevations(points: List<LatLon>) = points.map { 300 + 200 * sin(it.lat * 20) * cos(it.lon * 10) }
}

object FakeWeather : WeatherSource {
    override suspend fun weather(points: List<LatLon>, times: List<Instant>) =
        points.map { Weather(temperatureC = 10.0, windMs = 3.0, windFromDeg = 270.0, rainMmPerHour = 0.0) }
}

object FakePlaces : PlaceSearch {
    private val places = listOf(
        Place("Oslo (fake)", LatLon(59.9111, 10.7528), null),
        Place("Lillehammer (fake)", LatLon(61.1151, 10.4663), null),
        Place("Trondheim (fake)", LatLon(63.4305, 10.3951), null),
        Place("Bergen (fake)", LatLon(60.3913, 5.3221), null),
        // A stop of the emulator walks (tools/walks), 3 km from the nearest charger of webtest/server.js.
        Place("Shopping centre (fake)", LatLon(63.415, 10.45), null),
    )

    override suspend fun search(text: String) = places.filter { it.address.contains(text.trim(), ignoreCase = true) }
}
