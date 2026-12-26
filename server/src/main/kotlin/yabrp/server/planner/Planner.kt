package yabrp.server.planner

import kotlinx.coroutines.withTimeoutOrNull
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

/** A car on its way may go this low to its first charger, when nothing else is in reach. */
private const val EMERGENCY_PERCENT = 3.0

/** After the real roads broke the minimum: a bit lower, lower, as low as it may. */
private val LOWER_STEPS = listOf(1.0, 2.0, 100.0)

/** A driver who waits for a replan gets one from what is known when a source takes longer. */
private val SOURCE_LIMIT = 10.seconds

/** Without a road source, the car goes back to the known road within this distance behind and ahead of it. */
private const val BEHIND_M = 2_000.0
private const val AHEAD_M = 20_000.0

/** A plan for the rest of a trip. [road] is the road of the plan before, and the car has driven [distanceM] of it. */
class Replan(val correction: Correction, val road: Drive?, val distanceM: Double = 0.0)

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

    /** [onValid] gets each valid plan at once, so a caller that stops the planning has the best one so far. */
    suspend fun planned(request: PlanRequest, vehicle: VehicleProfile, replan: Replan? = null, onValid: (Planned) -> Unit = {}): Planned {
        val minimum = request.preferences.minArrivalChargerPercent.let { if (replan == null) it else min(it, EMERGENCY_PERCENT) }
        if (request.startBatteryPercent < minimum) {
            return notFound("Start battery ${percent(request.startBatteryPercent)} is below your minimum ${percent(minimum)}")
        }
        return try {
            Trip(request, vehicle, replan).plan(onValid)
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

        /** A source that failed is not asked again for this plan. */
        private var heightsDown = false
        private var roadsDown = false
        private var weatherNote: String? = null
        private lateinit var nodes: List<Node>
        private lateinit var search: Search
        /** Below the minimum: how low the car may arrive at its first charger. Null as long as the minimum holds. */
        private var firstMinimum: Double? = null
        private lateinit var credits: List<String>

        /** What verify measured. It replaces the estimates. */
        private val verified = mutableMapOf<Pair<Node, Node>, Leg>()

        /** What a valid plan came to. */
        private inner class Checked(val choice: Choice, val visits: List<Visit>, val route: Route, val drive: Drive) {
            val cost = visits.sumOf { it.driveSeconds + it.chargeSeconds + if (it.node.plugged == null) 0.0 else search.stopCost }
        }

        suspend fun plan(onValid: (Planned) -> Unit): Planned {
            val baseRoute = baseRoute()
            val track = cut(baseRoute, preferences)
            baseDrive = Drive(track, heights(track, replan?.road), vehicle, preferences)
            loadWeather(track)
            base = track.road(consumption, baseDrive.heights, correction, ::weatherAt)

            val near = chargers.near(baseRoute.points, CORRIDOR_M)
            credits = (listOfNotNull(routes.credit, elevations.credit, weather.credit.takeIf { weatherIncluded }) + near.map { it.attribution }).distinct()
            nodes = nodes(near)
            nodes.filter { it.kind != StopKind.CHARGER }.zip(request.stops)
                .firstOrNull { (node, stop) -> stop.chargeHere && node.plugged == null }
                ?.let { (node, _) -> return notFound("No charger your car can use at the stop ${node.name}") }
            search = search()

            var found = best()
            found.gap?.let { (from, to) ->
                val reason = chargers.missing(base.points.subList(from.index, to.index + 1))
                    ?: (noCharger(base.along[from.index], base.along[to.index]) + advice(baseRoute, near))
                return result(PlanStatus.INVALID, reason, drive(found.choice), baseRoute, estimated = true)
            }
            val note = chargers.missing(baseRoute.points)
            var bestSoFar: Checked? = null
            var attempt = -1
            var lowered = 0
            while (true) {
                attempt++
                val choice = found.choice
                val estimate = drive(choice)
                val route = verify(choice)
                val real = drive(choice)
                val valid = real.all { it.valid }
                val dropped = estimate.zip(real).any { (guess, now) -> guess.arrival - now.arrival > MAX_DROP_PERCENT }
                if (valid) {
                    val valued = Checked(choice, real, route, checked)
                    if (valued.cost < (bestSoFar?.cost ?: Double.MAX_VALUE)) {
                        bestSoFar = valued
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
                // The estimates kept the minimum and the real roads do not. The driver still needs a charger, with one more verify for each step.
                if (bestSoFar == null && replan != null && lowered < LOWER_STEPS.size && lower(LOWER_STEPS[lowered++])) {
                    val next = best()
                    if (next.gap == null) {
                        found = next
                        attempt = RETRIES - 1
                        continue
                    }
                }
                val chosen = bestSoFar?.choice ?: choice
                val slow = chosen.nodes.any { it.plugged?.slow == true }
                val others = mutableListOf<Choice>()
                withTimeoutOrNull(ALTERNATIVES_TIME) { search.alternatives(chosen, ALTERNATIVES, others) { slow || !it.slow } }
                bestSoFar?.let { return result(PlanStatus.OK, null, it.visits, it.route, estimated = false, others, note, it.drive) }
                val failing = real.indexOfFirst { !it.valid }
                val from = real.take(failing).sumOf { it.distanceM }
                return result(PlanStatus.INVALID, noCharger(from, from + real[failing].distanceM), real, route, estimated = false, others)
            }
        }

        /** A car that can charge fast uses a slow AC socket only when it cannot get there without. */
        private suspend fun best(reserve: Double = 0.0): Found {
            val fast = search.best(reserve) { !it.slow }
            if (fast.gap == null) return fast
            val all = search.best(reserve)
            if (all.gap == null) return all
            if (replan != null && reserve == 0.0 && lower(1.0)) return best()
            // A slow socket at the start of the same gap helps nobody.
            return if (all.gap.second === fast.gap.second) fast else all
        }

        /** Lets the car arrive [points] lower at its first charger. False when it is at the lowest already. */
        private fun lower(points: Double): Boolean {
            val now = firstMinimum ?: preferences.minArrivalChargerPercent
            if (now <= EMERGENCY_PERCENT) return false
            firstMinimum = max(EMERGENCY_PERCENT, now - points)
            search = search()
            return true
        }

        private fun search() = Search(nodes, request.startBatteryPercent, preferences, ::reach, firstMinimum, ::leg)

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
                "a full battery at the start" to if (replan == null) request.copy(startBatteryPercent = 100.0) else request,
                "a minimum arrival of ${percent(LOW_ARRIVAL_PERCENT)}" to request.copy(preferences = low),
                "charging to 100%" to request.copy(preferences = preferences.copy(maxChargePercent = 100.0)),
                "every charger power and plug" to request.copy(preferences = preferences.copy(minChargerKw = 0.0, plugs = emptySet())),
                "a top speed of ${LOW_SPEED_KMH.roundToInt()} km/h" to
                    request.copy(preferences = preferences.copy(maxSpeedKmh = min(preferences.maxSpeedKmh ?: LOW_SPEED_KMH, LOW_SPEED_KMH))),
            ).filter { (_, other) -> other != request && Trip(other, vehicle, replan).arrives(this, route, near) }.map { it.first }
            return when (works.size) {
                0 -> ""
                1 -> ". It works with ${works.single()}"
                else -> ". It works with ${works.dropLast(1).joinToString()} or ${works.last()}"
            }
        }

        /** Whether the search finds a way with the road, heights and weather of [other]. */
        private suspend fun arrives(other: Trip, route: Route, near: List<Charger>): Boolean {
            forecast = other.forecast
            base = cut(route, preferences).road(consumption, other.baseDrive.heights, correction, ::weatherAt)
            nodes = nodes(near)
            search = search()
            return best().gap == null
        }

        /**
         * The road's height at each point. Only places that are not on the [known] road cost an elevation call.
         * Every leg end is a sample, because a charger can sit on a hill beside the road.
         */
        private suspend fun heights(track: Track, known: Drive?): Heights {
            val samples = mutableListOf(0)
            for (i in track.points.indices) {
                // Half a metre, because the distances are sums of fractions.
                if (track.along[i] - track.along[samples.last()] >= HEIGHT_EVERY_M - 0.5 || i in track.legEnds && i != samples.last()) samples += i
            }
            val terrain = arrayOfNulls<Double>(samples.size)
            if (known != null) {
                samples.forEachIndexed { s, i ->
                    val spot = known.track.points.nearest(track.points[i])
                    if (spot.distanceM <= NEW_ROAD_M && !known.heights.guessed[min(spot.index, known.heights.guessed.lastIndex)]) {
                        val metres = known.heights.metres
                        val height = metres[spot.index]
                        terrain[s] = if (spot.part == 0.0) height else height + (metres[spot.index + 1] - height) * spot.part
                    }
                }
            }
            val new = samples.indices.filter { terrain[it] == null && track.points[samples[it]] !in asked }.map { track.points[samples[it]] }.distinct()
            if (new.isNotEmpty() && !heightsDown) {
                val answer = ask { elevations.elevations(new) }
                if (answer == null) heightsDown = true else asked += new.zip(answer)
            }
            for (s in samples.indices) terrain[s] = terrain[s] ?: asked[track.points[samples[s]]]
            val guessed = BooleanArray(track.points.size - 1)
            for (s in 1..samples.lastIndex) if (terrain[s - 1] == null || terrain[s] == null) guessed.fill(true, samples[s - 1], samples[s])
            val sure = samples.indices.filter { terrain[it] != null }
            if (sure.isEmpty()) return Heights(DoubleArray(track.points.size), guessed)
            val along = sure.map { track.along[samples[it]] }
            val road = roadHeights(along, sure.map { terrain[it]!! })
            val all = along.indices.toList()
            return Heights(DoubleArray(track.points.size) { i -> interpolate(all, track.along[i], { along[it] }, { road[it] }) }, guessed)
        }

        private suspend fun loadWeather(track: Track) {
            val new = ask { weather.along(track, 0, options.departure ?: Instant.now()) }
            val known = new ?: replan?.road?.forecast
            weatherIncluded = known != null
            baseDrive.forecast = known
            if (new == null && known != null) weatherNote = "No new weather. The plan uses the forecast of the running plan"
            forecast = known ?: listOf(track.points.first() to Weather(15.0, 0.0, 0.0, 0.0))
        }

        /** Null when the source fails, or when a driver would wait too long for it. */
        private suspend fun <T : Any> ask(source: suspend () -> T): T? = try {
            if (replan == null) source() else withTimeoutOrNull(SOURCE_LIMIT) { source() }
        } catch (_: SourceException) {
            null
        }

        private suspend fun baseRoute(): Route {
            val known = replan?.road?.track ?: return routes.route(stops, options)
            ask { routes.route(stops, options) }?.let { return it }
            roadsDown = true
            val from = known.along.indexOfFirst { it >= replan.distanceM - BEHIND_M }.coerceAtLeast(0)
            val to = known.along.indexOfLast { it <= replan.distanceM + AHEAD_M }.coerceAtLeast(from)
            val places = mutableListOf(known.points.nearest(stops.first(), from, to).index)
            for (stop in stops.subList(1, stops.lastIndex)) places += known.points.nearest(stop, places.last()).index
            return known.route(stops, places + known.points.lastIndex)
        }

        /** A route through [places] along this road, with a straight line between the road and a place beside it. */
        private fun Track.route(places: List<LatLon>, indices: List<Int>): Route {
            fun side(from: LatLon, to: LatLon): RouteStep? {
                val metres = distanceM(from, to) * DETOUR_FACTOR
                return if (metres < NEW_ROAD_M) null else RouteStep(metres, metres / DETOUR_MS, listOf(from, to))
            }
            val legs = (1..places.lastIndex).map { leg ->
                val (from, to) = indices[leg - 1] to indices[leg]
                val steps = listOfNotNull(side(places[leg - 1], points[from])) +
                    (from until to).map {
                        // The driver's own speed is in the known times, and the planner puts it in again.
                        val seconds = (seconds[it + 1] - seconds[it]) * if (ferry[it]) 1.0 else preferences.speedPercent / 100
                        RouteStep(along[it + 1] - along[it], seconds, listOf(points[it], points[it + 1]), ferry[it])
                    } + listOfNotNull(side(points[to], places[leg]))
                val time = steps.sumOf { it.staticDurationS }
                RouteLeg(steps.sumOf { it.distanceM }, time, time, steps)
            }
            val line = legs.flatMap { it.steps }.flatMap { it.points }
            return Route(line.filterIndexed { i, point -> i == 0 || point != line[i - 1] }.ifEmpty { listOf(places.first(), places.last()) }, legs)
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
            val asked = if (roadsDown) null else ask {
                choice.nodes.map { it.position }
                    .windowed(WAYPOINTS_PER_CALL, WAYPOINTS_PER_CALL - 1, partialWindows = true)
                    .filter { it.size > 1 }
                    .map { routes.route(it, options) }
            }
            if (asked == null) roadsDown = true
            val route = asked?.let { parts -> Route(parts.flatMap { it.points }, parts.flatMap { it.legs }) }
                ?: baseDrive.track.route(choice.nodes.map { it.position }, choice.nodes.map { it.index })
            val track = cut(route, preferences)
            checked = Drive(track, heights(track, baseDrive), vehicle, preferences).also { it.forecast = baseDrive.forecast }
            val road = track.road(consumption, checked.heights, correction, ::weatherAt)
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
            note: String? = null,
            drive: Drive? = if (estimated) null else checked,
        ): Planned {
            val alternatives = others.map(::drive)
            val plan = Plan(
                status = status,
                reason = reason,
                stops = visits.map(::stop),
                totals = totals(visits),
                estimated = estimated || roadsDown,
                polyline = encodePolyline(route.points),
                battery = battery(visits),
                alternatives = alternatives.map { PlanAlternative(it.map(::stop), totals(it)) },
                weatherIncluded = weatherIncluded,
                sources = credits,
                profile = drive?.profile(::weatherAt),
                correction = correction,
                note = listOfNotNull(
                    visits[1].takeIf { firstMinimum != null && status == PlanStatus.OK && it.arrival < minimum(it.node)!! }?.let(::lowNote),
                    note,
                    heightsNote(drive ?: baseDrive),
                    weatherNote,
                    if (roadsDown) "The road service does not answer. The roads to the chargers are a guess, drawn as straight lines" else null,
                ).joinToString(". ").ifEmpty { null },
            )
            return Planned(plan, drive)
        }

        private fun heightsNote(drive: Drive): String? {
            val metres = drive.heights.guessed.indices.sumOf { if (drive.heights.guessed[it]) drive.track.along[it + 1] - drive.track.along[it] else 0.0 }
            if (metres < 1000) return null
            return "Heights are missing for ${(metres / 1000).roundToInt()} km. The plan counts $CAREFUL_CLIMB_M_PER_KM m of climb for each of them"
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
