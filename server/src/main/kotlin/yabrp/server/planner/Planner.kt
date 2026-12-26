package yabrp.server.planner

import kotlinx.coroutines.withTimeoutOrNull
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import yabrp.shared.plan.VehicleProfile
import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaInstant

private const val CORRIDOR_M = 5000.0
private const val DETOUR_FACTOR = 1.4
private const val DETOUR_MS = 50 / 3.6

/** A charger this close to a stop is the one the user means. */
private const val SAME_PLACE_M = 100.0

/** About 512 samples per 400 km, one Elevation call. */
private const val HEIGHT_EVERY_M = 800.0
private const val NEW_ROAD_M = 50.0
private const val WEATHER_POINTS = 20

/** Origin, 25 stops and destination: the most that fit in one Routes call. */
private const val WAYPOINTS_PER_CALL = PlanRequest.MAX_USER_STOPS + 2
private const val RETRIES = 2
private const val MAX_DROP_PERCENT = 3.0
private const val ALTERNATIVES = 3
private val ALTERNATIVES_TIME = 3.seconds

/** After a verify failed, the next plan keeps this much more on roads that no verify has seen. Else it runs into the same guess again. */
private const val RESERVE_PERCENT = 3.0

/** What the advice for a gap tries. */
private const val LOW_ARRIVAL_PERCENT = 5.0
private const val LOW_SPEED_KMH = 80.0

