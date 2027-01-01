package yabrp.server.plans

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import yabrp.server.Metrics
import yabrp.server.chargers.RoadChargers
import yabrp.server.google.ExternalSources
import yabrp.server.google.SOURCE_UNAVAILABLE
import yabrp.server.google.withoutMessage
import yabrp.server.places.Amenities
import yabrp.server.places.SpeedCameras
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.Drive
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.Landing
import yabrp.server.planner.LatLon
import yabrp.server.planner.NEAR_STOP_M
import yabrp.server.planner.Passing
import yabrp.server.planner.Planned
import yabrp.server.planner.Planner
import yabrp.server.planner.Replan
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.SourceException
import yabrp.server.planner.WeatherSource
import yabrp.server.planner.restored
import yabrp.shared.api.LiveReply
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.StopVisit
import yabrp.shared.api.ReplanRequest
import yabrp.shared.geo.distanceM
import yabrp.shared.live.LiveStep
import yabrp.shared.live.StepKind
import yabrp.shared.live.TripTracker
import yabrp.shared.live.after
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StayCharge
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopAsks
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.asking
import yabrp.shared.plan.asks
import yabrp.shared.plan.VehicleProfile
import yabrp.shared.plan.skippedNote
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal const val KEPT_PLANS = 200
private val KEPT_TRIPS = Duration.ofHours(24)

/** A trip of 1,000 km has 1,400 corrections. */
private const val MAX_STEPS = 5_000
private val WEATHER_EVERY = Duration.ofMinutes(30)

/** Until a trip has a forecast. */
private val WEATHER_RETRY = Duration.ofMinutes(1)
private val WEATHER_LIMIT = 10.seconds
private const val AT_STOP_M = 200.0

/** Back to a stop of the trip is that stop, and not one more. */
private const val SAME_PLACE_M = 30.0
private val LATER = Duration.ofHours(1)

/** Further away than this a charger that the car passed is one like all others, for example on the way home. */
private const val FORGETS_M = 20_000.0

/** The old rhythm of the phone, also for a forecast that is due while the car is off the route. */
private const val SOON_LIVE_S = 30

/** Nobody has to ask more often than this whether a country is there. */
private const val SOON_S = 10L

internal fun Instant.seconds() = toEpochMilli() / 1000.0

/** Why a plan came out as it did. Design 12.1, without the parts that the prototype does not have. */
@Serializable
data class PlanTrace(
    val id: String,
    val created: String,
    val request: PlanRequest,
    val sources: String,
    val calls: List<TracedCall>,
    val stops: List<PlanStop>,
    val status: PlanStatus,
    val code: String?,
    val reason: String?,
    val durationMs: Long,
    /** The plan this one goes on from, and what the trip had taught until then. */
    val replanOf: String? = null,
    val correction: Correction = Correction.NONE,
    /** What happened on the road. */
    val live: List<LiveStep> = emptyList(),
    /** Null when nobody said it, as the page does. */
    val why: PlanWhy? = null,
    /** Chargers that the car has driven past or left out. The plan has one only when the car needs it. */
    val passed: List<PassedPlace> = emptyList(),
    /** Chargers that the driver skipped with a tap. The plan has one only when no other plan works. */
    val skipped: Set<String> = emptySet(),
    /** What the user wants at each stop of [request], when a replan put something of its own there: the charger of the plan, or the rest of a charge. */
    val asks: List<StopAsks?> = emptyList(),
) {
    fun asksAt(stop: Int) = if (asks.isEmpty()) request.stops[stop].asks else asks[stop]
}

@Serializable
data class PassedPlace(val chargerId: String, val lat: Double, val lon: Double)

/** [result] starts with ok, is an error code, or is "stopped" at the time limit. */
@Serializable
data class TracedCall(val source: String, val startMs: Long, val durationMs: Long, val result: String)

/** Every arrival has the least that the driver allows. A plan in need goes below it. */
private val Plan.works get() = status == PlanStatus.OK && stops.all { (it.arrivalPercent ?: 100.0) >= (it.minimumPercent ?: 0.0) - 0.5 }

/** Live samples came for a plan that cannot be followed. */
class NoLiveTrip(message: String) : Exception(message)

