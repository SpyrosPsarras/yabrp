package yabrp.android.drive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import yabrp.android.NETWORK_CHANGED
import yabrp.android.SLOW_NETWORK
import yabrp.android.ServerException
import yabrp.android.YabrpClient
import yabrp.android.asStop
import yabrp.android.chargesNear
import yabrp.android.clock
import yabrp.android.meals
import yabrp.android.problem
import yabrp.android.withMeals
import yabrp.shared.api.ChargerSearch
import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.PlanWhy
import yabrp.shared.api.ReplanRequest
import yabrp.shared.api.StopVisit
import yabrp.shared.car.CarValues
import yabrp.shared.car.Lesson
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.eastM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.geo.nearest
import yabrp.shared.geo.northM
import yabrp.shared.live.PassedChargers
import yabrp.shared.live.TripTracker
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.Preferences
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopAsks
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.asking
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.atan2

private const val NO_GPS_S = 60

/** So many points more at a charger are a charge, and not a rounded value. */
private const val FILLS_POINTS = 2.0
private const val LIVE_LOST_S = 600
private const val ARRIVED_M = 200.0
private const val END_AFTER_ARRIVAL_S = 1_800

/** After Dismiss, a warning comes back when the arrival gets this much worse. */
private const val WORSE_POINTS = 5.0

/** Ignore of a low battery holds in a new form of the same warning only so long, and while nothing of it gets this much worse or better. See [HeldLow]. */
private const val HOLD_S = 300.0
private const val HOLD_M = 5_000.0
private const val HOLD_WORSE_POINTS = 2.0
private const val HOLD_ROSE_POINTS = 3.0

/**
 * What the driver saw when he tapped Ignore on a low battery (F13, review A V2). The same warning can come back at once under another
 * number, start or kind, and then it asked again. This holds it only for a short time: the same stop, at most [HOLD_S] and [HOLD_M] after
 * the tap, a kind that was low then, the arrival and the lowest point on the way each no more than [HOLD_WORSE_POINTS] worse, and no charge
 * or battery that rose since. After that only the Ignore of that very warning counts, as in v0.10.0. [place] gives the place of a stop.
 */
internal class HeldLow private constructor(
    private val place: String, private val kinds: Set<NoticeKind>, private val arrival: Double, private val lowest: Double,
    private val atS: Double, private val atM: Double, private val battery: Double, private val charges: Int,
) {
    fun holds(notice: Notice, status: LiveStatus, place: (Int?) -> String?): Boolean {
        val stop = status.stops.find { it.index == notice.stopIndex } ?: return false
        return notice.kind in kinds && place(notice.stopIndex) == this.place && stop.arrivalPercent - stop.missingPercent >= arrival - HOLD_WORSE_POINTS &&
            stop.lowestPercent >= lowest - HOLD_WORSE_POINTS
    }

    /** Null when it ends: by time, road, battery or charge, or because a low battery of its stop is one that it does not hold. It never comes back. */
    fun next(status: LiveStatus, nowS: Double, travelledM: Double, charges: Int, place: (Int?) -> String?) = takeIf {
        nowS - atS <= HOLD_S && travelledM - atM <= HOLD_M && status.batteryPercent < battery + HOLD_ROSE_POINTS && charges == this.charges &&
            status.notices.none { it.kind in LOW && place(it.stopIndex) == this.place && !holds(it, status, place) }
    }

    companion object {
        /** For the tap on [notice]. Null when it is no low battery. */
        fun of(notice: Notice, status: LiveStatus, nowS: Double, travelledM: Double, charges: Int, place: (Int?) -> String?): HeldLow? {
            val stop = status.stops.find { it.index == notice.stopIndex }
            val where = place(notice.stopIndex)
            if (notice.kind !in LOW || stop == null || where == null) return null
            val kinds = status.notices.filter { it.kind in LOW && it.stopIndex == notice.stopIndex }.map { it.kind }.toSet() + notice.kind
            return HeldLow(where, kinds, stop.arrivalPercent - stop.missingPercent, stop.lowestPercent, nowS, travelledM, status.batteryPercent, charges)
        }
    }
}

/** Charges since the start of this plan, and one that goes on now. */
private fun chargesOf(state: DriveState, status: LiveStatus) = status.visits.count { (_, visit) -> visit == StopVisit.CHARGED } + if (state.filling) 1 else 0

/** A plan that saves less time is not worth a question. */
private const val WORTH_MINUTES = 3.0

/** A question that can wait goes away by itself. */
private const val OFFER_S = 30

/** So long a plan for more battery that brought nothing counts, unless the battery changed by so much against the plan. */
private const val SURPLUS_AGAIN_S = 1_800.0
private const val SURPLUS_POINTS = 3.0
private const val NEAR_CHARGER_M = 3_000.0

/** After a failed call to the server. */
private const val AGAIN_S = 60.0

/** Before a new road the samples that wait get this long, also when a send is on its way. The road comes first, the rest goes later. */
private const val SAMPLES_FIRST_MS = 5_000L

/** The road service was at its limit when the guess came, so not so often. */
private const val GUESS_S = 120.0

private const val ROAD = "road"

/** An unanswered offer is worked out again after this much road, because the car may have passed its exit. */
private const val OLD_OFFER_M = 8_000.0

/** So far from the place of a new road that did not fit, the car asks again without the rest of the pause. */
private const val AWAY_M = 1_000.0

private const val LONGEST_ROAD_PAUSE_S = 90.0
private const val FARTHEST_ROAD_PAUSE_M = 2_000.0

/** As close as [onRoad] counts the car on a road. */
private const val ON_ROAD_M = 60.0

/** Faster than this the car is not at a charger, also when it is next to one. */
internal const val STANDS_KMH = 10.0

/** So long one tap takes an added stop out again. After that the list of the drive does it. */
private const val UNDO_S = 300.0

/** After a plan that yabrp took by itself, the next one in this time is a question. */
private const val TOOK_S = 300.0

private val LOW = setOf(NoticeKind.LOW_ARRIVAL, NoticeKind.LOW_ON_THE_WAY)

/** Another plan for the rest of the trip, worked out before the driver is asked. */
data class Offer(
    val response: PlanResponse,
    /** Chargers that it adds and that it leaves out. */
    val added: List<PlanStop>,
    val removed: List<PlanStop>,
    /** Against the plan that runs. Below zero it takes longer. */
    val savedMinutes: Double,
    /** From here on the road, in metres of the plan that runs, it is too late to take it. */
    val untilM: Double,
    /** Where the car was. */
    val fromM: Double,
    val sinceUtc: Double,
    /** Null when the driver asked for another charger. */
    val kind: NoticeKind?,
    val wish: (ReplanRequest) -> ReplanRequest = { it },
    /** The new place that the driver asked for. */
    val stop: Stop? = null,
    /** It is about the next turn, not about the rest of the trip. */
    val near: Boolean = false,
) {
    /** The same chargers, and within [WORTH_MINUTES] of the time: for the driver it is the plan that runs. */
    val changesNothing get() = added.isEmpty() && removed.isEmpty() && abs(savedMinutes) < WORTH_MINUTES
}

/** Why a warning has no offer, after the last answer. */
enum class NoOffer { OFFLINE, SLOW, SAME, NO_CHARGER, SERVER }

