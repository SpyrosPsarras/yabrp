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
        val legs = waypoints.zipWithNext { from, to -> leg(from, to, options.avoidFerries) }
        val points = legs.flatMap { it.steps }.flatMap { it.points }
        return Route(points.filterIndexed { index, point -> index == 0 || point != points[index - 1] }, legs)
    }

    /** A few turns on each leg, for the turn card of the app: right at a quarter, left at half way, a roundabout at three quarters. */
    private val turns = listOf(
        Turn(0.0, "Turn right", "turn", "right"),
        Turn(0.0, "Turn left", "turn", "left"),
        Turn(0.0, "At the roundabout, take the 2nd exit", "roundabout", "right", exit = 2, angle = 0),
    )

    /**
     * One car ferry for the walks of the app (tools/walks), off by default: YABRP_FAKE_FERRY="lat,lon,lat,lon" are its two ports beside a
     * made-up road. A leg that passes both takes the ferry between them, and without ferries it goes round a made-up fjord there.
     */
    internal var ferry: Pair<LatLon, LatLon>? = System.getenv("YABRP_FAKE_FERRY")?.split(',')?.mapNotNull { it.trim().toDoubleOrNull() }
        ?.takeIf { it.size == 4 }?.let { (a, b, c, d) -> LatLon(a, b) to LatLon(c, d) }

    private fun leg(from: LatLon, to: LatLon, dry: Boolean = false): RouteLeg {
        val parts = (distanceM(from, to) / 250).toInt() + 1
        var line = List(parts + 1) { if (it == 0) from else if (it == parts) to else between(from, to, it.toDouble() / parts) }
        val ports = ferry?.let { (a, b) ->
            val i = line.indices.minBy { distanceM(line[it], a) }
            val j = line.indices.minBy { distanceM(line[it], b) }
            if (i != j && distanceM(line[i], a) < FERRY_NEAR_M && distanceM(line[j], b) < FERRY_NEAR_M) minOf(i, j) to maxOf(i, j) else null
        }
        if (ports != null && dry) {
            val (i, j) = ports
            line = line.mapIndexed { k, point -> if (k <= i || k >= j) point else between(from, to, k.toDouble() / parts, FJORD * sin(PI * (k - i) / (j - i))) }
        }
        if (ports == null || dry) return road(line)
        val (i, j) = ports
        val (first, last) = road(line.subList(0, i + 1)) to road(line.subList(j, line.size))
        val sea = listOf(line[i], line[j])
        val ship = RouteStep(distanceM(line[i], line[j]), FERRY_S, sea, ferry = true, name = FERRY_NAME, boardingS = FERRY_BOARDING_S)
        val steps = first.steps + ship + last.steps
        return RouteLeg(steps.sumOf { it.distanceM }, first.durationS + FERRY_S + last.durationS, steps.sumOf { it.staticDurationS }, steps)
    }

    private fun road(line: List<LatLon>): RouteLeg {
        val parts = line.size - 1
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

    /** One wide bend to the side, with small bends on it, and [more] to the side round a fjord. */
    private fun between(from: LatLon, to: LatLon, share: Double, more: Double = 0.0): LatLon {
        val side = 0.1 * sin(PI * share) + 0.01 * sin(20 * PI * share) + more
        val narrow = cos(Math.toRadians(from.lat))
        val (north, east) = to.lat - from.lat to to.lon - from.lon
        return LatLon(from.lat + north * share - east * narrow * side, from.lon + east * share + north / narrow * side)
    }
}

private const val FERRY_NEAR_M = 2_000.0
private const val FERRY_S = 1_200.0
private const val FERRY_BOARDING_S = 600.0
private const val FERRY_NAME = "Made-up ferry"

/** How far the road round the fjord goes to the side, as a share of the leg. */
private const val FJORD = 0.12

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
        // A stop to add during a drive of the walk maps, beside the road to Trondheim (fake), and not among the last places there.
        Place("Lookout (fake)", LatLon(63.422, 10.425), null),
    )

    override suspend fun search(text: String) = places.filter { it.address.contains(text.trim(), ignoreCase = true) }
}
