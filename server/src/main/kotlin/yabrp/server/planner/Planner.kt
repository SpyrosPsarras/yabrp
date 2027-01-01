package yabrp.server.planner

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import yabrp.shared.geo.Spot
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.geo.nearest
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.Correction
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanAlternative
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.SpeedTip
import yabrp.shared.plan.StayHint
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehicleProfile
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

private const val CORRIDOR_M = 5000.0
internal const val DETOUR_FACTOR = 1.4
internal const val DETOUR_MS = 50 / 3.6

private const val ONE_PLACE_M = 50.0
private const val SAME_ENDS = "Start and destination are the same place. Choose another destination"

/** A charger this close to a stop is the one the user means. */
private const val SAME_PLACE_M = 100.0

/** About 512 samples per 400 km, one Elevation call. */
private const val HEIGHT_EVERY_M = 800.0
internal const val NEW_ROAD_M = 50.0

/** Origin, 25 stops and destination: the most that fit in one Routes call. */
private const val WAYPOINTS_PER_CALL = PlanRequest.MAX_USER_STOPS + 2
private const val RETRIES = 2

/** A long trip has more guesses that can be wrong. Hamburg to Munich gets 46 minutes faster with these. */
private const val LONG_TRIP_M = 600_000.0
private const val RETRIES_LONG_TRIP = 7

/** The slower one of the ways with and without a ferry gets no better plan when it is this far behind. */
private const val FAR_BEHIND = 1.1
private const val MAX_DROP_PERCENT = 3.0
/**
 * What a hint keeps in the battery on a road that nobody has checked, in points. On 1,092 made-up trips 97% of the hints were true with it.
 * With 1 point 95% were, and with 3 every fourth good one was missing.
 */
private const val HINT_RESERVE = 2.0

/** The limits that a hint tries, the lower one first. */
private val HINT_PERCENT = listOf(90.0, 100.0)
private const val ALTERNATIVES = 3
private const val WITHOUT_FERRY = "Without ferry"

/** An alternative this much longer than the guess for the other way helps nobody. */
private const val WITHOUT_FERRY_AT_MOST = 1.6
private const val WITH_FERRY_AT_MOST = 1.15

/** So many chargers in one request for detours, with a place before and after each. */
private const val DETOURS_PER_CALL = 30

/** The best plan has only known detours after 2 to 4 requests. The checks teach a bit more, and a free server allows only some. */
private const val DETOUR_REQUESTS = 6

/** Far enough for the exit after the charger, and near enough for the same road. */
private const val PASSING_M = 10_000.0

/** A lower top speed is worth a line when it saves this much. */
private const val TIP_MINUTES = 5.0
private val TIP_KMH = listOf(120, 110, 100, 90)
private val TIP_TIME = 15.seconds
private val ALTERNATIVES_TIME = 2.seconds

/** A leg this much longer than its guess has a charger on the wrong side of the motorway or far from an exit. */
private const val SURPRISE_M = 5000.0

/** Less than this is no reason to check another plan or to hide an alternative. */
private const val CLEARLY_FASTER_S = 60.0

/** What the advice for a gap tries. */
private const val LOW_ARRIVAL_PERCENT = 5.0
private const val LOW_SPEED_KMH = 80.0

/** A car on its way may go this low to its first charger, when nothing else is in reach. */
private const val EMERGENCY_PERCENT = 3.0

/** And this low when the road ahead has nothing at all, to a charger anywhere around the car. */
private const val LAST_PERCENT = 0.5

/** The search around the car: how far at most, how many true ways it asks for, and how many of those it plans. */
private const val AROUND_M = 100_000.0
private const val AROUND_ASKED = 6
private const val AROUND_PLANNED = 3

/** After the real roads broke the minimum: a bit lower, lower, as low as it may. */
private val LOWER_STEPS = listOf(1.0, 2.0, 100.0)

/** Rounds of a plan that arrives by a time, and when its start is close enough. */
private const val ROUNDS = 3
private val CLOSE = Duration.ofMinutes(2)

/** A driver who waits for a replan gets one from what is known when a source takes longer. */
private val SOURCE_LIMIT = 10.seconds

/** A plan for the rest of a trip. [road] is the road of the plan before, and the car has driven [distanceM] of it. */
class Replan(
    val correction: Correction,
    val road: Drive?,
    val distanceM: Double = 0.0,
    /** The car goes on, so the first metres stay those of [road]. */
    val aheadM: Double = 0.0,
    /** For a car beside [road]. */
    val headingDeg: Double? = null,
    val onShip: Boolean = false,
    /** Whether a charger behind the car or far beside its road counts, when there is no other. */
    val searchesAround: Boolean = true,
)

/** [drive] is null when the plan has no checked road. */
class Planned(val plan: Plan, val drive: Drive?)