data class DriveState(
    /** The plan that the car follows. Null without a trip. */
    val plan: PlanResponse? = null,
    val demo: Boolean = false,
    /** Null before the first position or battery value. */
    val status: LiveStatus? = null,
    val position: LatLon? = null,
    /** Why the next arrival is not as planned. */
    val reason: String? = null,
    /** The warning or the good news that the driver has not answered yet. */
    val notice: Notice? = null,
    /** The answer to [notice], or to a wish of the driver. */
    val offer: Offer? = null,
    /** The server works on an offer. */
    val seeking: Boolean = false,
    /** The car left the road, and the server works on a new one. */
    val rerouting: Boolean = false,
    /** So many times in a row it found no road from beside the plan, for example on a ferry that the plan does not have. */
    val noRoad: Int = 0,
    /** The car has not been on the road of this plan yet, because the road begins beside it. */
    val toRoad: Boolean = false,
    /** Where the car drives to, in degrees from the north. Null before it has moved. */
    val headingDeg: Double? = null,
    val speedKmh: Double? = null,
    /** The charger that the car has left, by its place in the stops of the plan. */
    val passed: Int = 0,
    /** What the phone kept about the charge stops when Android ended the app. It counts until the first [status]. */
    val keptVisits: Map<Int, StopVisit> = emptyMap(),
    /** What came out of a replan, or what to do without one. */
    val message: String? = null,
    val replanning: Boolean = false,
    val noGps: Boolean = false,
    /** The car has said nothing for 10 minutes, but did before. */
    val liveLost: Boolean = false,
    val arrived: Boolean = false,
    /** The last battery value came from the driver, not from the car. */
    val typed: Boolean = false,
    /** The car or the driver said at this charger that the battery fills. Standing there is not enough. */
    val filling: Boolean = false,
    /** The charge stop that the car has left without a battery value since. Only the driver knows whether it charged. */
    val unseenCharge: Int? = null,
    /** The car stood near [unseenCharge] and not at it, so it was perhaps at another charger. */
    val unseenInstead: Boolean = false,
    /** Only with a low battery. */
    val urgency: Urgency? = null,
    /** Why the warning has no offer. Null when nothing is known. */
    val noOffer: NoOffer? = null,
    /** The answer for a low battery that came after Ignore. It waits behind a button, because a sheet that opens by itself catches the next tap. */
    val later: Offer? = null,
    /** The next charge stop is one that the driver passed and left. The plan has it only because the car needs it. */
    val leftBefore: Boolean = false,
    /** The stop that the driver has just added. For a while one tap takes it out again. */
    val undo: Stop? = null,
) {
    val running get() = plan != null

    /** The stops ahead. A charger that the car just left is not one of them. */
    val ahead get() = status?.stops.orEmpty().filter { it.index > passed }

    /** At a charger and soon after it. Who has more battery than planned there charged it himself. */
    val justCharged get() = atCharger || plan?.plan?.stops.orEmpty().let { stops -> stops.getOrNull(passed)?.charger != null && (status?.distanceM ?: 0.0) - stops.take(passed + 1).sumOf { it.distanceM } < 10_000 }

    /** The battery does not last, also when the driver dismissed the question. */
    val low get() = status?.notices?.firstOrNull { it.kind in LOW }

    /** What is worth telling. More battery than planned is news only when it makes the trip faster. */
    val news get() = notice?.takeIf { it.kind != NoticeKind.SURPLUS || offer != null }

    /** The road service did not answer for this plan: its roads are straight lines, and there are no turns. */
    val guess get() = plan?.plan?.estimated == true

    /** The driver has to choose. */
    val asks get() = offer != null || news != null
}

/**
 * The trip on the phone (design 11.3 and 11.4). It gets positions and battery values, and works without a signal. It knows nothing
 * of Android. Use it from one thread.
 */
