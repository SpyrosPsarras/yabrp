package yabrp.server.planner

import java.util.concurrent.ConcurrentHashMap

/**
 * The sources for the rounds of one plan that has to arrive by a time. Roads, heights and chargers do not change with the hour, so each
 * is asked once. A failed call is asked again.
 */
// shortcut: a road keeps the traffic of the first round, which matters only for Google. Ask again per round when that is too coarse.
internal class RememberedRoutes(private val source: RouteSource) : RouteSource by source {
    private val routes = ConcurrentHashMap<Pair<List<LatLon>, RouteOptions>, Route>()
    private val others = ConcurrentHashMap<Pair<LatLon, LatLon>, List<Route>>()
    private val ferries = ConcurrentHashMap<List<LatLon>, List<FerryGuess>>()
    private val detours = ConcurrentHashMap<List<Passing>, List<RoadDetour>>()

    override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route =
        (waypoints to options.copy(departure = null)).let { key -> routes[key] ?: source.route(waypoints, options).also { routes[key] = it } }

    override suspend fun others(from: LatLon, to: LatLon) = others[from to to] ?: source.others(from, to).also { others[from to to] = it }

    override suspend fun ferries(waypoints: List<LatLon>) = ferries[waypoints] ?: source.ferries(waypoints).also { ferries[waypoints] = it }

    override suspend fun detours(places: List<Passing>) = detours[places] ?: source.detours(places).also { detours[places] = it }
}

internal class RememberedHeights(private val source: ElevationSource) : ElevationSource by source {
    private val heights = ConcurrentHashMap<List<LatLon>, List<Double>>()
    private val tunnels = ConcurrentHashMap<Pair<List<LatLon>, List<Double>>, Tunnels>()

    override suspend fun elevations(points: List<LatLon>) = heights[points] ?: source.elevations(points).also { heights[points] = it }

    override suspend fun tunnels(line: List<LatLon>, along: List<Double>): Tunnels? =
        (line to along).let { key -> tunnels[key] ?: source.tunnels(line, along)?.also { tunnels[key] = it } }
}

internal class RememberedChargers(private val source: ChargerSource) : ChargerSource by source {
    private val near = ConcurrentHashMap<Pair<List<LatLon>, Double>, List<Charger>>()

    override suspend fun near(line: List<LatLon>, distanceM: Double) = (line to distanceM).let { key -> near[key] ?: source.near(line, distanceM).also { near[key] = it } }
}