/** Plans charge stops. Design section 8. It reads no network and no disk, only its sources. */
class Planner(
    private val routes: RouteSource,
    private val elevations: ElevationSource,
    private val weather: WeatherSource,
    private val chargers: ChargerSource,
    private val clock: () -> Instant = Instant::now,
) {
    suspend fun plan(request: PlanRequest, vehicle: VehicleProfile) = planned(request, vehicle).plan

    /** [onValid] gets each valid plan at once, so a caller that stops the planning has the best one so far. */
    suspend fun planned(request: PlanRequest, vehicle: VehicleProfile, replan: Replan? = null, onValid: (Planned) -> Unit = {}): Planned {
        val by = request.arriveBy ?: return fromStart(request, vehicle, replan, onValid)
        if (replan == null) return backwards(request, vehicle, onValid)
        // On the road the time stays a wish. The plan is the fastest from here, never a slower one because of it.
        fun Planned.wish() = Planned(plan.copy(arriveBy = by), drive)
        return fromStart(request.copy(arriveBy = null), vehicle, replan) { onValid(it.wish()) }.wish()
    }

    /**
     * Plans from an estimated start and again from the corrected one: first as if it left at the time to arrive, to learn how long the trip
     * takes. Each round asks only the weather again, for its hours. It ends when the start moves less than [CLOSE], at most after [ROUNDS].
     */
    private suspend fun backwards(request: PlanRequest, vehicle: VehicleProfile, onValid: (Planned) -> Unit): Planned {
        val by = request.arriveBy!!.toJavaInstant()
        val now = clock()
        val rounds = Planner(RememberedRoutes(routes), RememberedHeights(elevations), weather, RememberedChargers(chargers), clock)
        var leave = maxOf(by, now)
        var last: Pair<Planned, Instant>? = null
        repeat(ROUNDS) {
            val round = leave
            val planned = rounds.fromStart(request.copy(departure = round.toKotlinInstant(), arriveBy = null), vehicle, null) { onValid(it.leaving(round, request, now)) }
            last = planned to round
            val minutes = planned.plan.totals?.totalMinutes?.takeIf { planned.plan.status == PlanStatus.OK } ?: return planned.leaving(round, request, now)
            leave = maxOf(by.minusMillis((minutes * 60_000).toLong()), now)
            if (Duration.between(leave, round).abs() < CLOSE) return rounds.later(planned.leaving(round, request, now), request, vehicle, now, onValid)
        }
        // Leaving earlier did not help, for example because a stop has a time to leave. Then it is late by as much.
        return last!!.let { (planned, round) -> rounds.later(planned.leaving(round, request, now, earlier = false), request, vehicle, now, onValid) }
    }

    /** Nobody has to leave home early to wait at a stop that has a time to leave. So it leaves later by that wait, when it still arrives as early. */
    private suspend fun later(found: Planned, request: PlanRequest, vehicle: VehicleProfile, now: Instant, onValid: (Planned) -> Unit): Planned {
        fun Planned.arrives() = plan.leaveAt!!.toJavaInstant().plusMillis((plan.totals!!.totalMinutes * 60_000).toLong())
        if (found.plan.status != PlanStatus.OK) return found
        val wait = request.stops.subList(1, request.stops.lastIndex).zip(found.plan.stops.filter { it.kind == StopKind.STOP })
            .firstOrNull { (stop, visit) -> stop.leaveAt != null && visit.waitMinutes >= 1 }?.second?.waitMinutes ?: return found
        val leave = found.plan.leaveAt!!.toJavaInstant().plusMillis((wait * 60_000).toLong())
        val planned = fromStart(request.copy(departure = leave.toKotlinInstant(), arriveBy = null), vehicle, null) {}.leaving(leave, request, now, earlier = false)
        return planned.takeIf { it.plan.status == PlanStatus.OK && it.arrives() <= found.arrives().plusSeconds(60) }?.also(onValid) ?: found
    }

    /**
     * This plan, made for leaving at [round], with the time to leave: with [earlier] a little earlier when it would arrive late, now at the
     * earliest. Late is what it still arrives after the time.
     */
    private fun Planned.leaving(round: Instant, request: PlanRequest, now: Instant, earlier: Boolean = true): Planned {
        val wish = plan.copy(arriveBy = request.arriveBy)
        val minutes = plan.totals?.totalMinutes?.takeIf { plan.status == PlanStatus.OK } ?: return Planned(wish, drive)
        val by = request.arriveBy!!.toJavaInstant()
        val trip = Duration.ofMillis((minutes * 60_000).toLong())
        val leave = if (earlier) maxOf(now, minOf(round, by - trip)) else round
        val late = Duration.between(by, leave + trip).seconds / 60.0
        return Planned(wish.copy(leaveAt = leave.toKotlinInstant(), lateMinutes = late.takeIf { it >= 1 }), drive)
    }

    private suspend fun fromStart(request: PlanRequest, vehicle: VehicleProfile, replan: Replan?, onValid: (Planned) -> Unit): Planned {
        val minimum = request.preferences.minArrivalChargerPercent.let { if (replan == null) it else min(it, EMERGENCY_PERCENT) }
        if (request.startBatteryPercent < minimum && replan == null) {
            return notFound("Start battery ${percent(request.startBatteryPercent)} is below your minimum ${percent(minimum)}")
        }
        nowhere(request, replan != null)?.let { return notFound(it) }
        val old = replan?.road?.route
        if (replan != null && old != null && replan.aheadM > 0) {
            val ahead = RoadAhead(routes, old, replan.distanceM, replan.aheadM).apply { here = request.stops.first().let { LatLon(it.lat, it.lon) } }
            return Planner(ahead, elevations, weather, chargers, clock).planned(request, vehicle, Replan(replan.correction, replan.road, replan.distanceM, searchesAround = replan.searchesAround), onValid)
        }
        return try {
            val ahead = if (request.startBatteryPercent < minimum) notFound("Battery ${percent(request.startBatteryPercent)} is below ${percent(minimum)}") else fastest(request, vehicle, replan, onValid)
            if (replan?.searchesAround != true || ahead.plan.status != PlanStatus.INVALID && ahead.plan.status != PlanStatus.NOTFOUND) ahead
            else around(request, vehicle, replan, onValid) ?: Planned(ahead.plan.copy(reason = listOfNotNull(ahead.plan.reason, "No charger is in reach, also around you").joinToString(". ")), ahead.drive)
        } catch (e: SourceException) {
            Planned(Plan(PlanStatus.ERROR, code = e.code, reason = e.message), null)
        }
    }

    /**
     * The road ahead has no charger in reach. Then one behind the car counts too, or one far beside the road. The road source says how far
     * it really is, because on a motorway the way back goes over an exit. The plan with the usual reserve wins, else the one that arrives highest.
     */
    private suspend fun around(request: PlanRequest, vehicle: VehicleProfile, replan: Replan, onValid: (Planned) -> Unit): Planned? = coroutineScope {
        // Better one plug with little power than none.
        val wishes = request.preferences.copy(minChargerKw = 0.0, minPlugs = 1)
        val (here, rest) = request.stops.map { LatLon(it.lat, it.lon) }.let { it.first() to it.drop(1) }
        val options = RouteOptions(request.departure?.toJavaInstant(), wishes.avoidTolls, wishes.avoidHighways, wishes.avoidFerries, headingDeg = replan.headingDeg)
        // No car drives with less than half of its usual energy for long.
        val reachM = request.startBatteryPercent / 100 * vehicle.batteryWh / (vehicle.referenceWhPerKm / 2) * 1000
        val found = chargers.near(listOf(here), min(reachM, AROUND_M)).filter { it.id !in wishes.excludedChargers }
            .mapNotNull { vehicle.plug(it, 0.0, wishes.plugs) }.sortedWith(compareBy({ it.slow }, { distanceM(here, it.charger.position) })).take(AROUND_ASKED)
        val byRoad = found.map { one -> async { ask(replan) { routes.route(listOf(here, one.charger.position), options) }?.let { one to it.legs.sumOf { leg -> leg.distanceM } } } }
            .awaitAll().filterNotNull().filter { (_, metres) -> metres <= reachM }.sortedWith(compareBy({ (one) -> one.slow }, { (_, metres) -> metres }))
        var best: Planned? = null
        for ((one) in byRoad.take(AROUND_PLANNED)) {
            val route = ask(replan) { routes.route(listOf(here, one.charger.position) + rest, options) } ?: continue
            // The way over the charger is one piece of the trip, so the charger is one of the plan and no stop of the user.
            val (to, on) = route.legs
            val whole = RouteLeg(to.distanceM + on.distanceM, to.durationS + on.durationS, to.staticDurationS + on.staticDurationS, to.steps + on.steps)
            val planned = try {
                Trip(request.copy(preferences = wishes), vehicle, replan, options, lowest = LAST_PERCENT).plan(Route(route.points, listOf(whole) + route.legs.drop(2))) { true }
            } catch (_: SourceException) {
                continue
            }
            if (planned.plan.status != PlanStatus.OK) continue
            fun Planned.arrives() = plan.stops[1].arrivalPercent ?: 0.0
            if (best == null || planned.arrives() > best.arrives()) {
                best = planned
                onValid(planned)
            }
            if (planned.arrives() >= wishes.minArrivalChargerPercent) break
        }
        best
    }

    /** What is wrong with a trip that has two places in a row that are one. A car that replans at a charger may still charge there, also when its driver stays. */
    private fun nowhere(request: PlanRequest, driving: Boolean): String? {
        val stops = request.stops
        val i = (1..stops.lastIndex).firstOrNull { i ->
            !(driving && (stops[i].chargeHere || i == 1 && stops[i].chargeNear?.chargerId != null)) && distanceM(LatLon(stops[i - 1].lat, stops[i - 1].lon), LatLon(stops[i].lat, stops[i].lon)) < ONE_PLACE_M
        } ?: return null
        if (stops.size == 2) return if (driving) "You are at the destination" else SAME_ENDS
        fun name(at: Int) = stops[at].label.ifBlank { when (at) { 0 -> "The start"; stops.lastIndex -> "the destination"; else -> "stop $at" } }
        return "${name(i - 1).replaceFirstChar(Char::uppercase)} and ${name(i)} are the same place. Remove one of them"
    }

    /** Another way than the one of the route source, with or without a ferry. */
    private class OtherWay(val name: String, val route: Route, val options: RouteOptions)

    /** Plans the whole trip with and without a ferry, because a ferry also saves hours of charging. The slower one is an alternative. */
    private suspend fun fastest(request: PlanRequest, vehicle: VehicleProfile, replan: Replan?, onValid: (Planned) -> Unit): Planned = coroutineScope {
        val preferences = request.preferences
        val options = RouteOptions(request.departure?.toJavaInstant(), preferences.avoidTolls, preferences.avoidHighways, preferences.avoidFerries, headingDeg = replan?.headingDeg)
        val stops = request.stops.map { LatLon(it.lat, it.lon) }
        // Without a road source a driver goes on along the road of the running plan.
        val asked = if (replan?.road == null) routes.route(stops, options) else ask(replan) { routes.route(stops, options) }
        val route = asked ?: replan!!.road!!.track.rest(stops, replan.distanceM, preferences)
        // Two places can have the same point on the road.
        if (route.legs.sumOf { it.distanceM } < 1) return@coroutineScope notFound(SAME_ENDS)
        val other = if (preferences.avoidFerries || asked == null) null else otherWay(stops, route, options, vehicle, replan)

        var best: Planned? = null
        /** Whether it is worth to look for a better one. */
        fun valid(planned: Planned): Boolean = synchronized(this@coroutineScope) {
            if (best.let { it == null || planned.minutes < it.minutes }) {
                best = planned
                onValid(planned)
            }
            planned.minutes < best!!.minutes * FAR_BEHIND
        }
        val otherTrip = other?.let { Trip(request, vehicle, replan, it.options) }
        val second = other?.let {
            async {
                try {
                    otherTrip!!.plan(it.route, ::valid)
                } catch (_: SourceException) {
                    null
                }
            }
        }
        val trip = Trip(request, vehicle, replan, options, roadsDown = asked == null)
        val first = trip.plan(route, ::valid)
        val rest = second?.await()
        when {
            rest?.plan?.status != PlanStatus.OK -> trip.withTip(first, route)
            first.plan.status != PlanStatus.OK -> otherTrip!!.withTip(rest, other.route)
            first.minutes <= rest.minutes -> trip.withTip(first.with(rest, other.name), route)
            else -> otherTrip!!.withTip(rest, other.route).with(first, if (first.plan.stops.any { it.ferries.isNotEmpty() }) "With a ferry" else WITHOUT_FERRY)
        }
    }

    private val Planned.minutes get() = plan.totals!!.totalMinutes

    private fun Planned.with(slower: Planned, name: String): Planned {
        val alternative = PlanAlternative(slower.plan.stops, slower.plan.totals!!, name, estimated = false, slower.plan.polyline, slower.plan.note)
        return Planned(plan.copy(alternatives = listOf(alternative) + plan.alternatives), drive)
    }

    private suspend fun otherWay(stops: List<LatLon>, route: Route, options: RouteOptions, vehicle: VehicleProfile, replan: Replan?): OtherWay? {
        // Driving, and charging for it at full power.
        fun guess(seconds: Double, roadM: Double) = seconds + roadM / 1000 * vehicle.referenceWhPerKm * 3.6 / vehicle.dcKw
        fun guess(route: Route) = guess(route.legs.sumOf { it.durationS }, route.legs.flatMap { it.steps }.filter { !it.ferry }.sumOf { it.distanceM })
        suspend fun ask(options: RouteOptions) = ask(replan) { routes.route(stops, options) }
        val now = guess(route)
        if (route.legs.any { leg -> leg.steps.any { it.ferry } }) {
            val dry = options.copy(avoidFerries = true)
            return ask(dry)?.takeIf { guess(it) < now * WITHOUT_FERRY_AT_MOST }?.let { OtherWay(WITHOUT_FERRY, it, dry) }
        }
        val ferry = ask(replan) { routes.ferries(stops) }?.minByOrNull { guess(it.seconds, it.roadM) }
        if (ferry == null || guess(ferry.seconds, ferry.roadM) > now * WITH_FERRY_AT_MOST) return null
        val with = options.copy(ferry = ferry.name)
        return ask(with)?.let { OtherWay("With the ferry ${ferry.name}", it, with) }
    }

    /** Null when the source fails, or when a driver would wait too long for it. */
    private suspend fun <T : Any> ask(replan: Replan?, source: suspend () -> T): T? = try {
        if (replan == null) source() else withTimeoutOrNull(SOURCE_LIMIT) { source() }
    } catch (_: SourceException) {
        null
    }

    private fun notFound(reason: String) = Planned(Plan(PlanStatus.NOTFOUND, reason = reason), null)

    /** One run of the planner. */
    private inner class Trip(
        private val request: PlanRequest,
        private val vehicle: VehicleProfile,
        private val replan: Replan?,
        private val options: RouteOptions,
        roadsDown: Boolean = false,
        /** The same trip at another speed. Its heights, weather and chargers count here too, and it needs no alternatives. */
        private val like: Trip? = null,
        /** How low the car may arrive at its first charger in need. */
        private val lowest: Double = EMERGENCY_PERCENT,
    ) {
        private val preferences = request.preferences
        private val consumption = Consumption(vehicle)
        private val correction = replan?.correction ?: Correction.NONE
        private val stops = request.stops.map { LatLon(it.lat, it.lon) }
        private val start = options.departure ?: clock()

        private lateinit var base: Road
        private lateinit var baseDrive: Drive
        private lateinit var checked: Drive

        /** What the elevation source said, so that a retry of verify does not ask again. */
        private val asked: MutableMap<LatLon, Double> = like?.asked?.toMutableMap() ?: mutableMapOf()
        private lateinit var near: List<Charger>
        private lateinit var forecast: List<Pair<LatLon, Weather>>
        private var weatherIncluded = false

        /** A month or typed weather. A drive needs the forecast. */
        private var weatherToTry = false

        /** Careful weather and careful hills on the same day are less likely than one of them. */
        private val carefulClimb get() = if (weatherIncluded) CAREFUL_CLIMB_M_PER_KM else CAREFUL_CLIMB_WITHOUT_WEATHER_M_PER_KM

        /** A source that failed is not asked again for this plan. */
        private var heightsDown = false
        private var roadsDown = roadsDown
        private var weatherNote: String? = null
        private lateinit var nodes: List<Node>
        private lateinit var search: Search
        /** Below the minimum: how low the car may arrive at its first charger. Null as long as the minimum holds. */
        private var firstMinimum: Double? = null
        private lateinit var credits: List<String>

        /** What verify measured. It replaces the estimates. */
        private val verified = mutableMapOf<Pair<Node, Node>, Leg>()

        /** How much longer the checked legs are than their guesses, and what that says about the other ones. */
        private val excess = mutableMapOf<Pair<Node, Node>, Detour>()
        private val surprises = mutableMapOf<Node, Detour>()
        private var usual: Detour? = null

        /** The real way to chargers, by the charger and the part of the trip. */
        private val detours: MutableMap<Pair<String, Int>, Detour> = like?.detours?.toMutableMap() ?: mutableMapOf()
        /** How much longer the real ways were than their guesses, one direction. */
        private val tooKind: MutableList<Double> = like?.tooKind?.toMutableList() ?: mutableListOf()

        /** A driver on the road waits for the answer. */
        private var detourRequests = if (!routes.knowsDetours) 0 else if (replan == null) DETOUR_REQUESTS else 1

        /** The time at each point of [base] as the route source gives it, without the speed that the user wants. */
        private lateinit var sourceSeconds: DoubleArray

        /** What a valid plan came to. */
        private inner class Checked(val choice: Choice, val visits: List<Visit>, val route: Route, val drive: Drive) {
            val cost = cost(visits)
        }

        private fun cost(visits: List<Visit>) = visits.sumOf { it.driveSeconds + it.waitSeconds + search.stopCost(it.node, it.chargeSeconds, it.arrival) }

        suspend fun plan(baseRoute: Route, onValid: (Planned) -> Boolean): Planned {
            val track = cut(baseRoute, preferences)
            sourceSeconds = cut(baseRoute, Preferences(maxSpeedKmh = 300.0)).seconds
            loadWeather(track)
            baseDrive = Drive(track, heights(track, replan?.road), vehicle, preferences).also { if (weatherIncluded) it.forecast = forecast }
            base = track.road(consumption, baseDrive.heights, correction, ::weatherAt)

            near = like?.near ?: chargers.near(baseRoute.points, CORRIDOR_M)
            credits = (listOfNotNull(routes.credit, elevations.credit, if (weatherIncluded) weather.credit else Climate.CREDIT) + near.map { it.attribution }).distinct()
            nodes = nodes(near)
            nodes.filter { it.kind != StopKind.CHARGER }.zip(request.stops)
                .firstOrNull { (node, stop) -> stop.chargeHere && node.plugged == null }
                ?.let { (node, _) -> return notFound("No charger your car can use at the stop ${node.name}") }
            search = search()

            var found = sharp { best() }
            found.gap?.let { (from, to) ->
                val reason = chargers.missing(base.points.subList(from.index, to.index + 1))
                    ?: (noCharger(base.along[from.index], base.along[to.index]) + advice(baseRoute, near))
                return result(PlanStatus.INVALID, reason, drive(found.choice), baseRoute, estimated = true)
            }
            val note = chargers.missing(baseRoute.points)
            var bestSoFar: Checked? = null
            val retries = if (base.along.last() < LONG_TRIP_M) RETRIES else RETRIES_LONG_TRIP
            var goOn = true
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
                        goOn = onValid(result(PlanStatus.OK, null, real, route, estimated = false, note = note))
                    }
                }
                if (attempt < retries && (!valid || dropped) && (goOn || bestSoFar == null)) {
                    // First the same chargers with another charge, only then other ones.
                    val next = sharp {
                        search.best(attempt + 1) { it.charger.id in choice.chargerIds }.takeIf { it.gap == null }
                            ?: (attempt + 1 downTo 0).firstNotNullOfOrNull { careful -> best(careful).takeIf { it.gap == null } }
                            ?: best()
                    }
                    if (next.gap == null) {
                        found = next
                        continue
                    }
                }
                if (attempt < retries && valid && goOn) {
                    // With what the check taught, another plan can look faster now. Then it has to prove it.
                    val next = sharp { best() }
                    val visits = drive(next.choice)
                    if (next.gap == null && visits.drop(1).any { !it.leg!!.measured } && cost(visits) < bestSoFar!!.cost - CLEARLY_FASTER_S) {
                        found = next
                        continue
                    }
                }
                // The estimates kept the minimum and the real roads do not. The driver still needs a charger, with one more verify for each step.
                if (bestSoFar == null && replan != null && lowered < LOWER_STEPS.size && lower(LOWER_STEPS[lowered++])) {
                    val next = best()
                    if (next.gap == null) {
                        found = next
                        attempt = retries - 1
                        continue
                    }
                }
                val chosen = bestSoFar?.choice ?: choice
                val slow = chosen.nodes.any { it.during == null && it.plugged?.slow == true }
                chosen.nodes.forEach { node -> node.during?.let { node.stay?.keep(it) } }
                // The checks are used up, so nobody knows whether one that looks faster really is.
                val least = bestSoFar?.let { it.cost - CLEARLY_FASTER_S } ?: 0.0
                suspend fun others(careful: Int) = search.alternatives(
                    chosen, ALTERNATIVES, TimeSource.Monotonic.markNow() + ALTERNATIVES_TIME, careful, { cost(drive(it)) >= least },
                ) { slow || !it.slow }
                // On a long trip all guesses can look too good. Then the careful ones stay near the checked plan.
                val others = if (like != null) emptyList() else others(careful = 0).ifEmpty { others(careful = 1) }
                bestSoFar?.let { return result(PlanStatus.OK, null, it.visits, it.route, estimated = false, others, note, it.drive, if (replan == null && like == null) hints(it.visits) else emptyMap()) }
                val failing = real.indexOfFirst { !it.valid }
                val from = real.take(failing).sumOf { it.distanceM }
                return result(PlanStatus.INVALID, tooFar(from, from + real[failing].distanceM), real, route, estimated = false, others)
            }
        }

        /**
         * The stops of the user where a higher limit, or a charge at a stop without a stay, saves charge stops on the road. It is one more
         * search for each, without any request: only over the chargers whose detour is known by now.
         */
        private suspend fun hints(plan: List<Visit>): Map<Node, StayHint> {
            fun List<Visit>.onRoad() = count { it.node.kind == StopKind.CHARGER }
            val known = plan.mapNotNull { it.node.plugged?.charger?.id }.toSet() + detours.keys.map { it.first }
            suspend fun hint(stay: StayCharging, chargeTo: Double?): StayHint? {
                val found = search.best(reserve = HINT_RESERVE) { !it.slow && it.charger.id in known }.takeIf { it.gap == null } ?: return null
                val visits = drive(found.choice)
                val stops = plan.onRoad() - visits.onRoad()
                val minutes = totals(plan).totalMinutes - totals(visits).totalMinutes
                if (visits.any { !it.valid } || stops <= 0 || minutes < 0) return null
                val there = visits.first { it.node.during != null && it.node.stay === stay }
                return StayHint(chargeTo ?: there.departure, stops, minutes, if (chargeTo == null) (there.chargeSeconds + there.waitSeconds) / 60 else null)
            }
            return buildMap {
                for (visit in plan) {
                    val stay = visit.node.stay ?: continue
                    val place = nodes.first { it.stay === stay }
                    val hint = if (visit.node.during == null) {
                        if (visit.waitSeconds < STAY_MIN_S) stay.ifAlways { hint(stay, null) } else null
                    } else if (place.chargeTo != null || visit.departure < preferences.maxChargePercent - EPSILON) null
                    else try {
                        HINT_PERCENT.filter { it > preferences.maxChargePercent }.firstNotNullOfOrNull { place.chargeTo = it; hint(stay, it) }
                    } finally {
                        place.chargeTo = null
                    }
                    if (hint != null) put(visit.node, hint)
                }
            }
        }

        /**
         * Searches again until the choice has no guessed detour in it. The search picks what looks best, so it picks the chargers whose
         * guess is too kind: those on the other side of the motorway. A road check tells about the 5 to 8 chargers of one plan, and one
         * request for detours about [DETOURS_PER_CALL].
         */
        private suspend fun sharp(find: suspend () -> Found): Found {
            var found = find()
            while (found.gap == null && askDetours(found.choice)) found = find()
            return found
        }

        /** Asks for the detours of the chosen chargers and of those near them. False when there is nothing left to ask. */
        private suspend fun askDetours(choice: Choice): Boolean {
            fun Node.key() = plugged!!.charger.id to section
            fun Node.isGuess() = kind == StopKind.CHARGER && key() !in detours
            val chosen = choice.nodes.filter { it.isGuess() }
            if (detourRequests == 0 || chosen.isEmpty()) return false
            detourRequests--
            val at = choice.nodes.filter { it.kind == StopKind.CHARGER }.map(nodes::indexOf)
            val others = nodes.withIndex().filter { (_, node) -> node.isGuess() && node !in chosen }
                .sortedBy { (i, node) -> at.minOf { abs(it - i) } + node.detour.distanceM / 250 }.map { it.value }
            val asked = (chosen + others).take(DETOURS_PER_CALL).sortedBy { it.index }
            val answer = ask { routes.detours(asked.map(::passing)) }
            if (answer == null) detourRequests = 0
            answer?.zip(asked)?.forEach { (real, node) ->
                node.detour = Detour(real.distanceM / 2, real.seconds / 2, if (real.distanceM < 1) 0.0 else wh(node.position, real.distanceM / 2, real.seconds / 2))
                detours[node.key()] = node.detour
                // One on the other side of the motorway must not make all the others look far.
                tooKind += min(real.distanceM / 2 - node.guess.distanceM, SURPRISE_M)
            }
            for (node in nodes) if (node.isGuess()) node.detour = corrected(node)
            return answer != null
        }

        /**
         * A guess is mostly too short. Without this each search runs to the chargers that nobody has asked for yet, only because their
         * guess is still the kind one. With it the best plan is there after 3 requests and not after 5.
         */
        private fun corrected(node: Node): Detour {
            val more = if (tooKind.isEmpty()) 0.0 else max(0.0, tooKind.average())
            if (more == 0.0) return node.guess
            val (distance, seconds) = node.guess.distanceM + more to node.guess.seconds + more / DETOUR_MS
            return Detour(distance, seconds, wh(node.position, distance, seconds))
        }

        /** Two places on the road before and after a charger, but not past a stop of the user or a ferry. */
        private fun passing(node: Node): Passing {
            val here = base.along[node.index]
            val first = (listOf(node.section) + base.ferries.map { it.to }.filter { it <= node.index }).max()
            val last = (base.legEnds.filter { it >= node.index } + base.ferries.map { it.from }.filter { it >= node.index }).min()
            val before = (node.index downTo first).firstOrNull { here - base.along[it] >= PASSING_M } ?: first
            val after = (node.index..last).firstOrNull { base.along[it] - here >= PASSING_M } ?: last
            return Passing(base.points[before], node.position, base.points[after], base.along[after] - base.along[before], sourceSeconds[after] - sourceSeconds[before])
        }

        /** A car that can charge fast uses a slow AC socket only when it cannot get there without. */
        private suspend fun best(careful: Int = 0): Found {
            val fast = search.best(careful) { !it.slow }
            if (fast.gap == null) return fast
            val all = search.best(careful)
            if (all.gap == null) return all
            if (replan != null && careful == 0 && lower(1.0)) return best()
            // A slow socket at the start of the same gap helps nobody.
            return if (all.gap.second === fast.gap.second) fast else all
        }

        /** Lets the car arrive [points] lower at its first charger. False when it is at the lowest already. */
        private fun lower(points: Double): Boolean {
            val now = firstMinimum ?: preferences.minArrivalChargerPercent
            if (now <= lowest) return false
            firstMinimum = max(lowest, now - points)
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
                "every charger power, plug and size" to request.copy(preferences = preferences.copy(minChargerKw = 0.0, plugs = emptySet(), minPlugs = 1)),
                "the chargers that you left out" to request.copy(preferences = preferences.copy(excludedChargers = emptySet())),
                "a top speed of ${LOW_SPEED_KMH.roundToInt()} km/h" to
                    request.copy(preferences = preferences.copy(maxSpeedKmh = min(preferences.maxSpeedKmh ?: LOW_SPEED_KMH, LOW_SPEED_KMH))),
            ).filter { (_, other) -> other != request && Trip(other, vehicle, replan, options).arrives(this, route, near) }.map { it.first }
            return when (works.size) {
                0 -> ""
                1 -> ". It works with ${works.single()}"
                else -> ". It works with ${works.dropLast(1).joinToString()} or ${works.last()}"
            }
        }

        /** Whether the search finds a way with the road, heights and weather of [other]. */
        private suspend fun arrives(other: Trip, route: Route, near: List<Charger>): Boolean {
            return guess(other, route, near) != null
        }

        /** The minutes of the best plan by the estimates alone, or null when there is none. */
        private suspend fun guess(other: Trip, route: Route, near: List<Charger>): Double? {
            forecast = other.forecast
            base = cut(route, preferences).road(consumption, other.baseDrive.heights, correction, ::weatherAt)
            nodes = nodes(near)
            search = search()
            val found = best()
            return if (found.gap != null) null else totals(drive(found.choice)).totalMinutes
        }

        /**
         * Adds a lower top speed that makes the whole trip clearly faster. The estimates choose it, which costs no call, and only a
         * promising one is checked on the real road.
         */
        suspend fun withTip(planned: Planned, route: Route): Planned {
            val totals = planned.plan.totals
            if (replan != null || planned.plan.status != PlanStatus.OK || planned.plan.estimated || totals == null || totals.chargeMinutes < TIP_MINUTES) return planned
            val tip = withTimeoutOrNull(TIP_TIME) {
                try {
                    val top = baseDrive.track.run { points.indices.drop(1).maxOf { (along[it] - along[it - 1]) / (moving[it] - moving[it - 1]).coerceAtLeast(0.1) } * 3.6 }
                    fun at(kmh: Int) = Trip(request.copy(preferences = preferences.copy(maxSpeedKmh = kmh.toDouble())), vehicle, null, options, like = this@Trip)
                    val now = Trip(request, vehicle, null, options, like = this@Trip).guess(this@Trip, route, near)
                    val (kmh, minutes) = TIP_KMH.filter { it < top - 5 }.mapNotNull { kmh -> at(kmh).guess(this@Trip, route, near)?.let { kmh to it } }.minByOrNull { it.second } ?: return@withTimeoutOrNull null
                    if (now == null || now - minutes < TIP_MINUTES) return@withTimeoutOrNull null
                    val real = at(kmh).plan(route) { false }.plan
                    val saved = totals.totalMinutes - (real.totals?.totalMinutes ?: 1e9)
                    if (real.status != PlanStatus.OK || saved < TIP_MINUTES) null else SpeedTip(kmh, saved, real.totals!!.totalMinutes, real.stops.count { it.chargeMinutes > 0 })
                } catch (_: SourceException) {
                    null
                }
            }
            return if (tip == null) planned else Planned(planned.plan.copy(slower = tip), planned.drive)
        }

        /**
         * The road's height at each point. Only places that are not on the [known] road cost an elevation call.
         * Every leg end is a sample, because a charger can sit on a hill beside the road.
         */
        private suspend fun heights(track: Track, known: Drive?): Heights {
            val tunnels = elevations.tunnels(track.points, track.along.asList())
            // The ground above a tunnel or below a bridge says nothing. The road is straight between the last places outside.
            val inside = BooleanArray(track.points.size) { i -> tunnels != null && tunnels.stretches.any { track.along[i] > it.start && track.along[i] < it.endInclusive } }
            val samples = mutableListOf(0)
            for (i in 1..track.points.lastIndex) {
                val portal = !inside[i] && (inside[i - 1] || i < inside.lastIndex && inside[i + 1])
                if (inside[i] && i !in track.legEnds && i != track.points.lastIndex) continue
                // Half a metre, because the distances are sums of fractions.
                if (portal || track.along[i] - track.along[samples.last()] >= HEIGHT_EVERY_M - 0.5 || i in track.legEnds && i != samples.last()) samples += i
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
            if (sure.isEmpty()) return Heights(DoubleArray(track.points.size), guessed, carefulClimb)
            val along = sure.map { track.along[samples[it]] }
            val ground = sure.map { terrain[it]!! }
            val road = if (tunnels?.complete == true) ground else roadHeights(along, ground)
            val all = along.indices.toList()
            return Heights(DoubleArray(track.points.size) { i -> interpolate(all, track.along[i], { along[it] }, { road[it] }) }, guessed, carefulClimb)
        }

        /** A first guess of the charging before a point of the road, because a forecast must be for the hour of passing. */
        private fun chargingS(track: Track, point: Int): Double {
            val sea = track.ferries.sumOf { track.along[min(it.to, point)] - track.along[min(it.from, point)] }
            val wh = (track.along[point] - sea) / 1000 * vehicle.referenceWhPerKm - request.startBatteryPercent / 100 * vehicle.batteryWh
            return max(0.0, wh) * 3.6 / vehicle.dcKw / vehicle.chargeEfficiency
        }

        /** The same with the time that the user wants to spend at the stops before that point. */
        private fun standingS(track: Track, point: Int): Double {
            var waits = 0.0
            request.stops.drop(1).zip(track.legEnds).takeWhile { (_, end) -> end <= point }.forEach { (stop, end) ->
                val arrive = track.seconds[end] + chargingS(track, end) + waits
                val leave = stop.leaveAt?.let { Duration.between(start, it.toJavaInstant()).toMillis() / 1000.0 } ?: 0.0
                waits += max(stop.stayMinutes?.times(60) ?: 0.0, leave - arrive).coerceAtLeast(0.0)
            }
            return chargingS(track, point) + waits
        }

        private suspend fun loadWeather(track: Track) {
            if (like != null) {
                forecast = like.forecast
                weatherIncluded = like.weatherIncluded
                weatherToTry = like.weatherToTry
                weatherNote = like.weatherNote
                return
            }
            // On the road the real weather counts.
            preferences.weather?.takeIf { replan == null }?.let { wish ->
                weatherNote = "This plan uses the weather that you typed"
                weatherToTry = true
                forecast = listOf(track.points.first() to Weather(wish.temperatureC, wish.headWindMs, Double.NaN, if (wish.rain) 1.0 else 0.0))
                return
            }
            preferences.month?.takeIf { replan == null }?.let { month ->
                weatherNote = "This plan uses the usual weather of ${Climate.name(month)}"
                weatherToTry = true
                forecast = Climate.usual(track, month)
                return
            }
            val new = ask { weather.along(track, 0, start) { standingS(track, it) } }
            val known = new ?: replan?.road?.forecast
            weatherIncluded = known != null
            weatherNote = when {
                new != null -> null
                known != null -> "No new weather. The plan uses the forecast of the running plan"
                else -> Climate.note(start)
            }
            forecast = known ?: Climate.along(track, start)
        }

        private suspend fun <T : Any> ask(source: suspend () -> T): T? = ask(replan, source)

        private fun weatherAt(point: LatLon) = forecast.near(point)

        /** Origin, then for each section its chargers in order and the stop that ends it. */
        private fun nodes(near: List<Charger>): List<Node> {
            val wanted = near.filter { it.id !in preferences.excludedChargers }
                .mapNotNull { vehicle.plug(it, preferences.minChargerKw, preferences.plugs) }.filter { (it.plugs ?: 1) >= preferences.minPlugs }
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
                    .firstNotNullOfOrNull { vehicle.plug(it, 0.0, emptySet(), unknown = true) }
                nodes += Node(
                    kind, stop.label, stops[number], to, here, minArrival = stop.minArrivalPercent, chargeTo = stop.chargeToPercent, staySeconds = (stop.stayMinutes ?: 0.0) * 60,
                    leaveSeconds = stop.leaveAt?.let { Duration.between(start, it.toJavaInstant()).toMillis() / 1000.0 } ?: 0.0,
                    stay = if (kind != StopKind.STOP || stop.chargeHere) null else vehicle.stayCharging(stops[number], stop.chargeNear, near, preferences, stop.stayCharge ?: preferences.stayCharge, here = replan != null && number == 1 && distanceM(stops[0], stops[1]) <= NEAR_STOP_M, ::nearDetour),
                )
                from = to
            }
            return nodes
        }

        /** Not a place on a ferry, because the car cannot leave it there. */
        private fun nearestRoad(place: LatLon, from: Int, to: Int): Spot {
            val spot = base.points.nearest(place, from, to)
            val ferry = base.ferries.find { spot.index >= it.from && spot.index < it.to } ?: return spot
            return listOf(from to ferry.from, ferry.to to to).filter { (a, b) -> a < b }
                .map { (a, b) -> base.points.nearest(place, a, b) }.minByOrNull { it.distanceM } ?: spot
        }

        private fun candidate(plugged: Plugged, from: Int, to: Int): Node? {
            val charger = plugged.charger
            val spot = nearestRoad(charger.position, from, to)
            if (spot.distanceM > CORRIDOR_M) return null
            val distance = spot.distanceM * DETOUR_FACTOR
            val seconds = distance / DETOUR_MS
            val index = if (spot.part >= 0.5) spot.index + 1 else spot.index
            val now = System.currentTimeMillis()
            // Without the charging before it, so a charger further on counts as busy for a bit longer.
            val there = (start.toEpochMilli() - now) / 1000.0 + base.seconds[index]
            return Node(StopKind.CHARGER, charger.name, charger.position, index, plugged, detours[charger.id to from] ?: Detour(distance, seconds, wh(charger.position, distance, seconds)), busySeconds = plugged.now?.wait(there, now) ?: 0.0, section = from)
                .also { if (charger.id to from !in detours) it.detour = corrected(it) }
        }

        /** Nobody knows the direction yet, so no wind. */
        private fun wh(place: LatLon, distance: Double, seconds: Double) = consumption.segmentWh(distance, seconds, 0.0, 0.0, weatherAt(place).copy(windMs = 0.0))

        /** The way of the car from a stop of the user to a charger [metres] away, as for the chargers beside the road. */
        private fun nearDetour(place: LatLon, metres: Double): Detour {
            val distance = metres * DETOUR_FACTOR
            val seconds = distance / DETOUR_MS
            return Detour(distance, seconds, wh(place, distance, seconds))
        }

        private fun leg(from: Node, to: Node) = verified[from to to]
            ?: Leg(base, from.index, to.index, vehicle.batteryWh, from.detour, listOfNotNull(to.detour, usual, surprises[from], surprises[to]).sum())

        private fun List<Detour>.sum() = if (size == 1) single() else Detour(sumOf { it.distanceM }, sumOf { it.seconds }, sumOf { it.wh })

        /** Compares the checked legs with their guesses. The search picks what looks best, so its guesses are mostly too kind. */
        private fun learn(choice: Choice) {
            for (pair in choice.nodes.zipWithNext()) {
                val (from, to) = pair
                val real = verified.getValue(pair)
                val guess = Leg(base, from.index, to.index, vehicle.batteryWh, from.detour, to.detour)
                val more = Detour(real.distanceM - guess.distanceM, real.seconds - guess.seconds, real.wh - guess.wh)
                excess[pair] = more
                // Nobody knows which end it was.
                if (more.distanceM > SURPRISE_M) for (node in listOf(from, to)) if (node.kind == StopKind.CHARGER) surprises[node] = more
            }
            val normal = excess.values.filter { it.distanceM <= SURPRISE_M }
            if (normal.isEmpty()) return
            fun mean(value: (Detour) -> Double) = max(0.0, normal.sumOf(value) / normal.size)
            usual = Detour(mean { it.distanceM }, mean { it.seconds }, mean { it.wh })
        }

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
                ?: baseDrive.track.through(choice.nodes.map { it.position }, choice.nodes.map { it.index }, preferences)
            val track = cut(route, preferences)
            checked = Drive(track, heights(track, baseDrive), vehicle, preferences, route).also { it.forecast = baseDrive.forecast }
            val road = track.road(consumption, checked.heights, correction, ::weatherAt)
            var from = 0
            choice.nodes.zipWithNext().forEachIndexed { i, pair ->
                verified[pair] = Leg(road, from, road.legEnds[i], vehicle.batteryWh, measured = true)
                from = road.legEnds[i]
            }
            learn(choice)
            return route
        }

        /** Drives the choice on the best knowledge so far. */
        private fun drive(choice: Choice): List<Visit> {
            var battery = request.startBatteryPercent
            var time = 0.0
            val visits = mutableListOf(Visit(choice.nodes.first(), null, battery, battery, 0.0, true))
            for (i in 1..choice.nodes.lastIndex) {
                val node = choice.nodes[i]
                val leg = leg(choice.nodes[i - 1], node)
                val walk = leg.walk(battery)
                val arrival = max(0.0, walk.end)
                val departure = max(arrival, choice.chargeTo[i] ?: arrival)
                val seconds = if (choice.chargeTo[i] == null) 0.0 else node.plugged!!.charging.seconds(arrival, departure)
                visits += Visit(node, leg, arrival, departure, seconds, search.passes(choice.nodes[i - 1], walk, node), leg.ferries(battery))
                time += leg.seconds
                // During a stay the car is parked anyway.
                val ready = time + if (node.plugged == null) 0.0 else seconds + if (node.during == null) preferences.stopOverheadMinutes * 60 else 0.0
                visits.last().waitSeconds = node.leave(time, ready) - ready
                time = ready + visits.last().waitSeconds
                battery = departure
            }
            return visits
        }

        private fun totals(visits: List<Visit>): PlanTotals {
            val drive = visits.sumOf { it.driveSeconds } / 60
            val charge = visits.sumOf { it.chargeSeconds } / 60
            val overhead = visits.count { it.node.plugged != null && it.node.during == null } * preferences.stopOverheadMinutes
            return PlanTotals(visits.sumOf { it.distanceM }, drive, charge, drive + charge + overhead + visits.sumOf { it.waitSeconds } / 60, visits.sumOf { it.leg?.wh ?: 0.0 })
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
            hints: Map<Node, StayHint> = emptyMap(),
        ): Planned {
            val alternatives = others.map(::drive)
            val plan = Plan(
                status = status,
                reason = reason,
                stops = visits.map { stop(it).copy(stayHint = hints[it.node]) },
                totals = totals(visits),
                estimated = estimated || roadsDown,
                polyline = encodePolyline(route.points),
                battery = battery(visits),
                alternatives = alternatives.map { PlanAlternative(it.map(::stop), totals(it)) },
                weatherIncluded = weatherIncluded,
                weatherToTry = weatherToTry,
                sources = credits,
                profile = drive?.profile(::weatherAt),
                correction = correction,
                referenceWhPerKm = vehicle.referenceWhPerKm,
                note = listOfNotNull(
                    visits[1].takeIf { firstMinimum != null && status == PlanStatus.OK && it.arrival < minimum(it.node)!! }?.let(::lowNote),
                    ferryNote(visits),
                    note,
                    heightsNote(drive ?: baseDrive),
                    weatherNote,
                    if (roadsDown) "The road service does not answer. The roads to the chargers are a guess, drawn as straight lines" else null,
                ).joinToString(". ").ifEmpty { null },
                turns = if (estimated) emptyList() else turns(route, visits.drop(1).map { it.node.name }),
                roads = if (estimated) emptyList() else roads(route),
            )
            return Planned(plan, drive)
        }

        private fun heightsNote(drive: Drive): String? {
            val metres = drive.heights.guessed.indices.sumOf { if (drive.heights.guessed[it] && !drive.track.ferry[it]) drive.track.along[it + 1] - drive.track.along[it] else 0.0 }
            if (metres < 1000) return null
            return "Heights are missing for ${(metres / 1000).roundToInt()} km. The plan counts ${drive.heights.climbMPerKm} m of climb for each of them"
        }

        private fun ferryNote(visits: List<Visit>): String? {
            val ferries = visits.flatMap { it.ferries }
            if (ferries.isEmpty()) return null
            val names = ferries.mapNotNull { it.name }.distinct()
            val which = if (names.isEmpty()) "a ferry" else "the ferry ${names.joinToString(" and ")}"
            return "This plan takes $which. It does not know the timetable, so check the departure and book before you go"
        }

        private fun lowNote(first: Visit) =
            "You arrive at ${first.node.name} with ${percent(first.arrival)}, below your ${percent(minimum(first.node)!!)}"

        private fun minimum(node: Node) = when (node.kind) {
            StopKind.ORIGIN -> null
            StopKind.DESTINATION -> node.minArrival ?: preferences.minArrivalDestinationPercent
            else -> node.minArrival ?: preferences.minArrivalChargerPercent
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
                waitMinutes = visit.waitSeconds / 60,
                validStep = visit.valid,
                charger = node.plugged?.forUser(),
                minimumPercent = minimum(node),
                ferries = visit.ferries,
                walkM = node.during?.metres?.roundToInt(),
                // To the second, because the walk was added in fractions.
                stayMinutes = ((node.staySeconds - 2 * (node.during?.walkSeconds ?: 0.0)).roundToInt() / 60.0).takeIf { node.kind == StopKind.STOP && it > 0 }
                    // Without a stay of the user the charge is the stay.
                    ?: node.during?.let { (visit.chargeSeconds + visit.waitSeconds) / 60 },
                chargersNear = node.stay?.shown.orEmpty().map { it.forUser() },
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
        val ferries: List<PlanFerry> = emptyList(),
    ) {
        /** At the stop, longer than the charging takes. */
        var waitSeconds = 0.0
        val distanceM get() = leg?.distanceM ?: 0.0
        val driveSeconds get() = leg?.seconds ?: 0.0
    }
}

private fun noCharger(fromM: Double, toM: Double) =
    "No charger within range between km ${(fromM / 1000).roundToInt()} and ${(toM / 1000).roundToInt()}"

/** Not a word about chargers, because there can be many. The real road was longer than every guess. */
private fun tooFar(fromM: Double, toM: Double) =
    "The battery gets too low between km ${(fromM / 1000).roundToInt()} and ${(toM / 1000).roundToInt()}, and no other way was found in time"

private fun percent(value: Double) = "${value.toBigDecimal().setScale(1, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()}%"