class LiveDrive(
    private val scope: CoroutineScope,
    private val client: () -> YabrpClient,
    private val vehicleId: () -> String?,
    /** A replan made a new plan. */
    private val onPlan: (PlanResponse) -> Unit,
    /** For a plan from here when the server has forgotten the old one. */
    private val wishes: () -> Pair<Preferences, CarValues> = { Preferences() to CarValues() },
    /** What a real drive taught about the car, with the consumption and the battery in kWh that its plans had. */
    private val onLesson: (Lesson, Double, Double) -> Unit = { _, _, _ -> },
    /** The driver lets yabrp replan for a low battery without asking (setting, off by default). */
    private val autoReplan: () -> Boolean = { false },
    /** It took a plan without asking, and these words say so. */
    private val onTaken: (String) -> Unit = {},
    private val outbox: Outbox = Outbox(),
    private val now: () -> Double = { System.currentTimeMillis() / 1000.0 },
) {
    private val mutable = MutableStateFlow(DriveState())
    val state: StateFlow<DriveState> = mutable

    /** The lowest battery value at this charger, and on the road the last one. */
    private var lowestSoc = 100.0
    private var tracker: TripTracker? = null
    private var profile: EnergyProfile? = null
    private var profileVersion = 0
    private var forecast = ""

    /** The dismissed warnings, with the arrival at that moment. */
    private val ignored = mutableMapOf<Triple<NoticeKind, Int?, Double>, Double>()

    /** The short Ignore of a low battery, see [HeldLow]. */
    private var held: HeldLow? = null

    /** The road of this drive so far, over all plans. */
    private var travelledM = 0.0

    /** Why the driver does not see this warning now: Ignore of this very warning (as in v0.10.0), or [held]. */
    private fun LiveStatus.dismissed(notice: Notice) =
        ignored[notice.key].let { it != null && arrival(notice) >= it - WORSE_POINTS } || held?.holds(notice, this, ::chargerAt) == true

    /** For the tests: a low battery is on, and only [held] keeps it from the driver. */
    internal val holds get() = state.value.status?.let { status ->
        status.notices.any { it.kind in LOW && held?.holds(it, status, ::chargerAt) == true && ignored[it.key].let { at -> at == null || status.arrival(it) < at - WORSE_POINTS } }
    } == true

    /** Over all plans of this drive. */
    private var passed = PassedChargers()
    val passedChargers get() = passed.all

    /** Those that the driver skipped with a tap, before the car was there or after it. No plan of this drive has one again when another plan works, and the card never comes back. */
    var skippedChargers = emptySet<String>()
        private set
    private var passedNews = false

    /** True once for each charger that the car drives past, for the voice. */
    fun takePassed() = passedNews.also { passedNews = false }

    private fun chargerAt(stop: Int?) = stop?.let { state.value.plan?.plan?.stops?.getOrNull(it)?.place }

    private val PlanStop.place get() = charger?.id ?: "$lat,$lon"

    /** More battery than planned from a charge that the driver made, see [DriveState.justCharged]. It stays no news. */
    private val known = mutableSetOf<Triple<NoticeKind, Int?, Double>>()

    /** The warnings that the server has an answer for, or not to ask again before that time. */
    /** When a plan for more battery than planned brought nothing, and how much more it was. Each of them costs data. */
    private var nothingNew: Pair<Double, Double>? = null
    private val LiveStatus.more get() = batteryPercent - expectedPercent
    private val asked = mutableMapOf<Triple<NoticeKind, Int?, Double>, Double>()
    private var stoodAt = 0
    private var time = 0.0
    private var fixTime = 0.0
    private var arrivedAt: Double? = null

    /** What the plans before the last replan taught. */
    private var lesson = Lesson()

    /** The time to arrive by, from the plans of this drive, and whether yabrp said that it is late. A replan does not plan slower for it. */
    private var arriveBy: Long? = null
    private var toldLate = false

    /** Only from a real car on a checked road with a forecast. Otherwise nobody knows whether it was the car or the wind. */
    private fun keepLesson() {
        val now = state.value
        val plan = now.plan?.plan ?: return
        if (!now.demo && plan.weatherIncluded && !plan.estimated) tracker?.let { lesson += it.lesson() }
    }

    private fun teach() {
        keepLesson()
        val plan = state.value.plan?.plan
        val reference = plan?.referenceWhPerKm
        val battery = plan?.profile?.batteryWh
        if (reference != null && battery != null && lesson.metres > 0) onLesson(lesson, reference, battery / 1000)
        lesson = Lesson()
    }

    /** The last battery value that the tracker believed, of the car or typed. After a restart of the app the car can be silent. */
    var batterySample: LiveSample? = null
        private set

    /** A [kept] drive goes on where Android ended the app, with what it knew. */
    fun start(response: PlanResponse, demo: Boolean = false, kept: KeptDrive? = null) {
        teach()
        if (response.plan.profile == null || response.plan.status != PlanStatus.OK) {
            mutable.value = DriveState(message = "yabrp has no road for this plan, so it cannot follow it. Plan the trip again.")
            return
        }
        // Its weather was only to try. On the road the forecast counts, and the plan with it can have other stops.
        if (response.plan.weatherToTry && !demo) {
            mutable.value = DriveState(message = TRY_WEATHER)
            return
        }
        time = 0.0
        tookAt = Double.NEGATIVE_INFINITY
        tookRoadAt = Double.NEGATIVE_INFINITY
        mayHaveCharged = false
        passed = PassedChargers(kept?.passedChargers.orEmpty())
        skippedChargers = kept?.skippedChargers.orEmpty()
        passedNews = false
        held = null
        travelledM = 0.0
        refused = 0
        wake()
        // In a demo the clock of the car runs faster than that of the server.
        answerS = FIRST_ANSWER_S * if (demo) DEMO_ANSWER_TIMES else 1
        fixTime = now()
        arriveBy = null
        toldLate = false
        follow(response, kept)
        mutable.value = DriveState(response, demo, toRoad = true, passed = kept?.passed ?: 0, keptVisits = kept?.visits.orEmpty())
        // It counts as it is, as a typed one does. The tracker would not believe one value of the car that is far from the plan.
        batterySample = kept?.battery?.takeIf { it.soc != null && tracker!!.add(it.copy(source = "manual")) }
        if (batterySample?.source == "manual") mutable.update { it.copy(typed = true) }
    }

    private fun follow(response: PlanResponse, kept: KeptDrive? = null) {
        // After the end of the app the tracker knows only what the phone kept, as on the server after a restart.
        tracker = TripTracker(response.plan, kept?.correction ?: response.plan.correction, if (kept == null) emptyMap() else null).also { kept?.visits?.let(it::take) }
        profile = response.plan.profile
        profileVersion = 0
        response.plan.arriveBy?.let { arriveBy = it.toEpochMilliseconds() }
        forecast = forecastChange(null, null)
        before = null
        ignored.clear()
        known.clear()
        nothingNew = null
        asked.clear()
        refusedRoad = null
        nearby = beside(response.plan)
        nearbyUntil = -1.0
        stoodAt = 0
        arrivedAt = null
    }

    /** A drive that cannot start, with the reason. */
    fun refuse(reason: String) = mutable.update { if (it.running) it else DriveState(message = reason) }

    fun stop() {
        teach()
        tracker = null
        before = null
        mutable.value = DriveState()
    }

    /** The user takes the location back: no position that waits goes to the server any more. */
    fun forgetPositions() = outbox.forgetPositions()

    /** A position, a battery value, or both. Without a trip it only goes to the server. */
    fun add(sample: LiveSample) {
        val state = state.value
        if (!state.demo) outbox.add(state.plan?.id, sample)
        val tracker = tracker ?: return
        if (!tracker.add(sample)) return
        time = sample.utc ?: time
        before?.add(sample)
        sample.speed?.let { speed -> mutable.update { it.copy(speedKmh = speed) } }
        if (sample.soc != null) mutable.update { it.copy(typed = sample.source == "manual") }
        if (sample.soc != null) tracker.believed(sample)?.let { batterySample = it }
        if (sample.soc != null) mayHaveCharged = false else if (state.atCharger) mayHaveCharged = true
        val lowest = state.lowest(sample, lowestSoc)
        if (sample.soc != null) lowestSoc = lowest
        mutable.update { it.copy(filling = state.fills(sample, lowest)) }
        val (lat, lon) = sample.lat to sample.lon
        if (lat != null && lon != null) {
            fixTime = time
            val here = LatLon(lat, lon)
            state.position?.let { travelledM += distanceM(it, here) }
            state.position?.takeIf { distanceM(it, here) > 10 }?.let { heading = Math.toDegrees(atan2(eastM(it, here), northM(it, here))) }
            turns(here)
            mutable.update { it.copy(position = here, headingDeg = heading, noGps = false, toRoad = it.toRoad && it.plan?.plan?.let { plan -> onRoad(plan, here) } == false) }
        }
        refresh()
    }

    /** The battery that the tracker believes after a value of the car or of the driver. */
    private fun TripTracker.believed(sample: LiveSample) = status().takeIf { it.batteryLive }?.let {
        LiveSample(time, it.batteryPercent, lat = sample.lat ?: state.value.position?.lat, lon = sample.lon ?: state.value.position?.lon, source = sample.source)
    }

    private fun DriveState.lowest(sample: LiveSample, before: Double) = min(sample.soc ?: 100.0, if (atCharger) before else 100.0)

    private fun DriveState.fills(sample: LiveSample, lowest: Double) =
        atCharger && sample.isCharging != 0 && (filling || sample.isCharging == 1 || sample.soc.let { it != null && it >= lowest + FILLS_POINTS })

    private fun refresh() {
        var status = tracker?.status() ?: return
        // Each new plan has a tracker that knows nothing of the tap.
        if (chargerAt(status.passedChargeStop) in skippedChargers) {
            tracker?.forgetPassed()
            status = tracker?.status() ?: return
        }
        val wasHeld = held
        held = held?.next(status, time, travelledM, chargesOf(state.value, status), ::chargerAt)
        // It ended, so the server may be asked at once.
        if (wasHeld != null && held == null) status.notices.filter { it.kind in LOW }.forEach { asked -= it.key }
        val open = status.notices.filter { notice -> notice.kind != NoticeKind.OFF_ROUTE && !status.dismissed(notice) }
        // It got worse, so the old answer does not count.
        open.forEach { if (ignored.remove(it.key) != null) asked -= it.key }
        if (state.value.copy(status = status).justCharged) open.filter { it.kind == NoticeKind.SURPLUS }.mapTo(known) { it.key }
        val last = status.stops.singleOrNull()
        if (last != null && last.distanceM < ARRIVED_M && arrivedAt == null) arrivedAt = status.utc
        mutable.update {
            it.copy(
                status = status,
                reason = status.why?.let { why -> reason(why, forecast) },
                // On a ferry nobody can do anything about it. It comes back after the port.
                notice = (open.firstOrNull { notice -> notice.kind != NoticeKind.SURPLUS } ?: open.firstOrNull { notice -> notice.key !in known }).takeIf { _ -> it.copy(status = status).atPort.not() },
                // The dongle is silent at a charger, because yabrp does not ask a car that charges, and on a ferry the car is off.
                liveLost = (status.batteryAgeS ?: 0) > LIVE_LOST_S && it.copy(status = status).run { !atCharger && !atPort && !typed },
                arrived = arrivedAt != null,
                unseenCharge = tracker?.unseenCharge,
                unseenInstead = tracker?.instead == true,
                leftBefore = chargerAt(status.chargeStop)?.let(passed::isGone) == true,
            )
        }
        state.value.left(status, stoodAt).let { (left, stood) ->
            stoodAt = stood
            mutable.value = left
        }
        late(status)
        if (hurry(status)) return refresh()
        val now = state.value
        val notice = now.notice
        // The warning is over, so its offer is too. After a ferry the same warning comes back, and then it needs a new one.
        now.offer?.let {
            if (it.kind != null && notice?.kind != it.kind) {
                asked.clear()
                mutable.update { state -> state.copy(offer = null) }
            }
        }
        // The battery is good again, or the exit is behind the car.
        now.later?.let { if (now.low == null || status.distanceM > it.fromM + OLD_OFFER_M || status.distanceM > it.untilM) mutable.update { state -> state.copy(later = null) } }
        state.value.offer?.takeIf(::takes)?.let { return take(it) }
        // Back on a road of the plan, so the next time it is off is a new one. A guess has no road to be back on.
        if (!now.guess && !status.offRoute && status.distanceM > refusedAtM + 1_000) roadPauses.wake()
        // Now the car drives on the road that it was beside, so that answer fits now, or a new one does.
        val here = now.position
        if (here != null && refusedRoad?.let { it.size > 1 && it.nearest(here).distanceM < ON_ROAD_M } == true) {
            refusedRoad = null
            roadPauses.once()
        }
        if (refused > 0 && !now.guess && !status.offRoute && status.distanceM > refusedAtM + 1_000) {
            refused = 0
            mutable.update { it.copy(noRoad = 0) }
        }
        if (status.pastChargeStop && chargerAt(status.chargeStop)?.let(passed::tell) == true) passedNews = true
        // After a charge it is behind him, and later in the trip it is a charger like all others.
        for ((stop, visit) in status.visits) if (visit == StopVisit.CHARGED) chargerAt(stop)?.let { passed.want(it); skippedChargers -= it }
        // Who drives past the charger looks for it, so the road back comes by itself.
        if (status.offRoute || status.pastChargeStop) return reroute(if (status.offRoute) PlanWhy.OFF_ROAD else PlanWhy.PAST_CHARGER)
        if (now.guess) reroute(PlanWhy.GUESS)
        // The warning is over, so a new one asks at once.
        if (notice == null) warningPauses.wake()
        if (notice == null || now.seeking || now.replanning) return
        if (now.offer.let { it != null && (status.distanceM > it.fromM + OLD_OFFER_M || status.distanceM > it.untilM) }) {
            asked -= notice.key
            thinkS = min(thinkS * 2, LONGEST_THINK_S)
            // The server said that the plan stays as it is.
            mutable.update { it.copy(offer = null, noOffer = NoOffer.SAME.takeIf { _ -> now.offer!!.changesNothing }) }
        }
        if (notice.kind == NoticeKind.SURPLUS && nothingNew?.let { (since, more) -> time - since < SURPLUS_AGAIN_S && abs(status.more - more) < SURPLUS_POINTS } == true) return
        if (time >= max(asked[notice.key] ?: 0.0, warningPauses.nextAt(notice.kind, situation()))) seek(notice.kind, if (notice.kind == NoticeKind.SURPLUS) PlanWhy.SURPLUS else PlanWhy.LOW, notice.key)
    }

    /** Says once when the car arrives more than [LATE_MS] after the time to arrive by. A demo has a clock of its own. */
    private fun late(status: LiveStatus) {
        val now = state.value
        val by = arriveBy ?: return
        val plan = now.plan?.plan ?: return
        if (toldLate || now.demo || status.offRoute) return
        val arrival = ((status.utc + minutesLeft(plan, status) * 60) * 1000).toLong()
        if (arrival <= by + LATE_MS) return
        toldLate = true
        val text = "Arrive ${clock(arrival, by)}, ${(arrival - by) / 60_000} min late."
        mutable.update { it.copy(message = listOfNotNull(text, it.message).joinToString(" ")) }
        onTaken(text)
    }

    /** The arrival at the stop of the warning. Below zero it is what is missing. */
    private fun LiveStatus.arrival(notice: Notice) =
        (if (notice.kind == NoticeKind.LOW_ON_THE_WAY) notice.percent else stops.find { it.index == notice.stopIndex }?.let { it.arrivalPercent - it.missingPercent }) ?: 100.0

    /** Charging ends when the car drives away, not with a tap. Also gives the stop where the car stands or [stood] last. */
    private fun DriveState.left(status: LiveStatus, stood: Int): Pair<DriveState, Int> {
        val stop = status.stops.firstOrNull() ?: return this to stood
        val stands = copy(passed = 0).atCharger
        val target = plan?.plan?.stops?.getOrNull(stop.index)?.departurePercent ?: 0.0
        val next = when {
            // It only changed the place, or it came back.
            stands && passed == stop.index && status.batteryPercent < target - WORSE_POINTS && speedKmh == 0.0 -> copy(passed = 0)
            !stands && stood == stop.index && passed != stop.index && stop.distanceM < AT_STOP_M -> copy(passed = stop.index)
            else -> this
        }
        // A place without a charge is behind the car as soon as it drives past. Nobody may drive on without a line until the tracker is sure.
        val place = next.ahead.firstOrNull()?.takeIf { next.ahead.size > 1 && it.distanceM == 0.0 && plan!!.plan.stops[it.index].chargeMinutes == 0.0 && (speedKmh ?: 0.0) >= STANDS_KMH }
        return (if (place == null) next else next.copy(passed = place.index)) to if (stands) stop.index else stood
    }

    private val Notice.key get() = Triple(kind, stopIndex, sinceUtc)

    /** The driver does not want it. A low battery comes back when the arrival at its stop gets clearly worse, other news also after it ended and started again. */
    fun ignore() {
        val now = state.value
        // Only what was in sight: with the answer to a question of the driver the sheet showed that, and the low battery comes after it.
        now.notice?.takeIf { now.offer == null || now.offer.kind != null }?.let { notice ->
            val status = now.status
            ignored[notice.key] = status?.arrival(notice) ?: 0.0
            if (status != null) HeldLow.of(notice, status, time, travelledM, chargesOf(now, status), ::chargerAt)?.let { held = it }
        }
        mutable.update { it.copy(offer = null, later = null) }
        refresh()
    }

    /** The driver opens the answer that came after Ignore, and with it the warning. */
    fun showLater() {
        val offer = state.value.later ?: return
        held = null
        state.value.status?.notices?.forEach { ignored.remove(it.key) }
        mutable.update { it.copy(offer = offer, later = null) }
        refresh()
    }

    fun accept() {
        accept(state.value.offer ?: return)
    }

    /**
     * The drive without the stop that the driver has just added. It goes on behind the one that he sees: its tracker gets each sample and each
     * tap too. So Undo needs no server, and only changes which of the two he sees.
     */
    private inner class Before(val plan: PlanResponse, val tracker: TripTracker) {
        val profile = this@LiveDrive.profile
        val version = profileVersion
        val forecast = this@LiveDrive.forecast
        val lesson = this@LiveDrive.lesson
        val untilS = now() + UNDO_S
        val ignored = this@LiveDrive.ignored.toMutableMap()
        var held = this@LiveDrive.held
        val known = this@LiveDrive.known.toMutableSet()
        val skipped = skippedChargers
        var state = this@LiveDrive.state.value
        var stoodAt = this@LiveDrive.stoodAt
        var lowestSoc = this@LiveDrive.lowestSoc
        var batterySample = this@LiveDrive.batterySample

        fun add(sample: LiveSample) {
            if (!tracker.add(sample)) return
            if (sample.soc != null) tracker.believed(sample)?.let { batterySample = it }
            val lowest = state.lowest(sample, lowestSoc)
            if (sample.soc != null) lowestSoc = lowest
            val (lat, lon) = sample.lat to sample.lon
            state = state.copy(
                speedKmh = sample.speed ?: state.speedKmh, filling = state.fills(sample, lowest),
                toRoad = state.toRoad && (lat == null || lon == null || !onRoad(plan.plan, LatLon(lat, lon))),
            )
            look()
        }

        /** The driver goes on without the charger at [place]. */
        fun goOn(place: String) {
            if (chargerAt(tracker.status().chargeStop) == place) tracker.goOn()
            state.ahead.firstOrNull()?.index?.takeIf { chargerAt(it) == place }?.let { state = state.copy(passed = it) }
            look()
        }

        /** The driver says whether it charged at [place]. */
        fun answer(place: String?, charged: Boolean) {
            if (place != null && chargerAt(tracker.unseenCharge) == place) tracker.answer(charged)
            look()
        }

        private fun chargerAt(stop: Int?) = stop?.let { plan.plan.stops.getOrNull(it)?.place }

        private fun look() {
            val status = tracker.status()
            state = state.copy(status = status)
            // It got worse, so the old answer does not count, also when it gets better again.
            for (notice in status.notices) {
                val arrival = status.arrival(notice)
                if (ignored[notice.key].let { it != null && arrival < it - WORSE_POINTS }) ignored -= notice.key
            }
            held = held?.next(status, time, travelledM, chargesOf(state, status), ::chargerAt)
            if (state.justCharged) status.notices.filter { it.kind == NoticeKind.SURPLUS }.mapTo(known) { it.key }
            val (left, stood) = state.left(status, stoodAt)
            state = left
            stoodAt = stood
        }
    }
    private var before: Before? = null

    /** Takes the stop out that the driver has just added. When the car has left the old road meanwhile, a new one comes as always. */
    fun undo() {
        val back = before ?: return
        val old = state.value
        // Who charged at a charger has not skipped it, also when only the plan that ends has it.
        val charged = old.status?.visits.orEmpty().filterValues { it == StopVisit.CHARGED }.keys.mapNotNull(::chargerAt)
        follow(back.plan)
        tracker = back.tracker
        profile = back.profile
        profileVersion = back.version
        forecast = back.forecast
        lesson = back.lesson
        ignored += back.ignored
        held = back.held
        known += back.known
        skippedChargers += back.skipped - charged.toSet()
        stoodAt = back.stoodAt
        lowestSoc = back.lowestSoc
        batterySample = back.batterySample
        mutable.value = DriveState(
            back.plan, old.demo, position = old.position, typed = old.typed, speedKmh = old.speedKmh, replanning = old.replanning, rerouting = old.rerouting, headingDeg = old.headingDeg, noGps = old.noGps,
            passed = back.state.passed, filling = back.state.filling, toRoad = back.state.toRoad, urgency = back.state.urgency,
        )
        refresh()
        onPlan(back.plan)
    }

    private fun accept(offer: Offer) {
        val old = state.value.plan ?: return
        if ((state.value.status?.distanceM ?: 0.0) > offer.untilM) {
            // The exit is behind the car. The same wish gets a new answer.
            mutable.update { it.copy(offer = null, message = "That exit is behind you. yabrp plans again.") }
            asked.clear()
            return if (offer.kind == null) seek(null, PlanWhy.LATE, adds = offer.stop, near = offer.near, wish = offer.wish) else refresh()
        }
        val undo = offer.stop?.let { tracker?.let { tracker -> Before(old, tracker) } }
        // The driver chose this plan, so a low battery in it is news again.
        held = null
        adopt(offer.response)
        before = undo
        // Only what the driver does not know yet.
        val note = offer.response.plan.note?.takeIf { it != old.plan.note }
        mutable.update { it.copy(message = note?.let { text -> "$text." }, undo = offer.stop) }
    }

    private var tookAt = Double.NEGATIVE_INFINITY

    /** The car was at a charger and has said nothing since. The question about it comes only some way further on. */
    private var mayHaveCharged = false

    /**
     * "By itself": the new plan for a low battery counts without a question. Not a guess, not at a charger, where a slow charge can
     * look like none, not while yabrp asks about a charge, because the answer changes the battery, and not two in a row, because then something is wrong and the driver should look.
     */
    private fun takes(offer: Offer) = autoReplan() && offer.kind in LOW && !offer.response.plan.estimated && time - tookAt > TOOK_S &&
        !mayHaveCharged && state.value.run { !atCharger && unseenCharge == null && notice?.kind == offer.kind }

    private fun take(offer: Offer) {
        accept(offer)
        if (state.value.plan !== offer.response) return
        tookAt = time
        val text = "New plan. " + nextStop(offer.response.plan)
        mutable.update { it.copy(message = listOfNotNull(text, it.message).joinToString(" ")) }
        onTaken(text)
    }

    /** Asks for a plan without the charger [id]. */
    fun without(id: String) = seek(null, PlanWhy.CHARGER) { it.copy(without = setOf(id)) }

    /** Asks for a plan without the stop number [index] of the user. The server has to take the field, see [yabrp.android.takes]. */
    fun leaveOut(index: Int) = seek(null, PlanWhy.PLACE) { it.copy(leaveOut = index) }

    /** Adds a stop to the trip, before all others. */
    fun goTo(place: Stop) = seek(null, PlanWhy.PLACE, adds = place) { it.copy(via = place) }

    /** Another way to what the trip has already: a road, a charger instead of the next one, or a wish for the next stop. [near] when the driver has to judge the next turn. */
    fun via(place: Stop, near: Boolean = false) = seek(null, PlanWhy.PLACE, near = near) { it.copy(via = place) }

    /** The next stop with all that the driver wants there now. */
    fun wish(stop: Stop) = seek(null, PlanWhy.PLACE) { it.copy(via = stop, allWishes = true) }

    /** The driver looks for a charger on the spot, so the answer comes without a question. [missing] is the charger that is not there. */
    fun goNow(place: Stop, missing: String? = null) = seek(null, PlanWhy.OTHERS, now = true) { it.copy(via = place, without = it.without + setOfNotNull(missing)) }

    /** Works out the rest of the trip and shows it as a question. */
    private fun seek(kind: NoticeKind?, why: PlanWhy, key: Triple<NoticeKind, Int?, Double>? = null, now: Boolean = false, adds: Stop? = null, near: Boolean = false, wish: (ReplanRequest) -> ReplanRequest = { it }) {
        val old = state.value
        val plan = old.plan ?: return
        if (old.status == null || old.position == null || old.seeking) return
        key?.let { asked[it] = Double.MAX_VALUE }
        mutable.update { it.copy(seeking = true) }
        val before = networks
        seeking = scope.launch {
            var message: String? = null
            var failed = false
            var none: NoOffer? = null
            val offer = try {
                // Near the last charger there is no time for a long look ahead.
                val answer = planAhead(plan, if ((old.urgency?.level ?: 0) > 0) THINK_S else thinkS, fromHere = now, why = why, wish = wish)
                val problem = answer?.let { problem(it.response.plan) }
                if (problem != null && kind == null) message = "${problem.second} The old plan stays."
                if (answer == null && kind == null) message = TOO_LATE
                // Too late for the car twice: the answer was slow.
                none = if (answer == null) NoOffer.SLOW else if (answer.response.plan.status == PlanStatus.ERROR) NoOffer.SERVER else if (problem != null) NoOffer.NO_CHARGER else null
                if (answer != null && problem == null) offer(plan.plan, answer, kind, wish).copy(stop = adds, near = near) else null
            } catch (e: ServerException) {
                if (kind == null) message = if (e.code == "UNREACHABLE") "${if (e.message?.startsWith(SLOW_NETWORK) == true) SLOW_NETWORK else "No connection to your server."} The old plan stays." else e.message
                failed = true
                none = if (e.code != "UNREACHABLE" && e.code != NETWORK_CHANGED) NoOffer.SERVER else if (e.message?.startsWith(SLOW_NETWORK) == true) NoOffer.SLOW else NoOffer.OFFLINE
                null
            }
            // No plan works from here, or none that changes anything for the driver. A few minutes later one may, and later still when
            // nothing changes. A new plan that does not end the warning starts no new count. A call that failed brought no answer, and
            // one that failed between two networks goes out again at once.
            if (offer == null || offer.changesNothing) key?.let {
                asked -= it
                if (failed) asked[it] = if (networks != before) 0.0 else time + AGAIN_S else warningPauses.missed(it.first, time, situation())
            }
            // The trip ended, or it has another plan now.
            if (state.value.plan !== plan) return@launch mutable.update { it.copy(seeking = false) }
            val good = offer != null && (kind != NoticeKind.SURPLUS || offer.savedMinutes >= WORTH_MINUTES)
            // The driver chose already, so nothing may look like a question.
            if (now && good) {
                mutable.update { it.copy(seeking = false) }
                return@launch accept(offer!!)
            }
            if (good && takes(offer!!)) {
                mutable.update { it.copy(seeking = false) }
                return@launch take(offer)
            }
            if (kind == NoticeKind.SURPLUS) nothingNew = if (good) null else time to old.status.more
            // The driver tapped Ignore while it was on its way.
            val late = kind != null && state.value.notice == null
            mutable.update {
                it.copy(
                    seeking = false, offer = if (good && !late) offer else it.offer, later = if (good && late && kind in LOW) offer else it.later,
                    message = message ?: it.message, noOffer = if (kind == null) it.noOffer else none,
                )
            }
            // More battery than planned is no question when nothing gets faster.
            if (kind == NoticeKind.SURPLUS && offer != null && !good) ignore() else refresh()
        }
    }

    private fun offer(old: Plan, answer: Answer, kind: NoticeKind?, wish: (ReplanRequest) -> ReplanRequest): Offer {
        val (response, status, untilM) = answer
        val before = status.stops.filter { it.index > state.value.passed }.map { old.stops[it.index] }.filter { it.charger != null }
        val after = response.plan.stops.filter { it.charger != null }
        fun List<PlanStop>.without(others: List<PlanStop>) = filter { stop -> others.none { it.charger!!.id == stop.charger!!.id } }
        return Offer(response, after.without(before), before.without(after), minutesLeft(old, status) - (response.plan.totals?.totalMinutes ?: 0.0), untilM, status.distanceM, now(), kind, wish)
    }

    /**
     * The car left the road, or the road is a guess, so it gets a new one without a question. Never a guess: that one has no turns, and it
     * begins at the car wherever that is, so it would win against every real road.
     */
    fun reroute(why: PlanWhy = PlanWhy.OFF_ROAD) {
        val now = state.value
        val plan = now.plan ?: return
        if (now.status == null || now.position == null || now.rerouting || now.replanning || now.atPort || time < roadPauses.nextAt(ROAD, situation())) return
        if (time < failedUntil) return
        if (time < tookRoadAt + NEXT_ROAD_S && !turned && now.status.let { it.offRoute || now.guess || it.distanceM < FOLLOWED_M }) return
        // He did not take the way back either, so it goes on without that charger.
        val next = chargerAt(now.status.chargeStop)
        if (next != null && !passed.leadsTo(next, now.status.chargeStopM ?: 0.0, now.status.pastChargeStop)) {
            tracker?.goOn()
            before?.goOn(next)
            tracker?.let { gone -> mutable.update { it.copy(status = gone.status()) } }
        }
        val old = state.value
        if (old.status == null) return
        mutable.update { it.copy(rerouting = true) }
        val before = networks
        scope.launch {
            var failed = false
            val response = try {
                // The first time it asks once more, because the car has gone on. After that the server has said all it knows.
                planAhead(plan, tries = if (refused == 0) 2 else 1, fromHere = nearCharger(plan, old.status) != null, why = why) { request -> nearCharger(plan, old.status)?.let { request.copy(via = it) } ?: request }?.response?.takeIf { problem(it.plan) == null && !it.plan.estimated }
            } catch (_: ServerException) {
                // Cut, timed out, unreachable, another network or an error: no whole answer, so no refusal either.
                unreachable = true
                failed = true
                null
            }
            // A real road instead of a guess must not wait long. A road that the car took and then left is no refusal: the driver needs the
            // next one. A call that failed asks again after 10, 20, 40, then every 60 s, and at once with a network or another call that comes through.
            if (failed) {
                failedUntil = if (networks != before) 0.0 else time + min(FAILED_S * 2.0.pow(fails++), MOST_FAILED_S)
                return@launch mutable.update { it.copy(rerouting = false) }
            }
            fails = 0
            // On a slow line the car can be far past the charger when the way back comes, or it has charged there. Then the trip goes on from here.
            val asked = old.status.chargeStop
            val now = state.value
            if (asked != null && now.plan === plan && now.status?.chargeStop != asked && response?.plan?.stops?.firstOrNull { it.charger != null }?.place == chargerAt(asked)) {
                roadPauses.wake()
                mutable.update { it.copy(rerouting = false) }
                if (now.status?.visits?.get(asked) == StopVisit.SKIPPED) reroute(why)
                return@launch
            }
            when {
                // The caps of a moving car hold here too.
                plan.plan.estimated -> roadPauses.missed(ROAD, time, situation(), GUESS_S)
                response != null -> roadPauses.wake()
                else -> roadPauses.missed(ROAD, time, situation())
            }
            refused = if (response == null) refused + 1 else 0
            refusedAtM = if (response != null && state.value.plan === plan) 0.0 else old.status.distanceM
            if (response != null && state.value.plan === plan) {
                next?.let(passed::leadsBack)
                adopt(response)
                // Nobody asked for this plan, so without a word he would not know why the charger is back.
                skippedBefore(response.plan, plan.plan)?.let { name ->
                    val why = "You need $name. You skipped it, but no plan works without it."
                    mutable.update { it.copy(message = why) }
                    onTaken(why)
                }
                tookRoadAt = time
                tookHeading = heading
                turnFrom = null
                turned = false
            }
            mutable.update { it.copy(rerouting = false, noRoad = refused) }
        }
    }

    /** The next charge stop, when the car is near it and has not been there. A new road then leads to it, and not on without a charge. */
    private fun nearCharger(plan: PlanResponse, status: LiveStatus) =
        status.chargeStop?.takeIf { (status.chargeStopM ?: Double.MAX_VALUE) < NEAR_CHARGER_M }?.let { charger(plan, it) }

    private fun charger(plan: PlanResponse, index: Int) = plan.plan.stops[index].asStop()

    /**
     * The driver leaves stop number [index] without a charge, or has charged there and does not [skips] it. Only that one: another plan can
     * have come meanwhile.
     */
    fun goOn(index: Int, skips: Boolean = true) {
        if (state.value.ahead.firstOrNull()?.index != index) return
        if (state.value.status?.chargeStop == index) tracker?.goOn()
        val stop = state.value.plan!!.plan.stops[index]
        if (skips && stop.charger != null && tracker?.status()?.visits?.get(index) != StopVisit.CHARGED) skippedChargers += stop.place
        mutable.update { it.copy(passed = index) }
        before?.goOn(stop.place)
        refresh()
    }

    /** Back to the charger that the car has passed. It comes as a question, with the time it costs. */
    fun backToCharger() {
        val now = state.value
        val stop = now.status?.passedChargeStop ?: return
        chargerAt(stop)?.let(passed::want)
        via(charger(now.plan ?: return, stop), near = true)
        wayBack = seeking.takeIf { state.value.seeking }
    }

    /** The answer for a question of the driver or a warning that is on its way, and the one for the way back. */
    private var seeking: Job? = null
    private var wayBack: Job? = null

    /**
     * The driver goes on without the charger that the car has passed, for this drive. Only a car that needs it gets a plan with it again. A
     * way back that is on its way must not come as a question any more.
     */
    fun goOnWithout() {
        if (state.value.seeking && wayBack != null && wayBack === seeking) {
            seeking?.cancel()
            mutable.update { it.copy(seeking = false) }
        }
        wayBack = null
        chargerAt(state.value.status?.passedChargeStop)?.let { passed.leave(it); skippedChargers += it }
        tracker?.forgetPassed()
        refresh()
    }

    /** Up to where on the line of the plan the turns may go. */
    val lineEndM get() = tracker?.lineEndM

    /** Before the same question goes out again: one for the warnings, one for a new road. */
    private val warningPauses = Pauses()
    /** A car that drives without turns ahead waits at most 90 s or 2 km for its next road. An answer is about 28 KB. */
    private val roadPauses = Pauses(awayM = AWAY_M, longestS = LONGEST_ROAD_PAUSE_S, farthestM = FARTHEST_ROAD_PAUSE_M)

    private fun situation() = state.value.let {
        Situation(it.status?.batteryPercent ?: 0.0, (it.status?.visits?.count { (_, visit) -> visit == StopVisit.CHARGED } ?: 0) + if (it.filling) 1 else 0, it.position, (it.speedKmh ?: 0.0) >= STANDS_KMH)
    }

    /** The road of the last new road that did not fit where the car was, for example because it was beside any road. */
    private var refusedRoad: List<LatLon>? = null

    /** A call that did not come through. The next one that does means that the network is back. */
    private var unreachable = false

    /** Goes up with each network that comes. */
    private var networks = 0

    /** A new road that failed without an answer of the server, and until when the next one waits. */
    private var fails = 0
    private var failedUntil = 0.0

    /** A tap of the driver: the next question goes out at once. */
    fun wake() {
        warningPauses.wake()
        roadPauses.wake()
        fails = 0
        failedUntil = 0.0
    }

    /**
     * The phone has a network again: Android says so, or a call came through after one that did not. Between Wi-Fi and the mobile network
     * there is often none for some seconds, and what failed then must not wait for the pause after a failure.
     */
    fun online() {
        networks++
        wake()
        asked.entries.removeAll { it.value != Double.MAX_VALUE }
        refresh()
    }

    /** New roads in a row that did not fit where the car is. */
    private var refused = 0
    private var refusedAtM = 0.0

    /** Follows a new plan from here. */
    private fun adopt(response: PlanResponse) {
        val old = state.value
        val status = old.status ?: return
        val here = old.position ?: return
        keepLesson()
        // The driver asked for this one after all, and where he asked to go is the first stop.
        response.plan.stops.getOrNull(1)?.takeIf { it.kind == StopKind.STOP }?.let { skippedChargers -= it.place }
        follow(response)
        mutable.update { DriveState(response, it.demo, position = it.position, typed = it.typed, speedKmh = it.speedKmh, replanning = it.replanning, rerouting = it.rerouting, headingDeg = it.headingDeg, toRoad = !response.plan.startsOnShip && !onRoad(response.plan, here)) }
        // The plan starts at this battery %. Only a value of the car may count as live.
        val first = LiveSample(time, status.batteryPercent.takeIf { status.batteryLive }, lat = here.lat, lon = here.lon, source = if (old.typed) "manual" else null)
        tracker?.add(first)
        batterySample = first
        refresh()
        onPlan(response)
    }

    /** The driver read the battery on the dashboard. */
    fun type(percent: Int) {
        val state = state.value
        add(LiveSample(if (state.demo) time else now(), percent.toDouble(), lat = state.position?.lat, lon = state.position?.lon, source = "manual"))
    }

    /** The car left the stop of [DriveState.unseenCharge] with this much, and has driven on since. */
    fun charged(percent: Int) {
        val now = tracker?.afterCharge(percent.toDouble()) ?: percent.toDouble()
        before?.answer(chargerAt(tracker?.unseenCharge), charged = true)
        tracker?.answer(charged = true)
        type(now.roundToInt())
    }

    /** It did not charge at the stop of [DriveState.unseenCharge]. */
    fun notCharged() {
        before?.answer(chargerAt(tracker?.unseenCharge), charged = false)
        tracker?.answer(charged = false)
        mayHaveCharged = false
        refresh()
    }

    /** The driver says that the car charges here. That counts until it moves, and the warning about the battery is answered. */
    fun charges() {
        val state = state.value
        val here = state.position ?: return
        add(LiveSample(if (state.demo) time else now(), lat = here.lat, lon = here.lon, isCharging = 1, source = "manual"))
        ignore()
    }

    fun clearMessage() = mutable.update { it.copy(message = null) }

    /** Call it every few seconds with the time now. */
    fun tick(utc: Double) {
        if (!state.value.running) return
        if (arrivedAt.let { it != null && utc - it > END_AFTER_ARRIVAL_S }) return stop()
        if (before?.let { utc > it.untilS } == true) {
            before = null
            mutable.update { it.copy(undo = null) }
        }
        state.value.offer?.let { if (it.kind == NoticeKind.SURPLUS && now() - it.sinceUtc > OFFER_S) ignore() }
        if (!state.value.demo) mutable.update { it.copy(noGps = utc - fixTime > NO_GPS_S && !it.atPort) }
    }

    fun replan() {
        val old = state.value
        val plan = old.plan ?: return
        val status = old.status
        val here = old.position
        if (old.replanning) return
        if (status == null || here == null) return mutable.update { it.copy(message = "No position yet, so there is nothing to plan from. Wait for GPS.") }
        mutable.update { it.copy(replanning = true, message = null) }
        scope.launch {
            val message = try {
                val answer = planAhead(plan, why = PlanWhy.REPLAN) { it }
                val response = answer?.response
                val problem = response?.let { problem(it.plan) }
                when {
                    state.value.plan !== plan -> null // The trip ended while the server was thinking.
                    response == null -> TOO_LATE
                    problem != null -> "${problem.second} The old plan stays."
                    else -> {
                        held = null
                        adopt(response)
                        "New plan. " + nextStop(response.plan) + response.plan.note?.takeIf { it != plan.plan.note }?.let { " $it." }.orEmpty()
                    }
                }
            } catch (e: ServerException) {
                if (e.code == "UNREACHABLE") offlineAdvice(plan.plan, status) else e.message
            }
            // Also when another plan came meanwhile, or Replan and the new roads after a missed turn would wait for ever.
            mutable.update { it.copy(message = message ?: it.message, replanning = false) }
        }
    }

    /** A new plan that the car can still take, and where it was asked for. [untilM] is infinite when the plan does not work. */
    private data class Answer(val response: PlanResponse, val status: LiveStatus, val untilM: Double)

    /** How long the last answer took, by the clock of the car. */
    private var answerS = FIRST_ANSWER_S

    /**
     * Plans from where the car will be. When the answer comes too late for the first new turn, it asks once more, now that it knows
     * how long the server takes. Null when that was too late too. With [fromHere] the driver needs a road from this place, whatever it is.
     */
    private suspend fun planAhead(plan: PlanResponse, thinkS: Double = 0.0, tries: Int = 2, fromHere: Boolean = false, why: PlanWhy, wish: (ReplanRequest) -> ReplanRequest): Answer? {
        if (why.byDriver) wake()
        repeat(tries) {
            val old = state.value
            val status = old.status ?: return null
            val here = old.position ?: return null
            val since = time
            val ahead = if (fromHere || status.offRoute || status.pastChargeStop || lostRoad(old)) 0.0 else leadM(old.speedKmh, answerS, thinkS)
            val heading = heading.takeIf { ahead == 0.0 && (old.speedKmh ?: 0.0) >= STANDS_KMH }
            val response = plan(plan, status, here, why) { request -> wish(request.copy(aheadM = ahead, headingDeg = heading)) }
            // A call came through, so the network is back for the one that failed.
            if (unreachable) {
                unreachable = false
                scope.launch { online() }
            }
            // Never below the first guess: one fast answer said nothing about the next one, and a slow line would then answer too late.
            answerS = max(FIRST_ANSWER_S * if (old.demo) DEMO_ANSWER_TIMES else 1, time - since)
            val now = state.value
            val then = now.status
            if (now.plan !== plan || then == null || problem(response.plan) != null) return Answer(response, status, Double.MAX_VALUE)
            // Nobody can miss the first turn on a ship. And a real road is better than a guess, also when the car has to drive to it first.
            if (fromHere || response.plan.startsOnShip || plan.plan.estimated && !response.plan.estimated) return Answer(response, status, Double.MAX_VALUE)
            if (ahead == 0.0) {
                // It stands, or it is beside the road and follows whatever road it is on.
                if ((now.speedKmh ?: 0.0) < STANDS_KMH || now.position?.let { onRoad(response.plan, it) } == true) return Answer(response, status, status.distanceM + OLD_OFFER_M)
            } else if (!then.offRoute && !lostRoad(now)) {
                lastChanceM(plan.plan, response.plan, then.distanceM - status.distanceM, now.speedKmh ?: 0.0, then.batteryPercent)?.let { return Answer(response, status, status.distanceM + it) }
            }
            refusedRoad = decodePolyline(response.plan.polyline)
        }
        return null
    }

    private var thinkS = THINK_S
    private var heading: Double? = null

    /**
     * A new road that the car took and left again is no refusal, but the next one waits [NEXT_ROAD_S], or a car beside the road asks every
     * few seconds. Not when the car followed the new road, or turned into another one: more than [TURNED_DEG] from the heading then, for [TURNED_M].
     */
    private var tookRoadAt = Double.NEGATIVE_INFINITY
    private var tookHeading: Double? = null
    private var turnFrom: LatLon? = null
    private var turned = false

    private fun turns(here: LatLon) {
        val (now, then) = (heading ?: return) to (tookHeading ?: return)
        if (abs((now - then + 540) % 360 - 180) <= TURNED_DEG) turnFrom = null
        else if (distanceM(turnFrom ?: here.also { turnFrom = it }, here) >= TURNED_M) turned = true
    }

    /** Beside the road of the plan, but not yet the kilometre of [LiveStatus.offRoute]. */
    private fun lostRoad(now: DriveState) = now.rerouting

    /** The places to charge beside the road ahead, and up to where they are known. */
    private var nearby = emptyList<Beside>()
    private var nearbyUntil = -1.0
    private var looking = false

    /** The last question about them failed. */
    private var lookFailed = false

    /** With a low battery: how bad is it, and which charger is the last one in reach. The question comes back when it gets worse. */
    private fun hurry(status: LiveStatus): Boolean {
        val now = state.value
        val low = now.low
        if (low == null) {
            thinkS = THINK_S
            if (now.urgency != null) mutable.update { it.copy(urgency = null) }
            return false
        }
        val tracker = tracker ?: return false
        val stop = status.stops.find { it.index == low.stopIndex } ?: return false
        if (nearbyUntil < status.distanceM && !looking) look(status, stop.distanceM)
        val batteryWh = profile?.batteryWh ?: return false
        val new = urgency(status, stop.index, nearby, nearbyUntil >= status.distanceM, now.urgency?.level ?: 0, BESIDE_WH_PER_M / batteryWh * 100, tracker::percentAt)
        // Without an answer the battery and the road are as they were, so an ignored warning stays ignored.
        val worse = (new?.level ?: 0) > (now.urgency?.level ?: 0) && !(lookFailed && now.urgency?.looks == true)
        mutable.update { it.copy(urgency = new) }
        if (!worse) return false
        val wasHeld = held != null
        held = null
        // It asks the server again at once, for the plan of the question that comes back.
        if (ignored.remove(low.key) == null && !wasHeld) return false
        asked -= low.key
        return true
    }

    private fun look(status: LiveStatus, ahead: Double) {
        val plan = state.value.plan ?: return
        val vehicle = vehicleId() ?: return
        looking = true
        scope.launch {
            val (start, line) = part(plan.plan, status.distanceM, status.distanceM + ahead)
            val found = try {
                client().chargers(ChargerSearch(vehicle, encodePolyline(line), withinM = 3_000.0, minKw = 40.0))
            } catch (_: ServerException) {
                null
            }
            looking = false
            lookFailed = found == null
            if (state.value.plan !== plan) return@launch
            // Without a signal it tries again a few km further on.
            nearbyUntil = status.distanceM + if (found == null) 5_000.0 else ahead
            if (found != null) nearby = beside(found, start) + beside(plan.plan)
            // At once, or the page says that it looks until the next position, and a tap on Ignore before that brings the same page back.
            refresh()
        }
    }

    private suspend fun plan(old: PlanResponse, status: LiveStatus, here: LatLon, why: PlanWhy, wish: (ReplanRequest) -> ReplanRequest = { it }) =
        ask(old, status, here, why, wish).withMeals(old.plan.meals(from = state.value.passed + 1))

    private suspend fun ask(old: PlanResponse, status: LiveStatus, here: LatLon, why: PlanWhy, wish: (ReplanRequest) -> ReplanRequest): PlanResponse {
        val asked = wish(ReplanRequest(here.lat, here.lon, status.batteryPercent, status.correction, profileVersion, status.distanceM, skipped = skippedChargers))
        // The samples that wait go first, or the server's trip, which is at the replan then, drops them from its history. A forecast in
        // the answer comes again with the next call.
        withTimeoutOrNull(SAMPLES_FIRST_MS) { outbox.send(client(), profileVersion, now(), force = true, ::visits) }
        try {
            // The old network took the first question with it. The new one gets it again at once, not after the pause of a failure. A drive that ended meanwhile asks nothing.
            return try { client().replan(old.id, asked, why) } catch (e: ServerException) { if (e.code == NETWORK_CHANGED && state.value.plan === old) client().replan(old.id, asked, why) else throw e }
        } catch (e: ServerException) {
            // The server keeps plans in memory, so it forgets them when it restarts.
            val vehicle = vehicleId()
            // The drive can have ended meanwhile, and then its position goes nowhere.
            if (e.code !in FORGOTTEN || vehicle == null || state.value.plan !== old) throw e
            val ahead = old.plan.stops.withIndex().filter { (i, stop) -> i != asked.leaveOut && (stop.charger == null || stop.chargesNear) && status.stops.any { it.index == i && it.distanceM > ARRIVED_M } }
            // A wish for a stop that the trip has is no stop more.
            val meant = asked.via?.let { via -> ahead.find { (_, stop) -> stop.chargesNear && stop.charger!!.id == via.chargeNear?.chargerId || stop.name == via.label && distanceM(LatLon(stop.lat, stop.lon), LatLon(via.lat, via.lon)) < SAME_PLACE_M } }
            val via = asked.via?.let { if (asked.allWishes || it.stayMinutes != null || it.leaveAt != null) it else it.copy(stayMinutes = meant?.value?.stayMinutes) }
            val rest = ahead - setOfNotNull(meant)
            val (preferences, car) = wishes()
            // What the driver just chose is in the new plan too: the place to go to first, and the chargers to leave out.
            val fresh = client().plan(
                PlanRequest(
                    listOf(Stop(here.lat, here.lon, "Your position")) + listOfNotNull(via) + rest.map { (_, stop) -> 
                        if (stop.chargesNear && stop.charger!!.id !in asked.without + asked.skipped) stop.asStop().copy(minArrivalPercent = stop.wishes?.minArrivalPercent, chargeToPercent = stop.wishes?.chargeToPercent, leaveAt = stop.wishes?.leaveAt)
                        else Stop(stop.lat, stop.lon, stop.name).asking(stop.wishes ?: StopAsks(stayMinutes = stop.stayMinutes)).let { one -> if (one.chargeNear?.chargerId in asked.without + asked.skipped) one.copy(chargeNear = null) else one }
                    }, status.batteryPercent, vehicle,
                    // On the road the forecast counts, never weather to try.
                    preferences = preferences.copy(excludedChargers = preferences.excludedChargers + asked.without, weather = null, month = null), car = car,
                ),
                why,
            )
            if (fresh.plan.stops.none { it.kind == StopKind.CHARGER && it.charger?.id in asked.skipped }) return fresh
            // Only a replan can leave a charger out and still take it when no other plan works.
            return try { client().replan(fresh.id, asked.copy(leaveOut = null, allWishes = false, distanceM = 0.0, profileVersion = 0), why) } catch (_: ServerException) { fresh }
        }
    }

    private fun visits(planId: String) = state.value.takeIf { it.plan?.id == planId }?.status?.visits.orEmpty()

    /** Sends what waits, or what the server wants now. Call it every 30 seconds, and when a trip ends. */
    suspend fun flush() {
        val reply = outbox.send(client(), profileVersion, now(), force = !state.value.running, ::visits) ?: return
        // The samples came through, so the network is back.
        if (unreachable) {
            unreachable = false
            online()
        }
        val new = reply.profile
        if (reply.planId != state.value.plan?.id || new == null) return
        forecast = forecastChange(profile, new)
        profile = new
        profileVersion = reply.profileVersion
        tracker?.use(new)
        refresh()
    }
}

