package yabrp.server.planner

import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.geo.nearest
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.Correction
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
import kotlin.time.toJavaInstant

private const val CORRIDOR_M = 5000.0
private const val DETOUR_FACTOR = 1.4
private const val DETOUR_MS = 50 / 3.6

/** A charger this close to a stop is the one the user means. */
private const val SAME_PLACE_M = 100.0

/** About 512 samples per 400 km, one Elevation call. */
private const val HEIGHT_EVERY_M = 800.0
private const val NEW_ROAD_M = 50.0

/** Origin, 25 stops and destination: the most that fit in one Routes call. */
private const val WAYPOINTS_PER_CALL = PlanRequest.MAX_USER_STOPS + 2
private const val RETRIES = 2
private const val MAX_DROP_PERCENT = 3.0
private const val ALTERNATIVES = 3

/** A car on its way may go this low to its first charger, when nothing else is in reach. */
private const val EMERGENCY_PERCENT = 3.0

/** A plan for the rest of a trip. [road] is the road of the plan before, whose heights are known. */
class Replan(val correction: Correction, val road: Drive?)

/** [drive] is null when the plan has no checked road. */
class Planned(val plan: Plan, val drive: Drive?)

/** Plans charge stops. Design section 8. It reads no network and no disk, only its sources. */
class Planner(
    private val routes: RouteSource,
    private val elevations: ElevationSource,
    private val weather: WeatherSource,
    private val chargers: ChargerSource,
) {
    suspend fun plan(request: PlanRequest, vehicle: VehicleProfile) = planned(request, vehicle).plan

    suspend fun planned(request: PlanRequest, vehicle: VehicleProfile, replan: Replan? = null): Planned {
        val minimum = request.preferences.minArrivalChargerPercent.let { if (replan == null) it else min(it, EMERGENCY_PERCENT) }
        if (request.startBatteryPercent < minimum) {
            return notFound("Start battery ${percent(request.startBatteryPercent)} is below your minimum ${percent(minimum)}")
        }
        return try {
            Trip(request, vehicle, replan).plan()
        } catch (e: SourceException) {
            Planned(Plan(PlanStatus.ERROR, code = e.code, reason = e.message), null)
        }
    }

    private fun notFound(reason: String) = Planned(Plan(PlanStatus.NOTFOUND, reason = reason), null)

    /** One run of the planner. */
    private inner class Trip(private val request: PlanRequest, private val vehicle: VehicleProfile, private val replan: Replan?) {
        private val preferences = request.preferences
        private val consumption = Consumption(vehicle)
        private val correction = replan?.correction ?: Correction.NONE
        private val options = RouteOptions(
            request.departure?.toJavaInstant(),
            preferences.avoidTolls,
            preferences.avoidHighways,
            preferences.avoidFerries,
        )
        private val stops = request.stops.map { LatLon(it.lat, it.lon) }

        private lateinit var base: Road
        private lateinit var baseDrive: Drive
        private lateinit var checked: Drive

        /** What the elevation source said, so that a retry of verify does not ask again. */
        private val asked = mutableMapOf<LatLon, Double>()
        private lateinit var forecast: List<Pair<LatLon, Weather>>
        private var weatherIncluded = false
        private lateinit var search: Search
        private var emergency = false
        private lateinit var credits: List<String>

        /** What verify measured. It replaces the estimates. */
        private val verified = mutableMapOf<Pair<Node, Node>, Leg>()

        suspend fun plan(): Planned {
            val baseRoute = routes.route(stops, options)
            val track = cut(baseRoute, preferences)
            baseDrive = Drive(track, heights(track, replan?.road), vehicle, preferences)
            loadWeather(track)
            base = track.road(consumption, baseDrive.heights, correction, ::weatherAt)

            val near = chargers.near(baseRoute.points, CORRIDOR_M)
            credits = (listOfNotNull(routes.credit, elevations.credit, weather.credit.takeIf { weatherIncluded }) + near.map { it.attribution }).distinct()
            val nodes = nodes(near)
            nodes.filter { it.kind != StopKind.CHARGER }.zip(request.stops)
                .firstOrNull { (node, stop) -> stop.chargeHere && node.plugged == null }
                ?.let { (node, _) -> return notFound("No charger your car can use at the stop ${node.name}") }
            search = Search(nodes, request.startBatteryPercent, preferences, leg = ::leg)

            var found = best(nodes)
            found.gap?.let { (from, to) ->
                val reason = noCharger(base.along[from.index], base.along[to.index])
                return result(PlanStatus.INVALID, reason, drive(found.choice), baseRoute, estimated = true)
            }
            for (attempt in 0..RETRIES) {
                val choice = found.choice
                val estimate = drive(choice)
                val route = verify(choice)
                val real = drive(choice)
                val valid = real.all { it.valid }
                val dropped = estimate.zip(real).any { (guess, now) -> guess.arrival - now.arrival > MAX_DROP_PERCENT }
                if (!valid || dropped) {
                    // First the same chargers with another charge, only then other ones.
                    val next = search.best { it.id in choice.chargerIds }.takeIf { it.gap == null } ?: best(nodes)
                    if (attempt < RETRIES && next.gap == null) {
                        found = next
                        continue
                    }
                }
                val others = search.alternatives(choice, ALTERNATIVES)
                if (valid) return result(PlanStatus.OK, null, real, route, estimated = false, others)
                val failing = real.indexOfFirst { !it.valid }
                val from = real.take(failing).sumOf { it.distanceM }
                return result(PlanStatus.INVALID, noCharger(from, from + real[failing].distanceM), real, route, estimated = false, others)
            }
            error("The last attempt always returns")
        }

        private fun best(nodes: List<Node>): Found {
            val found = search.best()
            if (found.gap == null || replan == null || emergency) return found
            emergency = true
            search = Search(nodes, request.startBatteryPercent, preferences, min(preferences.minArrivalChargerPercent, EMERGENCY_PERCENT), ::leg)
            return search.best()
        }

        /**
         * The road's height at each point. Only places that are not on the [known] road cost an elevation call.
         * Every leg end is a sample, because a charger can sit on a hill beside the road.
         */
        private suspend fun heights(track: Track, known: Drive?): DoubleArray {
            val samples = mutableListOf(0)
            for (i in track.points.indices) {
                // Half a metre, because the distances are sums of fractions.
                if (track.along[i] - track.along[samples.last()] >= HEIGHT_EVERY_M - 0.5 || i in track.legEnds && i != samples.last()) samples += i
            }
            val terrain = arrayOfNulls<Double>(samples.size)
            if (known != null) {
                samples.forEachIndexed { s, i ->
                    val spot = known.track.points.nearest(track.points[i])
                    if (spot.distanceM <= NEW_ROAD_M) {
                        val height = known.heights[spot.index]
                        terrain[s] = if (spot.part == 0.0) height else height + (known.heights[spot.index + 1] - height) * spot.part
                    }
                }
            }
            val new = samples.indices.filter { terrain[it] == null && track.points[samples[it]] !in asked }.map { track.points[samples[it]] }.distinct()
            if (new.isNotEmpty()) asked += new.zip(elevations.elevations(new))
            val along = samples.map { track.along[it] }
            val road = roadHeights(along, samples.mapIndexed { s, i -> terrain[s] ?: asked.getValue(track.points[i]) })
            return DoubleArray(track.points.size) { i -> interpolate(along.indices.toList(), track.along[i], { along[it] }, { road[it] }) }
        }

        private suspend fun loadWeather(track: Track) {
            forecast = try {
                weather.along(track, 0, options.departure ?: Instant.now()).also { weatherIncluded = true }
            } catch (_: SourceException) {
                listOf(track.points.first() to Weather(15.0, 0.0, 0.0, 0.0))
            }
        }

        private fun weatherAt(point: LatLon) = forecast.near(point)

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
            checked = Drive(track, heights(track, baseDrive), vehicle, preferences)
            val road = track.road(consumption, checked.heights, correction, ::weatherAt)
            var from = 0
            choice.nodes.zipWithNext().forEachIndexed { i, pair ->
                verified[pair] = Leg(road, from, road.legEnds[i], vehicle.batteryWh)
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
                visits += Visit(node, leg, arrival, departure, seconds, search.passes(choice.nodes[i - 1], walk, node))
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
        ): Planned {
            val alternatives = others.map(::drive)
            val drive = if (estimated) null else checked
            val plan = Plan(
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
                profile = drive?.profile(::weatherAt),
                correction = correction,
                note = if (emergency && status == PlanStatus.OK) lowNote(visits[1]) else null,
            )
            return Planned(plan, drive)
        }

        private fun lowNote(first: Visit) =
            "You arrive at ${first.node.name} with ${percent(first.arrival)}, below your ${percent(minimum(first.node)!!)}"

        private fun minimum(node: Node) = when (node.kind) {
            StopKind.ORIGIN -> null
            StopKind.DESTINATION -> preferences.minArrivalDestinationPercent
            else -> preferences.minArrivalChargerPercent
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
                minimumPercent = minimum(node),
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