/** Makes plans and keeps the last ones with their traces, in memory and in the [store]. */
// shortcut: what happened on the road (LiveStep) and the learned correction are in memory only. The phone has the correction too.
class Plans(
    private val sources: ExternalSources,
    private val sourcesName: String,
    private val chargers: ChargerSource,
    private val timeLimit: kotlin.time.Duration,
    private val clock: () -> Instant = Instant::now,
    /** Null when plans may not be written to disk. */
    private val store: PlanStore? = null,
    private val metrics: Metrics = Metrics(),
    /** Null keeps no drives. */
    private val history: History? = null,
    private val amenities: Amenities? = null,
    /** Null without the setting of the self-hoster. */
    private val cameras: SpeedCameras? = null,
) {
    private class Saved(val response: PlanResponse, val trace: PlanTrace, val vehicle: VehicleProfile, val created: Instant, @Volatile var trip: Trip?)

    /** A plan the car drives. Use it under its [lock]. After a restart it has no [drive], so a replan asks for the road again. */
    private inner class Trip(
        private val id: String,
        plan: Plan,
        val drive: Drive?,
        created: Instant,
        onTheWay: Boolean,
        /** After a restart, for a plan without a forecast: the profile with new weather, for a car this far along the road now. */
        private val restore: (suspend (Double, Instant) -> EnergyProfile)? = null,
    ) {
        /** A plan with a month, typed weather or careful weather asks for the forecast at the first live call, then each minute until one comes. */
        private var forecastKnown = plan.weatherIncluded
        var weatherAt: Instant = if (forecastKnown) created else Instant.EPOCH
        val weatherEvery get() = if (forecastKnown) WEATHER_EVERY else WEATHER_RETRY

        /** After a restart the road is gone. Only a plan without any forecast gets one then, from its profile. */
        val refreshes get() = drive != null || !forecastKnown && restore != null

        val lock = Mutex()
        val steps = CopyOnWriteArrayList<LiveStep>()

        /** The last status for the history. */
        var looked: LiveStatus? = null

        /** The samples of the newest second that the tracker took. A phone sends a call again when its answer got lost. */
        val newest = mutableListOf<LiveSample>()

        /** After a restart nobody here knows about the charge stops, until the phone tells it. */
        val tracker = TripTracker(plan, known = if (drive == null) null else emptyMap()) { note(it) }

        /** When the car got to each stop, by its place in the plan. */
        private val reached = HashMap<Int, Instant>()
        private val stopM = plan.stops.runningFold(0.0) { sum, stop -> sum + stop.distanceM }.drop(1)

        /** The car is [drivenM] along the plan at [at]. */
        fun reach(drivenM: Double, at: Instant) = stopM.forEachIndexed { stop, metres -> if (abs(metres - drivenM) <= AT_STOP_M) reached.putIfAbsent(stop, at) }

        init {
            // A plan made during a stay starts at its stop.
            if (onTheWay) reach(0.0, created)
        }

        /** How many minutes the car has been at this stop at [at]. */
        fun minutesAt(stop: Int, at: Instant) = reached[stop]?.let { Duration.between(it, at).toMillis() / 60_000.0 } ?: 0.0

        /** The road with each forecast so far. The first is the one of the plan. */
        val profiles = mutableListOf(plan.profile!!)

        fun note(step: LiveStep) {
            if (steps.size < MAX_STEPS) steps += step
            // A notice can name a stop, so its text is only in the trace.
            val detail = step.notice?.name?.lowercase() ?: step.detail
            log.info(
                "trip {} {} at {} m, battery {}, expected {}, driving {}, speed {}, trust {}: {}", id, step.kind.name.lowercase(), step.distanceM.toInt(),
                *listOf(step.batteryPercent, step.expectedPercent, step.correction.driving, step.correction.speed, step.correction.trust).map { "%.2f".format(Locale.ROOT, it) }.toTypedArray(),
                detail,
            )
        }

        suspend fun newWeather() {
            if (!refreshes) return
            weatherAt = clock()
            val result = try {
                withTimeoutOrNull(WEATHER_LIMIT) { drive?.refresh(sources.weather, profiles.last(), tracker.distanceM, weatherAt) ?: restore!!(tracker.distanceM, weatherAt) }
            } catch (e: SourceException) {
                log.info("trip {} weather {}", id, e.code)
                return
            }
            if (result == null) return log.info("trip {} weather took too long", id)
            profiles += result
            tracker.use(result)
            forecastKnown = true
        }
    }

    private val log = LoggerFactory.getLogger("yabrp.server.plans")
    private val saved = Collections.synchronizedMap(object : LinkedHashMap<String, Saved>() {
        override fun removeEldestEntry(eldest: Map.Entry<String, Saved>) = size > KEPT_PLANS
    })

    private suspend fun saved(id: String): Saved? = saved[id] ?: store?.let { withContext(Dispatchers.IO) { it.find(id) } }?.let {
        val created = Instant.ofEpochMilli(it.createdMs)
        val plan = it.response.plan
        val start = it.trace.request.departure?.toJavaInstant() ?: created
        val restore: suspend (Double, Instant) -> EnergyProfile = { atM, now -> sources.weather.restored(plan, it.vehicle, it.trace.request.preferences, start, atM, now) }
        val back = Saved(it.response, it.trace, it.vehicle, created, if (it.followed) Trip(id, plan, null, created, it.trace.replanOf != null, restore.takeIf { _ -> plan.profile != null }) else null)
        saved.putIfAbsent(id, back) ?: back
    }

    suspend fun find(id: String) = saved(id)?.response

    /** The car of the newest plan. */
    fun lastVehicle(): String? = synchronized(saved) { saved.values.lastOrNull()?.vehicle?.id }

    suspend fun trace(id: String) = saved(id)?.let { it.trace.copy(live = it.trip?.steps?.toList().orEmpty()) }

    /** A plan and when it starts. */
    suspend fun shareable(id: String): Pair<Plan, Instant>? = saved(id)?.let { it.response.plan to (it.trace.request.departure?.toJavaInstant() ?: it.created) }

    /** Null when the plan does not exist. */
    suspend fun live(id: String, request: LiveRequest): LiveReply? {
        val plan = saved(id) ?: return null
        val trip = trip(plan)
        return trip.lock.withLock {
            val now = clock()
            var since: Double? = null
            var until: Double? = null
            // Along the samples, because a phone can send half an hour at once.
            val seen = mutableListOf<LiveStatus>()
            val dropped = request.samples.count { sample ->
                val utc = sample.utc ?: now.seconds()
                val taken = sample.copy(utc = utc)
                // The tracker drops older samples, but those of its newest second would count twice.
                val good = taken !in trip.newest && !sample.isAhead(now) && trip.tracker.add(taken)
                if (good) {
                    if (trip.newest.firstOrNull()?.utc != utc) trip.newest.clear()
                    trip.newest += taken
                    trip.reach(trip.tracker.distanceM, Instant.ofEpochMilli((utc * 1000).toLong()))
                    since = minOf(since ?: utc, utc)
                    until = maxOf(until ?: utc, utc)
                    // Only where the history may take a point, because each status forecasts the whole road ahead.
                    val last = trip.looked
                    val moved = last == null || trip.tracker.distanceM - last.distanceM >= POINT_EVERY_M || utc - last.utc >= POINT_EVERY_S ||
                        sample.soc.let { it != null && abs(it - last.batteryPercent) >= 1 }
                    if (history != null && moved) trip.looked = trip.tracker.status().also { seen += it }
                }
                !good
            }
            trip.tracker.take(request.visits)
            if (Duration.between(trip.weatherAt, now) >= trip.weatherEvery && !trip.tracker.isOffRoute) trip.newWeather()
            val version = trip.profiles.lastIndex
            // A drive cannot begin before its plan, whatever the clock of a car says.
            since?.let { remember(id, plan, seen, maxOf(it, plan.created.seconds()), until!!) }
            LiveReply(
                id, if (request.status) trip.tracker.status() else null, trip.tracker.takeEnded(), dropped, version,
                if (request.profileVersion == version) null else trip.profiles.last(),
                // Without a road there is no new forecast, and the history can wait as long.
                if (!trip.refreshes) WEATHER_EVERY.seconds.toInt() else max(SOON_LIVE_S, Duration.between(now, trip.weatherAt + trip.weatherEvery).seconds.toInt()),
            )
        }
    }

    /** For the history of drives. */
    private suspend fun remember(id: String, plan: Saved, statuses: List<LiveStatus>, since: Double, until: Double) {
        val stops = plan.response.plan.stops
        try {
            history?.let { withContext(Dispatchers.IO) { it.point(id, plan.trace.replanOf, stops.firstOrNull()?.name ?: "Start", stops.lastOrNull()?.name ?: "Destination", *statuses.toTypedArray(), since = since, until = until) } }
        } catch (e: SQLException) { // A full disk. The drive goes on.
            log.error("trip {} point is not stored", id, e)
        }
    }

    /** Plans the rest of the trip from here. Null when the plan does not exist. */
    suspend fun replan(id: String, request: ReplanRequest, why: PlanWhy? = null): PlanResponse? {
        val old = saved(id) ?: return null
        val trip = trip(old)
        val now = clock()
        // What the plan before left out only for the driver or the way of the car, it can need now.
        val wishes = old.trace.request.preferences.let { it.copy(excludedChargers = it.excludedChargers - old.trace.passed.map(PassedPlace::chargerId).toSet() - old.trace.skipped + request.without) }
        val skipped = if (request.skipped.isEmpty()) emptySet() else request.skipped - wishes.excludedChargers - chosen(request.via)
        var passed = emptyList<PassedPlace>()
        var asks = emptyList<StopAsks?>()
        val (rest, replan, start) = trip.lock.withLock {
            val tracker = trip.tracker
            tracker.add(LiveSample(now.seconds(), request.batteryPercent, lat = request.lat, lon = request.lon))
            val driven = request.distanceM ?: tracker.distanceM
            trip.reach(driven, now)
            // The planner asks for the weather too. This call tells how much of the correction was weather.
            trip.newWeather()
            val learned = request.correction?.let { given ->
                trip.profiles.getOrNull(request.profileVersion)?.let { given.after(it, trip.profiles.last(), driven) } ?: given
            } ?: tracker.correction
            // On board, the car can only go on from the other port.
            val landing = trip.drive?.landing(driven)
            val here = landing?.let { (port, _) -> Stop(port.lat, port.lon, "Ferry port") } ?: Stop(request.lat, request.lon, "Your position")
            val start = now.plusSeconds(landing?.second?.toLong() ?: 0)
            val wished = request.via?.let { wished(old, it, request.allWishes, request.without, driven) }
            val via = wished?.value ?: request.via
            val visits = tracker.status().visits
            val car = LatLon(request.lat, request.lon)
            passed = (old.trace.passed + old.response.plan.stops.filterIndexed { i, stop -> visits[i] == StopVisit.SKIPPED && stop.charger != null }.map { PassedPlace(it.charger!!.id, it.lat, it.lon) })
                .distinctBy { it.chargerId }.filter { place ->
                    val at = LatLon(place.lat, place.lon)
                    // Who asks for it wants it again. Who does not want it at all has said so in his wishes.
                    distanceM(at, car) < FORGETS_M && via?.let { distanceM(at, LatLon(it.lat, it.lon)) < SAME_PLACE_M } != true && place.chargerId !in request.without && place.chargerId !in skipped
                }
            val ahead = stopsAhead(old, driven, request, { visits[it] == StopVisit.SKIPPED || old.response.plan.stops[it].charger?.id in skipped }, tracker::hasLeft, wished) { trip.minutesAt(it, now) }
            // Going there first is that visit, and not one more. A later visit to the same place stays.
            val meant = if (wished != null) ahead.find { it.index == wished.index }
                else via?.let { place -> ahead.filter { distanceM(LatLon(it.stop.lat, it.stop.lon), LatLon(place.lat, place.lon)) < SAME_PLACE_M }.let { same -> same.find { it.stop.label == place.label } ?: same.firstOrNull() } }
            val others = ahead.filterNot { it === meant }
            val first = if (wished != null) meant else via?.let { Ahead(-1, it, it.asks) }
            asks = listOf(null) + listOfNotNull(first).map { it.asks } + others.map { it.asks } + null
            Triple(listOf(here) + listOfNotNull(first).map { it.stop } + others.map { it.stop } + old.trace.request.stops.last(), Replan(learned, trip.drive, driven, if (landing == null) request.aheadM else 0.0, request.headingDeg, onShip = landing != null), start)
        }
        // The app waits for one plan. So all of them share its time, and a slow first one leaves some for the others.
        val end = TimeSource.Monotonic.markNow() + timeLimit
        var plansLeft = 1 + (if (passed.isNotEmpty() && skipped.isNotEmpty()) 1 else 0) + (if (passed.isNotEmpty() || skipped.isNotEmpty()) 1 else 0)
        suspend fun make(leftOut: Set<String>, searchesAround: Boolean = true) = create(
            old.trace.request.copy(stops = rest, startBatteryPercent = request.batteryPercent, departure = start.toKotlinInstant(), preferences = wishes.copy(excludedChargers = wishes.excludedChargers + leftOut)),
            old.vehicle, if (searchesAround) replan else replan.run { Replan(correction, road, distanceM, aheadM, headingDeg, onShip, searchesAround = false) }, id, why, passed, skipped, asks, limit = -end.elapsedNow() / plansLeft--,
        )
        var response = make(skipped + passed.map { it.chargerId }, searchesAround = passed.isEmpty())
        // The charger behind the car can be the only one in reach. Then it is right to go back, before one far away. One that the driver skipped comes last.
        for (leftOut in listOfNotNull(skipped.takeIf { passed.isNotEmpty() }, emptySet<String>().takeIf { skipped.isNotEmpty() })) {
            if (!response.plan.works) response = make(leftOut).takeIf { it.plan.status == PlanStatus.OK } ?: response
        }
        trip.lock.withLock {
            // Only for the log and the trace. The plan is ready, and a fault here must not cost the driver his new road.
            try {
                val status = trip.tracker.status()
                trip.note(
                    LiveStep(
                        now.seconds(), StepKind.REPLAN, status.distanceM, request.batteryPercent, status.expectedPercent, replan.correction,
                        detail = "new plan ${response.id}, ${response.plan.status.name.lowercase()}, ${rest.size - 1} stops of the user left",
                    ),
                )
            } catch (e: RuntimeException) {
                log.error("trip {} has no status after its new plan {}", id, response.id, e)
            }
        }
        return response
    }

    /** The charger that the driver asks for with [via], so he wants it after all. */
    private suspend fun chosen(via: Stop?): Set<String> {
        if (via == null) return emptySet()
        val place = LatLon(via.lat, via.lon)
        val here = if (via.chargeHere) chargers.near(listOf(place), SAME_PLACE_M).filter { distanceM(it.position, place) < SAME_PLACE_M }.map { it.id } else emptyList()
        return here.toSet() + setOfNotNull(via.chargeNear?.chargerId)
    }

    /**
     * The stop of the trip that [via] is about, by its number in the plan, with the new wishes. Null for a new place. The app knows the charger
     * near a stop and not the user's place, so the stop keeps its own. An older app does not know the wishes that the stop has either, so without
     * [all] what it does not name stays. In place of a charger in [without] it can be another one that is a short walk from the same place. One further away is a charge
     * stop of its own. A place can be in the trip twice: then it is the visit with this name, or else the next one.
     */
    private fun wished(old: Saved, via: Stop, all: Boolean, without: Set<String>, drivenM: Double): IndexedValue<Stop>? {
        val near = via.chargeNear?.chargerId
        val stops = old.trace.request.stops
        val along = old.response.plan.stops.runningFold(0.0) { sum, stop -> sum + stop.distanceM }.drop(1)
        val planned = old.response.plan.stops.zip(along).withIndex().filter { (_, there) -> there.first.kind == StopKind.STOP }
        val place = LatLon(via.lat, via.lon)
        val same = stops.subList(1, stops.lastIndex).zip(planned).filter { (stop, there) ->
            val visit = there.value.first
            val own = LatLon(stop.lat, stop.lon)
            near != null && visit.walkM != null && (visit.charger?.id == near || visit.charger?.id in without && distanceM(own, place) <= NEAR_STOP_M) ||
                via.chargeHere == stop.chargeHere && via.label == visit.name && (distanceM(own, place) < SAME_PLACE_M || distanceM(LatLon(visit.lat, visit.lon), place) < SAME_PLACE_M)
        }
        val ahead = same.filter { (_, there) -> there.value.second > drivenM - AT_STOP_M }.ifEmpty { same }
        val (stop, there) = ahead.find { it.first.label == via.label } ?: ahead.firstOrNull() ?: return null
        if (all) return IndexedValue(there.index, stop.asking(via.asks))
        // The app sends the stay of the plan with another charger. That is no new wish.
        val stay = via.stayMinutes?.takeIf { it != there.value.first.stayMinutes }
        return IndexedValue(
            there.index,
            stop.copy(
                chargeNear = via.chargeNear, stayCharge = via.stayCharge ?: stop.stayCharge,
                minArrivalPercent = via.minArrivalPercent ?: stop.minArrivalPercent, chargeToPercent = via.chargeToPercent ?: stop.chargeToPercent,
                // A stop has one of the two.
                stayMinutes = stay ?: stop.stayMinutes.takeIf { via.leaveAt == null }, leaveAt = via.leaveAt ?: stop.leaveAt.takeIf { stay == null },
            ),
        )
    }

    /**
     * The user's stops between here and the destination. A charger near a stop that the plan chose stays, so the stop does not jump.
     * Of a stay that has begun only the rest is left. [minutesAt] is how long the car has been at a stop of the plan. All with their number in
     * the plan, and [wished] as the driver wants it now.
     */
    private fun stopsAhead(old: Saved, drivenM: Double, request: ReplanRequest, isSkipped: (Int) -> Boolean, hasLeft: (Int) -> Boolean, wished: IndexedValue<Stop>?, minutesAt: (Int) -> Double): List<Ahead> {
        val stops = old.trace.request.stops
        val along = old.response.plan.stops.runningFold(0.0) { sum, stop -> sum + stop.distanceM }.drop(1)
        val planned = old.response.plan.stops.zip(along).withIndex().filter { (_, there) -> there.first.kind == StopKind.STOP }
        return stops.indices.drop(1).dropLast(1).zip(planned).filter { (_, there) ->
            val (visit, at) = there.value
            if (there.index == request.leaveOut) return@filter false
            if (there.index == wished?.index) return@filter true
            // Never again as a stop that the trip must have. A place of the user near which it charged stays, without the charge.
            if (isSkipped(there.index) && visit.walkM == null) return@filter false
            // At a charger it may still have to charge. Who drives on is done there, also when nobody knows the battery.
            val charges = visit.charger != null && !isSkipped(there.index) && !hasLeft(there.index) && request.batteryPercent < (visit.departurePercent ?: 0.0) - 5
            // Without the charger near a place, the place stays.
            if (visit.charger?.id in request.without && visit.walkM == null) return@filter false
            at > drivenM + if (charges) -AT_STOP_M else AT_STOP_M
        }.map { (number, there) ->
            val (visit, at) = there.value
            val new = wished?.takeIf { it.index == there.index }?.value
            val stop = new ?: stops[number]
            val before = old.trace.asksAt(number)
            val asks = if (new == null) before else new.asks
            // Who changed something else keeps the charger of the plan.
            val sameCharge = asks?.chargeNear == before?.chargeNear && asks?.stayCharge == before?.stayCharge
            val charger = visit.charger?.takeIf { visit.walkM != null && it.id !in request.without && !isSkipped(there.index) }
            // Without a stay the driver waits for the charge. So what is left of it is the stay, and a new plan does not begin it again.
            val charge = visit.chargeMinutes.takeIf { stop.stayMinutes == null && stop.leaveAt == null && visit.walkM != null && (stop.stayCharge ?: old.trace.request.preferences.stayCharge) == StayCharge.ALWAYS }
            val rest = if (at > drivenM + AT_STOP_M) stop else stop.copy(stayMinutes = stop.stayMinutes?.let { (it - minutesAt(there.index)).coerceAtLeast(0.0) } ?: charge?.let { (it - minutesAt(there.index)).coerceAtLeast(1.0) })
            Ahead(there.index, if (charger == null || new != null && (new.chargeNear != null || !sameCharge)) rest else rest.copy(chargeNear = ChargeNear(charger.id, charger.plug)), if (asks?.stayMinutes == null) asks else asks.copy(stayMinutes = rest.stayMinutes))
        }
    }

    /** A stop of the user that is ahead, by its number in the plan, and what he wants there himself. */
    private class Ahead(val index: Int, val stop: Stop, val asks: StopAsks?)

    private fun trip(plan: Saved): Trip {
        // Design 8.5: roads and speeds of Google stay in memory for 24 hours at most.
        dropOldTrips()
        return plan.trip ?: throw NoLiveTrip("This plan has no checked road, or it is older than 24 hours. Make a new plan")
    }

    private fun dropOldTrips() {
        val limit = clock().minus(KEPT_TRIPS)
        synchronized(saved) { saved.values.forEach { if (it.created < limit) it.trip = null } }
    }

    @OptIn(ExperimentalUuidApi::class)
    suspend fun create(request: PlanRequest, vehicle: VehicleProfile, replan: Replan? = null, replanOf: String? = null, why: PlanWhy? = null, passed: List<PassedPlace> = emptyList(), skipped: Set<String> = emptySet(), asks: List<StopAsks?> = emptyList(), limit: kotlin.time.Duration = timeLimit): PlanResponse {
        val landing = if (replan?.onShip == true) null else landing(request, replan?.headingDeg)
        if (landing == null) return make(request, vehicle, replan, replanOf, why, passed = passed, skipped = skipped, asks = asks, limit = limit)
        // The car can only go on from the port. The road of the plan before says nothing about it.
        val port = Stop(landing.port.lat, landing.port.lon, "Ferry port")
        val there = request.copy(stops = listOf(port) + request.stops.drop(1), departure = clock().plusSeconds(landing.seconds.toLong()).toKotlinInstant())
        val note = "You are on ${if (landing.ferry.isBlank()) "a ferry" else "the ferry ${landing.ferry}"}. The plan starts at the port, in about ${(landing.seconds / 60).roundToInt()} minutes"
        return make(there, vehicle, Replan(replan?.correction ?: Correction.NONE, null, onShip = true), replanOf, why, note, passed, skipped, asks, limit)
    }

    /** Where a car on board gets off. A trip for later does not start on a ship. */
    private suspend fun landing(request: PlanRequest, headingDeg: Double?): Landing? {
        if (request.departure?.let { it.toJavaInstant() > clock() + LATER } == true) return null
        val (here, next) = request.stops.map { LatLon(it.lat, it.lon) }
        return try {
            sources.routes.landing(here, headingDeg, next)
        } catch (_: SourceException) {
            null
        }
    }

    /** The stops of the user with what he asked for there. */
    private fun List<PlanStop>.asked(request: PlanRequest, asks: List<StopAsks?>): List<PlanStop> {
        var number = 0
        return map { if (it.kind != StopKind.STOP) it else it.copy(wishes = (++number).let { i -> if (asks.isEmpty()) request.stops[i].asks else asks[i] }) }
    }

    private suspend fun make(request: PlanRequest, vehicle: VehicleProfile, replan: Replan?, replanOf: String?, why: PlanWhy?, note: String? = null, passed: List<PassedPlace> = emptyList(), skipped: Set<String> = emptySet(), asks: List<StopAsks?> = emptyList(), limit: kotlin.time.Duration = timeLimit): PlanResponse {
        dropOldTrips()
        val id = Uuid.generateV7().toString()
        val created = clock()
        val calls = Calls(id, patient = replan == null)
        val planner = Planner(calls.Routes(), calls.Elevation(), calls.Weather(), calls.Chargers(), clock)
        val bestSoFar = AtomicReference<Planned>()
        val planned = try {
            withTimeoutOrNull(limit) { withContext(Dispatchers.Default) { planner.planned(request, vehicle, replan, bestSoFar::set) } }
                ?: bestSoFar.get()
                ?: Planned(Plan(PlanStatus.ERROR, code = SOURCE_UNAVAILABLE, reason = "Planning took too long, more than ${limit.inWholeSeconds} s. Try again later"), null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("plan {} failed", id, e.withoutMessage())
            throw e
        }
        val again = planned.plan.stops.mapNotNull { it.charger }.firstOrNull { it.id in skipped }?.let { skippedNote(it.name) }
        val plan = planned.plan.run { copy(startsOnShip = replan?.onShip == true, note = listOfNotNull(note, again, this.note).joinToString(". ").ifEmpty { null }) }
            .let { plan -> plan.copy(stops = plan.stops.asked(request, asks), alternatives = plan.alternatives.map { it.copy(stops = it.stops.asked(request, asks)) }) }
            .let { amenities?.addTo(it) ?: it }
            .let { cameras?.addTo(it) ?: it }
        val durationMs = calls.passedMs()
        // The time to leave of a plan that arrives by a time is its start, for the drive, the link and a replan.
        val trace = PlanTrace(id, created.toString(), plan.leaveAt?.let { request.copy(departure = it) } ?: request, sourcesName, calls.done.toList(), plan.stops, plan.status, plan.code, plan.reason, durationMs, replanOf, plan.correction, why = why, passed = passed, skipped = skipped, asks = asks)
        // The reason can name a place, so it is only in the trace.
        log.info("plan {} {} {} stops={} calls={} ms={} why={} by={}", id, plan.status.name.lowercase(), plan.code ?: "-", plan.stops.size, trace.calls.size, durationMs, why?.name?.lowercase() ?: "-", why?.run { if (byDriver) "driver" else "yabrp" } ?: "-")
        val trip = planned.drive?.let { Trip(id, plan, it, created, replan != null) }
        metrics.add("yabrp_plans_total", "status", plan.status.name.lowercase())
        metrics.add("yabrp_plan_seconds_sum", amount = durationMs / 1000.0)
        metrics.add("yabrp_plan_seconds_count")
        val response = PlanResponse(id, plan, calls.retryAfterS)
        saved[id] = Saved(response, trace, vehicle, created, trip)
        try {
            store?.let { withContext(Dispatchers.IO) { it.save(StoredPlan(response, trace, vehicle, created.toEpochMilli(), trip != null)) } }
        } catch (e: SQLException) { // A full disk. The user still gets the plan.
            log.error("plan {} is not stored", id, e)
        }
        return response
    }

    /** Passes everything on to the sources and writes down how each call went, without places. */
    private inner class Calls(private val id: String, private val patient: Boolean) {
        private val start = TimeSource.Monotonic.markNow()
        val done = CopyOnWriteArrayList<TracedCall>()

        /** Set when the plan has to do without a country that is still loading. */
        @Volatile
        var retryAfterS: Int? = null

        fun passedMs() = start.elapsedNow().inWholeMilliseconds

        private suspend fun <T> call(source: String, ask: suspend () -> T, describe: (T) -> String): T {
            val startMs = passedMs()
            var result = "stopped"
            try {
                return ask().also { result = "ok, ${describe(it)}" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = (e as? SourceException)?.code ?: e.javaClass.simpleName
                throw e
            } finally {
                val call = TracedCall(source, startMs, passedMs() - startMs, result)
                done += call
                metrics.add("yabrp_source_calls_total", "source", source, "result", result.substringBefore(','))
                log.info("plan {} {} {} ms={}", id, source, result, call.durationMs)
            }
        }

        inner class Routes : RouteSource by sources.routes {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions) =
                call("routes", { sources.routes.route(waypoints, options) }) { route ->
                    "${route.legs.size} legs, ${route.legs.sumOf { it.steps.size }} steps, ${route.legs.sumOf { it.distanceM }.toInt() / 1000} km"
                }

            override suspend fun detours(places: List<Passing>) = call("detours", { sources.routes.detours(places) }) { "${it.size} detours" }
        }

        inner class Elevation : ElevationSource by sources.elevation {
            override suspend fun elevations(points: List<LatLon>) =
                call("elevation", { sources.elevation.elevations(points) }) { "${it.size} heights" }
        }

        inner class Weather : WeatherSource by sources.weather {
            override suspend fun weather(points: List<LatLon>, times: List<Instant>) =
                call("weather", { sources.weather.weather(points, times) }) { "${it.size} forecasts" }
        }

        inner class Chargers : ChargerSource by chargers {
            override suspend fun near(line: List<LatLon>, distanceM: Double) = call("chargers", {
                // A driver on the road does not wait for a new country.
                if (patient && chargers is RoadChargers) chargers.wait(line, chargers.planPatience)
                chargers.near(line, distanceM)
            }) { "${it.size} stations" }

            override suspend fun missing(line: List<LatLon>) = chargers.missing(line)?.also {
                val loading = (chargers as? RoadChargers)?.loading().orEmpty()
                retryAfterS = loading.maxOfOrNull { (it.aboutS - it.sinceS).coerceAtLeast(SOON_S).toInt() }
            }
        }
    }
}