/** A stop of the plan comes back from the page of the stop with the same place. */
private const val SAME_PLACE_M = 30.0
private const val LATE_MS = 10 * 60_000L
private const val NEXT_ROAD_S = 30.0
private const val FAILED_S = 10.0
private const val MOST_FAILED_S = 60.0
private const val FOLLOWED_M = 200.0
private const val TURNED_DEG = 60.0
private const val TURNED_M = 50.0
private const val TOO_LATE = "The car was past the first new turn before the plan came, two times. The old plan stays. Tap again."
private const val BESIDE_WH_PER_M = 0.2

/** The road of a plan between two places, with a point about every 200 m, and where its first point is. */
private fun part(plan: Plan, fromM: Double, toM: Double): Pair<Double, List<LatLon>> {
    val line = decodePolyline(plan.polyline)
    val along = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
    val scale = (plan.profile?.distanceM?.sum() ?: 1) / max(along.last(), 1.0)
    var last = -1_000.0
    val points = line.indices.filter { i -> (along[i] * scale in fromM..toM && along[i] - last >= 200).also { if (it) last = along[i] } }.ifEmpty { listOf(line.lastIndex) }
    return along[points.first()] * scale to points.map(line::get)
}

val FORGOTTEN = setOf("NOT_FOUND", "NO_LIVE")