/** Plans charge stops. Design section 8. It reads no network and no disk, only its sources. */
class Planner(
    private val routes: RouteSource,
    private val elevations: ElevationSource,
    private val weather: WeatherSource,
    private val chargers: ChargerSource,
) {
    /** [onValid] gets each valid plan at once, so a caller that stops the planning has the best one so far. */
    suspend fun plan(request: PlanRequest, vehicle: VehicleProfile, onValid: (Plan) -> Unit = {}): Plan {
        val minimum = request.preferences.minArrivalChargerPercent
        if (request.startBatteryPercent < minimum) {
            return notFound("Start battery ${percent(request.startBatteryPercent)} is below your minimum ${percent(minimum)}")
        }
        return try {
            Trip(request, vehicle).plan(onValid)
        } catch (e: SourceException) {
            Plan(PlanStatus.ERROR, code = e.code, reason = e.message)
        }
    }

    private fun notFound(reason: String) = Plan(PlanStatus.NOTFOUND, reason = reason)

    /** One run of the planner. */
    private inner class Trip(private val request: PlanRequest, private val vehicle: VehicleProfile) {
        private val preferences = request.preferences
        private val consumption = Consumption(vehicle)
        private val options = RouteOptions(
            request.departure?.toJavaInstant(),
            preferences.avoidTolls,
            preferences.avoidHighways,
            preferences.avoidFerries,
        )
        private val stops = request.stops.map { LatLon(it.lat, it.lon) }

        private lateinit var base: Road
        private lateinit var baseTrack: Track
        private lateinit var baseHeights: DoubleArray

        /** What the elevation source said, so that a retry of verify does not ask again. */
        private val asked = mutableMapOf<LatLon, Double>()
        private lateinit var forecast: List<Pair<LatLon, Weather>>
        private var weatherIncluded = false
        private lateinit var search: Search
        private lateinit var credits: List<String>

        /** What verify measured. It replaces the estimates. */
        private val verified = mutableMapOf<Pair<Node, Node>, Leg>()

        /** What a valid plan came to. */
        private inner class Checked(val choice: Choice, val visits: List<Visit>, val route: Route) {
            val cost = visits.sumOf { it.driveSeconds + it.chargeSeconds + if (it.node.plugged == null) 0.0 else search.stopCost }
        }

        suspend fun plan(onValid: (Plan) -> Unit): Plan {
            val baseRoute = routes.route(stops, options)
            val track = cut(baseRoute, preferences)
            baseTrack = track
            baseHeights = heights(track)
            loadWeather(track)
            base = track.road(consumption, baseHeights, ::weatherAt)

            val near = chargers.near(baseRoute.points, CORRIDOR_M)
            credits = (listOfNotNull(routes.credit, elevations.credit, weather.credit.takeIf { weatherIncluded }) + near.map { it.attribution }).distinct()
            val nodes = nodes(near)
            nodes.filter { it.kind != StopKind.CHARGER }.zip(request.stops)
                .firstOrNull { (node, stop) -> stop.chargeHere && node.plugged == null }
                ?.let { (node, _) -> return notFound("No charger your car can use at the stop ${node.name}") }
            search = Search(nodes, request.startBatteryPercent, preferences, ::reach, ::leg)

            var found = best()
            found.gap?.let { (from, to) ->
                val reason = chargers.missing(base.points.subList(from.index, to.index + 1))
                    ?: (noCharger(base.along[from.index], base.along[to.index]) + advice(baseRoute, near))
                return result(PlanStatus.INVALID, reason, drive(found.choice), baseRoute, estimated = true)
            }
            val note = chargers.missing(baseRoute.points)
            var bestSoFar: Checked? = null
            for (attempt in 0..RETRIES) {
                val choice = found.choice
                val estimate = drive(choice)
                val route = verify(choice)
                val real = drive(choice)
                val valid = real.all { it.valid }
                val dropped = estimate.zip(real).any { (guess, now) -> guess.arrival - now.arrival > MAX_DROP_PERCENT }
                if (valid) {
                    val checked = Checked(choice, real, route)
                    if (checked.cost < (bestSoFar?.cost ?: Double.MAX_VALUE)) {
                        bestSoFar = checked
                        onValid(result(PlanStatus.OK, null, real, route, estimated = false, note = note))
                    }
                }
                if (attempt < RETRIES && (!valid || dropped)) {
                    // First the same chargers with another charge, only then other ones.
                    val next = search.best { it.charger.id in choice.chargerIds }.takeIf { it.gap == null }
                        ?: best(RESERVE_PERCENT * (attempt + 1)).takeIf { it.gap == null }
                        ?: best()
                    if (next.gap == null) {
                        found = next
                        continue
                    }
                }
                val chosen = bestSoFar?.choice ?: choice
                val slow = chosen.nodes.any { it.plugged?.slow == true }
                val others = mutableListOf<Choice>()
                withTimeoutOrNull(ALTERNATIVES_TIME) { search.alternatives(chosen, ALTERNATIVES, others) { slow || !it.slow } }
                bestSoFar?.let { return result(PlanStatus.OK, null, it.visits, it.route, estimated = false, others, note) }
                val failing = real.indexOfFirst { !it.valid }
                val from = real.take(failing).sumOf { it.distanceM }
                return result(PlanStatus.INVALID, noCharger(from, from + real[failing].distanceM), real, route, estimated = false, others)
            }
            error("The last attempt always returns")
        }

        /** A car that can charge fast uses a slow AC socket only when it cannot get there without. */
        private suspend fun best(reserve: Double = 0.0): Found {
            val fast = search.best(reserve) { !it.slow }
            if (fast.gap == null) return fast
            val all = search.best(reserve)
            // A slow socket at the start of the same gap helps nobody.
            return if (all.gap != null && all.gap.second === fast.gap.second) fast else all
        }

        /** The last point of the base road before the battery falls below [floor]. */
        private fun reach(from: Node, battery: Double, floor: Double): Int {
            var percent = battery - from.detour.wh / vehicle.batteryWh * 100
            for (i in from.index + 1..base.points.lastIndex) {
                percent = min(100.0, percent - (base.used[i] - base.used[i - 1]) / vehicle.batteryWh * 100)
                if (percent < floor - 2 * EPSILON) return i - 1
            }
            return base.points.lastIndex
        }

        /** What would close the gap. Each is tried on the same road, so the advice always helps. */
        private suspend fun advice(route: Route, near: List<Charger>): String {
            val low = preferences.copy(
                minArrivalChargerPercent = min(preferences.minArrivalChargerPercent, LOW_ARRIVAL_PERCENT),
                minArrivalDestinationPercent = min(preferences.minArrivalDestinationPercent, LOW_ARRIVAL_PERCENT),
            )
            val works = listOf(
                "a full battery at the start" to request.copy(startBatteryPercent = 100.0),
                "a minimum arrival of ${percent(LOW_ARRIVAL_PERCENT)}" to request.copy(preferences = low),
                "charging to 100%" to request.copy(preferences = preferences.copy(maxChargePercent = 100.0)),
                "every charger power and plug" to request.copy(preferences = preferences.copy(minChargerKw = 0.0, plugs = emptySet())),
                "a top speed of ${LOW_SPEED_KMH.roundToInt()} km/h" to
                    request.copy(preferences = preferences.copy(maxSpeedKmh = min(preferences.maxSpeedKmh ?: LOW_SPEED_KMH, LOW_SPEED_KMH))),
            ).filter { (_, other) -> other != request && Trip(other, vehicle).arrives(this, route, near) }.map { it.first }
            return when (works.size) {
                0 -> ""
                1 -> ". It works with ${works.single()}"
                else -> ". It works with ${works.dropLast(1).joinToString()} or ${works.last()}"
            }
        }

        /** Whether the search finds a way with the road, heights and weather of [other]. */
        private suspend fun arrives(other: Trip, route: Route, near: List<Charger>): Boolean {
            forecast = other.forecast
            base = cut(route, preferences).road(consumption, other.baseHeights, ::weatherAt)
            search = Search(nodes(near), request.startBatteryPercent, preferences, ::reach, ::leg)
            return best().gap == null
        }

        /**
         * The road's height at each point. Only places that are not on the [known] road cost an elevation call.
         * Every leg end is a sample, because a charger can sit on a hill beside the road.
         */
        private suspend fun heights(track: Track, known: Track? = null): DoubleArray {
            val samples = mutableListOf(0)
            for (i in track.points.indices) {
                // Half a metre, because the distances are sums of fractions.
                if (track.along[i] - track.along[samples.last()] >= HEIGHT_EVERY_M - 0.5 || i in track.legEnds && i != samples.last()) samples += i
            }
            val terrain = arrayOfNulls<Double>(samples.size)
            if (known != null) {
                samples.forEachIndexed { s, i ->
                    val spot = known.points.nearest(track.points[i])
                    if (spot.distanceM <= NEW_ROAD_M) {
                        val height = baseHeights[spot.index]
                        terrain[s] = if (spot.part == 0.0) height else height + (baseHeights[spot.index + 1] - height) * spot.part
                    }
                }
            }
            val new = samples.indices.filter { terrain[it] == null && track.points[samples[it]] !in asked }.map { track.points[samples[it]] }.distinct()
            if (new.isNotEmpty()) asked += new.zip(elevations.elevations(new))
            val along = samples.map { track.along[it] }
            val road = roadHeights(along, samples.mapIndexed { s, i -> terrain[s] ?: asked.getValue(track.points[i]) })
            val all = along.indices.toList()
            return DoubleArray(track.points.size) { i -> interpolate(all, track.along[i], { along[it] }, { road[it] }) }
        }

        private suspend fun loadWeather(track: Track) {
            val last = track.points.lastIndex
            val samples = List(WEATHER_POINTS) { (it * last / (WEATHER_POINTS - 1.0)).roundToInt() }.distinct()
            val points = samples.map { track.points[it] }
            val departure = options.departure ?: Instant.now()
            forecast = try {
                points.zip(weather.weather(points, samples.map { departure.plusMillis((track.seconds[it] * 1000).toLong()) }))
                    .also { weatherIncluded = true }
            } catch (_: SourceException) {
                listOf(points.first() to Weather(15.0, 0.0, 0.0, 0.0))
            }
        }

        // shortcut: the nearest forecast in space, so a road driven twice gets one hour's weather. Upgrade for long return trips.
        private fun weatherAt(point: LatLon) = forecast.minBy { distanceM(it.first, point) }.second

        /** Origin, then for each section its chargers in order and the stop that ends it. */
        private fun nodes(near: List<Charger>): List<Node> {
            val wanted = near.mapNotNull { plug(it, preferences.minChargerKw, preferences.plugs) }
            val nodes = mutableListOf(Node(StopKind.ORIGIN, request.stops.first().label, stops.first(), 0))
            var from = 0
            base.legEnds.forEachIndexed { section, to ->
                nodes += wanted.mapNotNull { candidate(it, from, to) }.sortedBy { it.index }
                val number = section + 1
                val stop = request.stops[number]
                val kind = if (number == stops.lastIndex) StopKind.DESTINATION else StopKind.STOP
                val here = if (!stop.chargeHere) null else near
                    .filter { distanceM(it.position, stops[number]) <= SAME_PLACE_M }
                    .sortedBy { distanceM(it.position, stops[number]) }
                    .firstNotNullOfOrNull { plug(it, 0.0, emptySet()) }
                nodes += Node(kind, stop.label, stops[number], to, here)
                from = to
            }
            return nodes
        }

        /** The fastest way to charge there, or null when the car or the user rules it out. */
        private fun plug(charger: Charger, minKw: Double, wanted: Set<VehiclePlug>): Plugged? = charger.connectors
            .mapNotNull { connector ->
                val plug = VehiclePlug.entries.find { it.name == connector.plug.name } ?: return@mapNotNull null
                if (plug !in vehicle.plugs || wanted.isNotEmpty() && plug !in wanted) return@mapNotNull null
                if (connector.powerKw <= 0 || connector.powerKw < minKw) return@mapNotNull null
                plug to connector.powerKw
            }
            .maxByOrNull { (plug, kw) -> min(kw, if (plug == VehiclePlug.TYPE2) vehicle.acKw else vehicle.dcKw) }
            ?.let { (plug, kw) -> Plugged(charger, plug, kw, Charging(vehicle, plug, kw)) }

        private fun candidate(plugged: Plugged, from: Int, to: Int): Node? {
            val charger = plugged.charger
            val spot = base.points.nearest(charger.position, from, to)
            if (spot.distanceM > CORRIDOR_M) return null
            val distance = spot.distanceM * DETOUR_FACTOR
            val seconds = distance / DETOUR_MS
            // Nobody knows the direction yet, so no wind.
            val wh = consumption.segmentWh(distance, seconds, 0.0, 0.0, weatherAt(charger.position).copy(windMs = 0.0))
            val index = if (spot.part >= 0.5) spot.index + 1 else spot.index
            return Node(StopKind.CHARGER, charger.name, charger.position, index, plugged, Detour(distance, seconds, wh))
        }

        private fun leg(from: Node, to: Node) = verified[from to to]
            ?: Leg(base, from.index, to.index, vehicle.batteryWh, from.detour, to.detour)

        /** Asks for the real road through the chosen stops and keeps its legs. */
        private suspend fun verify(choice: Choice): Route {
            val parts = choice.nodes.map { it.position }
                .windowed(WAYPOINTS_PER_CALL, WAYPOINTS_PER_CALL - 1, partialWindows = true)
                .filter { it.size > 1 }
                .map { routes.route(it, options) }
            val route = Route(parts.flatMap { it.points }, parts.flatMap { it.legs })
            val track = cut(route, preferences)
            val road = track.road(consumption, heights(track, known = baseTrack), ::weatherAt)
            var from = 0
            choice.nodes.zipWithNext().forEachIndexed { i, pair ->
                verified[pair] = Leg(road, from, road.legEnds[i], vehicle.batteryWh, measured = true)
                from = road.legEnds[i]
            }
            return route
        }

        /** Drives the choice on the best knowledge so far. */
        private fun drive(choice: Choice): List<Visit> {
            var battery = request.startBatteryPercent
            val visits = mutableListOf(Visit(choice.nodes.first(), null, battery, battery, 0.0, true))
            for (i in 1..choice.nodes.lastIndex) {
                val node = choice.nodes[i]
                val leg = leg(choice.nodes[i - 1], node)
                val walk = leg.walk(battery)
                val arrival = max(0.0, walk.end)
                val departure = max(arrival, choice.chargeTo[i] ?: arrival)
                val seconds = if (choice.chargeTo[i] == null) 0.0 else node.plugged!!.charging.seconds(arrival, departure)
                visits += Visit(node, leg, arrival, departure, seconds, search.passes(walk, node))
                battery = departure
            }
            return visits
        }

        private fun totals(visits: List<Visit>): PlanTotals {
            val drive = visits.sumOf { it.driveSeconds } / 60
            val charge = visits.sumOf { it.chargeSeconds } / 60
            val overhead = visits.count { it.node.plugged != null } * preferences.stopOverheadMinutes
            return PlanTotals(visits.sumOf { it.distanceM }, drive, charge, drive + charge + overhead)
        }

        private fun result(
            status: PlanStatus,
            reason: String?,
            visits: List<Visit>,
            route: Route,
            estimated: Boolean,
            others: List<Choice> = emptyList(),
            note: String? = null,
        ): Plan {
            val alternatives = others.map(::drive)
            return Plan(
                status = status,
                reason = reason,
                stops = visits.map(::stop),
                totals = totals(visits),
                estimated = estimated,
                polyline = encodePolyline(route.points),
                battery = battery(visits),
                alternatives = alternatives.map { PlanAlternative(it.map(::stop), totals(it)) },
                weatherIncluded = weatherIncluded,
                sources = credits,
                note = note,
            )
        }

        private fun battery(visits: List<Visit>): List<BatteryPoint> {
            val line = mutableListOf(BatteryPoint(0.0, request.startBatteryPercent))
            var passed = 0.0
            for ((before, visit) in visits.zipWithNext()) {
                visit.leg!!.battery(before.departure) { distance, percent -> line += BatteryPoint(passed + distance, max(0.0, percent)) }
                passed += visit.distanceM
            }
            return line
        }

        private fun stop(visit: Visit): PlanStop {
            val node = visit.node
            return PlanStop(
                kind = node.kind,
                name = node.name,
                lat = node.position.lat,
                lon = node.position.lon,
                distanceM = visit.distanceM,
                driveMinutes = visit.driveSeconds / 60,
                arrivalPercent = visit.arrival.takeIf { node.kind != StopKind.ORIGIN },
                departurePercent = visit.departure.takeIf { node.kind != StopKind.DESTINATION },
                chargeMinutes = visit.chargeSeconds / 60,
                validStep = visit.valid,
                charger = node.plugged?.let {
                    PlanCharger(it.charger.id, it.charger.name, it.charger.network, it.plug, it.powerKw, it.charger.attribution)
                },
            )
        }
    }

    /** A stop as the car lives it. [leg] is the drive to it, null at the origin. */
    private class Visit(
        val node: Node,
        val leg: Leg?,
        val arrival: Double,
        val departure: Double,
        val chargeSeconds: Double,
        val valid: Boolean,
    ) {
        val distanceM get() = leg?.distanceM ?: 0.0
        val driveSeconds get() = leg?.seconds ?: 0.0
    }
}

private fun noCharger(fromM: Double, toM: Double) =
    "No charger within range between km ${(fromM / 1000).roundToInt()} and ${(toM / 1000).roundToInt()}"

private fun percent(value: Double) = "${value.toBigDecimal().setScale(1, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()}%"
