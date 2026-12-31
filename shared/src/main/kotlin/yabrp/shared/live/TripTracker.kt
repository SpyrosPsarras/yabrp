package yabrp.shared.live

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import yabrp.shared.api.ArrivalChange
import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.SlowerAdvice
import yabrp.shared.api.StopForecast
import yabrp.shared.api.StopVisit
import yabrp.shared.car.Lesson
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.Spot
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StopKind
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The battery % and the model are compared once in this much road. */
private const val LEARN_EVERY_M = 700.0

/** The first comparison after a start needs more road, because the rounding of the battery is most of what it sees. */
private const val LEARN_FIRST_M = 3 * LEARN_EVERY_M

/**
 * The battery % of the car is right to about this many points. Rounding is 0.3 of it. The rest is delay: 30 seconds late on a
 * climb is almost a point, and it stays for many km.
 */
private const val BATTERY_NOISE = 1.4

/** The same error stays in the next values, so a bit more road is not a new look at the battery. Each comparison counts with this doubt. */
private const val COMPARE_NOISE = 2.0

// Two assumptions. The first real drives must replace them, see "What a drive in the car must measure" in docs/development.md.

/**
 * How old the battery value of a car is, in seconds. On a steep climb 30 seconds hide more than a point, so the value is moved to now
 * before it is compared. With 20, simulated cars that are 30 seconds late still get each warning before the top, and those that are
 * 5 seconds late get few false ones.
 */
const val LATE_S = 20.0

/**
 * A climb ahead counts for this much more in the warnings, until the car has shown how it climbs. Nothing on a flat road tells whether
 * the motor or the battery is a bit worse than the profile, and at the top it is too late. For 900 m it is 0.7 battery points.
 */
private const val CLIMB_CARE = 0.05

/** After this much, about 300 m of climbing, a third of [CLIMB_CARE] is left, and what the car really used is in the driving factor. */
private const val CLIMB_SHOWN_WH = 1_500.0

/** The power counts as the one of now within this. It is smoothed over [POWER_MEAN_S], because it jumps with each bump. */
private const val POWER_FRESH_S = 15.0
private const val POWER_MEAN_S = 30.0

/** Before the trip, two out of three cars are within this share of the model. */
private const val DRIVING_SPREAD = 0.15

/** How far the consumption drifts on 20 km. It sets how fast old road is forgotten. */
private const val DRIFT_PER_20_KM = 0.03

/** The model of hills is right to this share. */
private const val HILL_NOISE = 0.1
internal const val MIN_DRIVING = 0.7
internal const val MAX_DRIVING = 1.6

/** Many drive 80 where 110 is allowed. */
private const val MIN_SPEED = 0.65
private const val MAX_SPEED = 1.25

/** Slower than this share of the plan is a traffic jam, not the driver. */
private const val JAM_SPEED = 0.65
private const val SMOOTH_M = 20_000.0

/** The speed of the plan counts as much as this much air drag: 20 km at 90 km/h. A slow road through a town has little of it. */
private const val SPEED_PRIOR_WH = 1_400.0

/** Two out of three drivers are within this share of the planned speed. */
private const val SPEED_SPREAD = 0.1

private const val LONG_STOP_S = 1_800.0

/** Without a position for longer than this, the car may have stopped or charged unseen. */
private const val GAP_S = 300.0
private const val FRESH_S = 120.0

/** A battery value this far from the estimate is wrong, unless [SURE] in a row say the same. */
private const val JUMP_POINTS = 5.0
private const val SURE = 3

/** While it charges, a higher value is no surprise, so two of them are enough. A fast charge gives more than [JUMP_POINTS] between two values. */
private const val SURE_AT_CHARGER = 2

/**
 * The forecast has at most this many points more in the battery than the car says. The comparisons need 700 m or 2 km of road, and a charger
 * can be nearer than that.
 */
private const val ABOVE_CAR = 1.5

/** The driver reads the dashboard right. A typed value this far from the estimate means that the estimate was wrong, not the car. */
private const val TYPED_POINTS = 10.0

/** Typed values are far apart, so each one is a new look at the battery. */
private const val TYPED_NOISE = 1.0

private const val OFF_ROUTE_M = 1_000.0
private const val BACK_ON_ROUTE_M = 500.0
private const val AT_STOP_M = 500.0
private const val BACK_M = 200.0

/** A new plan starts where the car is some seconds after the question, so it can still be this far before the start, or behind it when the answer took long. */
private const val START_M = 2_000.0
private const val ON_LINE_M = 60.0

/** GPS moves a car that stands, or the repeated position of a phone, by less than this. */
private const val SAME_PLACE_M = 30.0

/** The steps of the search for a fork, and how many times as fast as planned a car can be. */
private const val FORK_STEP_M = 50.0
private const val WALKS_KMH = 7.0
private const val FASTEST = 2.0

/** Somewhat faster than so far, which is no surprise. */
private const val QUICK = 1.1

/** So much of the energy of a climb comes back on the same road down. */
private const val GIVEN_BACK = 0.6

/** Forward on a later part of the road for this long, the car is there and not beside it. */
private const val GOES_ON_M = 300.0

/** A road is this much longer than the straight line. */
private const val BESIDE = 1.2

/** On a ship the battery stands still. Who has used more than this since the last road of the plan is driving somewhere else. */
private const val STEADY_POINTS = 2.0

/** The car is on board from this far behind the port. */
private const val ON_BOARD_M = 200.0
private const val LANDED_M = 50.0

private const val LOW_MARGIN = 3.0

/** The planner uses the battery down to the minimum, so a low arrival is news only when the plan did not say it. */
private const val LOW_BELOW_PLAN = 3.0
private const val LOW_END = 2.0

/**
 * A battery that will be below the minimum may wait for a surer estimate only while the driver can still make up for the wait.
 * 80 instead of 110 km/h saves about 0.15 points per km, and this is a third of it.
 */
private const val WAIT_POINTS_PER_KM = 0.05

/** The battery % of the car is not better than this. */
private const val WAIT_LEAST = 0.5
private val SLOWER_KMH = listOf(110, 100, 90, 80, 70, 60, 50)

/** Nobody should plan to arrive with less. */
private const val LAST_RESERVE = 3.0
private const val SURPLUS_START = 8.0
private const val SURPLUS_END = 5.0
private const val SKIP_START = 5.0
private const val SKIP_END = 2.0

@Serializable
enum class StepKind {
    @SerialName("correction") CORRECTION,
    /** The battery % of the car is taken as it is and nothing is learned: after standing, charging, a gap or a detour. */
    @SerialName("level") LEVEL,
    @SerialName("rejected") REJECTED,
    @SerialName("warning") WARNING,
    @SerialName("ended") ENDED,
    @SerialName("weather") WEATHER,
    @SerialName("replan") REPLAN,
    /** A charge stop without a stop there. */
    @SerialName("passed") PASSED,
}

/** One decision during a trip, for the trace. Without coordinates. */
@Serializable
data class LiveStep(
    val utc: Double,
    val kind: StepKind,
    val distanceM: Double,
    val batteryPercent: Double,
    val expectedPercent: Double,
    val correction: Correction,
    /** For [StepKind.WARNING] and [StepKind.ENDED]. */
    val notice: NoticeKind? = null,
    /** Can name a stop, so it is not for the log. */
    val detail: String,
)

/**
 * Follows a trip and corrects the rest of it. Design 11.4. It knows nothing about a network, so the phone runs the same code.
 *
 * It keeps two numbers and how sure it is of each: the battery, and a factor on the energy for driving. After each 700 m it moves
 * the battery by what the model gives exactly that road, at the real speed and with the hills, and compares the result with the car.
 * The difference moves both numbers, each by its share of the doubt (a Kalman filter). Early in a trip a difference is most
 * likely rounding of the battery %, later it is the consumption.
 *
 * [known] is what is known about the charge stops at the start. Null when it follows a drive that has begun without it, after a restart.
 */
class TripTracker(private val plan: Plan, start: Correction = plan.correction, known: Map<Int, StopVisit>? = emptyMap(), private val onStep: (LiveStep) -> Unit = {}) {
    private val profile = requireNotNull(plan.profile) { "The plan has no road to follow" }
    private val planned = EnergyRoad(profile)
    private var road = planned
    private val fullWh = profile.batteryWh
    private val line = decodePolyline(plan.polyline)
    private val lineM = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus).toDoubleArray()
    private val stopM = plan.stops.runningFold(0.0) { sum, stop -> sum + stop.distanceM }.drop(1)

    private var time = 0.0
    private var startTime = 0.0
    private var along = 0.0
    private var fixTime: Double? = null
    private var farFixes = 0
    private var off = false

    /** Where the plan is on a ferry, in metres along the road. */
    private val crossings = plan.stops.flatMapIndexed { i, stop ->
        stop.ferries.map { ferry -> (stopM[i - 1] + ferry.afterM).let { it..it + ferry.distanceM } }
    }
    private val ferries = plan.stops.flatMap { it.ferries }

    /** Whether a ship between the ports can be here. Without a battery value only this tells a ship from a car that drove away. */
    private fun atSea(crossing: Int, position: LatLon): Boolean {
        val ferry = ferries[crossing]
        val (from, to) = LatLon(ferry.fromLat, ferry.fromLon) to LatLon(ferry.toLat, ferry.toLon)
        return distanceM(from, position) + distanceM(position, to) < 1.5 * distanceM(from, to) + 2 * OFF_ROUTE_M
    }
    private var aboard = false
    private var onRoad = false
    private var lastPlace: LatLon? = null

    /** A new plan, and the car has not been on it. */
    private var fresh = known?.isEmpty() == true

    /** The first point of a later part of the road that the car was seen beside. */
    private var laterFrom: Double? = null

    /** What a metre of the plan takes, for a car that drives beside it. */
    private val mean get() = road.between(0.0, stopM.last()).wh(correction) / max(stopM.last(), 1.0)

    /** The battery % at the last place on the road of the plan, or at the start. */
    private var roadSoc: Double? = null
    /** The point of the line at a stop. The two are the same but for the rounding of the metres. */
    private fun lineEnd(stop: Int) = road.lineAt(stopM[stop]).let { end -> lineM.indexOfFirst { it >= end - 5 } }.let { if (it == -1) line.lastIndex else it }

    private val stops = ChargeStops(plan, line, stopM, ::lineEnd, known)

    private var standing = false

    /** A car that has only just started cannot show an old value. */
    private var drivingSince = 0.0

    private var soc: Double? = null
    private var socTime = 0.0
    private val odd = mutableListOf<Double>()

    /** The value before the last one, because a single one can be wrong. */
    private var socBefore: Double? = null

    /** So much less than the model thinks is in the battery, in Wh, until the next comparison knows why. */
    private var less = 0.0

    private var driving = start.driving
    private var speed = start.speed

    // The mean of the real speed against the plan, weighed by the air drag of the plan, because that is what the speed changes.
    private var speedWeight = SPEED_PRIOR_WH
    private var speedSum = SPEED_PRIOR_WH * start.speed
    private var speedPrior = SPEED_PRIOR_WH

    // What is certain about the battery, in Wh, at the last comparison, and how the errors of both numbers go together.
    private var battery = plan.battery.first().percent / 100 * fullWh
    private var batteryVar = wh(2.0).pow(2)
    private var drivingVar = DRIVING_SPREAD.pow(2) * (1 - start.trust)
    private var bothVar = 0.0
    private var markM = 0.0
    private var markTime = 0.0
    private var gapSinceMark = false

    /** The measured power, when the car tells it, and how much the climbs so far have taken. */
    private var kw: Double? = null
    private var kwTime = 0.0
    private var climbedWh = 0.0

    /** The next good battery value counts as it is. */
    private var relevel = true
    private var levelShown = false

    /** Then the plan does not say what the battery had where this tracker started. */
    private var startedOnTheWay = false

    /** Made for this drive now, and not found again in the middle of it. */
    private val isNew = known?.isEmpty() == true

    /** The charge stop where the car stood without a battery value. The driver has to say whether it charged. Null again with the next value. */
    val unseenCharge get() = stops.asks

    /** The car stood near the stop of [unseenCharge] and not at it, so it was perhaps at another charger. */
    val instead get() = stops.instead

    /** What is in the battery now, if the car left the stop of [unseenCharge] with [percent]. */
    fun afterCharge(percent: Double) = unseenCharge?.let { percent(after(wh(percent), min(stopM[it], along), along)) } ?: percent

    /** The answer of the driver about [unseenCharge]. */
    fun answer(charged: Boolean) {
        stops.answer(charged)
        watch()
    }

    /** What another tracker of the same drive knows about the charge stops. */
    fun take(known: Map<Int, StopVisit>) {
        if (known.isEmpty() || known == stops.states) return
        val open = stops.open
        stops.take(known)
        if (stops.open != open) arrived()
        watch()
    }

    /** Up to where on the drawn line the car can be, in metres. Null when there is no charge stop ahead. */
    val lineEndM get() = stops.open?.let { lineM[lineEnd(it)] }

    /** The driver goes on without the charger that the car has passed. */
    fun forgetPassed() = stops.forgetPassed()

    /** The driver does not want the next charge stop. */
    fun goOn() {
        val stop = stops.open ?: return
        stops.skip()
        relevel = true
        step(StepKind.PASSED, "without a charge at stop $stop")
    }

    /** The battery is a guess after a time in which the car was silent, so the next value of the car counts as it is. */
    private var guessed = false

    /** Then heating or a charger can have changed the battery too, and not only the road. */
    private var stoodSilent = false

    private val book = LessonBook(fullWh)

    /** The car has told its battery by itself, so it is not only the driver who types it. */
    private var carTells = false

    /** What this drive says about the car. Not for a demo. */
    fun lesson(): Lesson = book.lesson

    private val active = mutableListOf<Notice>()
    private val ended = mutableListOf<Notice>()

    val correction get() = Correction(driving, speed, (1 - drivingVar / DRIVING_SPREAD.pow(2)).coerceIn(0.0, 1.0))

    private fun wh(percent: Double) = percent / 100 * fullWh

    private fun percent(wh: Double) = (wh / fullWh * 100).coerceIn(0.0, 100.0)

    /** Metres driven along the plan. */
    val distanceM get() = along

    val isOffRoute get() = off

    /** The car was at this charge stop, or is behind it, and drives on. A queue before it is neither. */
    fun hasLeft(stop: Int) = stops.hasLeft(stop)

    /** False when the sample had nothing to use: no time, older than the last one, or impossible values. */
    fun add(sample: LiveSample): Boolean {
        val utc = sample.utc?.takeIf { it.isFinite() && it >= time } ?: return false
        val battery = sample.soc?.takeIf { it in 0.0..100.0 }
        val (lat, lon) = sample.lat to sample.lon
        val position = if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) LatLon(lat, lon) else null
        if (battery == null && position == null) return false
        if (time == 0.0) {
            startTime = utc
            markTime = utc
            // A new plan starts on the way.
            drivingSince = if ((sample.speed ?: 0.0) > 30) utc - LATE_S else utc
        }
        time = utc
        book.power(sample, utc)
        sample.power?.let { now ->
            kw = kw?.takeIf { utc - kwTime <= POWER_FRESH_S }?.let { it + (now - it) * (utc - kwTime) / POWER_MEAN_S } ?: now
            kwTime = utc
        }
        val open = stops.open
        if (position != null) move(position, sample.speed)
        stops.tell(utc, sample.isCharging?.let { it == 1 }, sample.isParked?.let { it == 1 }, sample.speed, byDriver = sample.source == "manual")
        val typed = battery != null && sample.source == "manual"
        if (battery != null && !typed) carTells = true
        // The model says what the battery does on the road, so the state of the car comes first.
        standing = stops.isStanding
        if (standing) drivingSince = utc
        val good = battery != null && !typed && believe(battery, charges = stops.isVisiting)
        if (typed || good) (road.descentWh(along) / fullWh * 100).let { back -> stops.battery(battery!! - back, typed, percent(estimateWh()) - back) }
        stops.observe()
        standing = stops.isStanding
        if (stops.open != open) arrived()
        when {
            typed -> typed(battery)
            (standing || off || aboard || relevel || guessed) && good -> level()
            !off && utc - socTime > FRESH_S && (standing || aboard) -> pause()
            !standing && !off && !aboard && !relevel && good && along - markM >= (if (levelShown) LEARN_FIRST_M else LEARN_EVERY_M) -> learn()
        }
        if (typed || good) compare(battery!!, typed)
        watch()
        return true
    }

    /** The next charge stop is another one now, because the car was at the last one or has passed it. */
    private fun arrived() {
        val last = stops.states.entries.lastOrNull { it.value != StopVisit.OPEN }?.key ?: return
        if (stops.passed == last) step(StepKind.PASSED, "without a charge at stop $last")
        if (stops[last] != StopVisit.SKIPPED && along < stopM[last]) {
            advance()
            along = stopM[last]
            markM = along
        }
        relevel = true
    }

    private fun move(position: LatLon, kmh: Double?) {
        val before = fixTime
        val seconds = if (before == null) 0.0 else time - before
        // Near the last place first, because a road can pass a place twice.
        val here = road.lineAt(along)
        val sea = crossings.find { along >= it.start - OFF_ROUTE_M && along < it.endInclusive }
        val steady = (soc ?: 0.0) >= (roadSoc ?: soc ?: 0.0) - STEADY_POINTS
        // A repeated position is no new one, so its time does not count.
        val seenBefore = if (seenPlace == null) startTime else seenTime
        see(position)
        tellsDrive = kmh != null && kmh > WALKS_KMH
        if (fresh && along == 0.0 && !plan.startsOnShip) {
            val first = begin(position) ?: return
            if (isNew && first > START_M) leaveOut(first, time - startTime)
            along = first
        }
        val end = stops.move(position, time, kmh)
        if (stops.past) {
            // Neither off the route nor on the way out. What it drives now is not in the plan, but the road out with its hills is.
            val out = stops.open?.let { metresAt(line.nearest(position, lineEnd(it), line.lastIndex)) } ?: along
            val told = toldSince(seenBefore)
            if (told != null) battery = told - lastWh(if (onWayOut) besideM else along, out)
            else if (onWayOut) battery -= beside(position, out)
            else {
                advance()
                battery -= wayWh(along, out, gapS)
            }
            // The battery is that of here, and not of the last place before the charger.
            markM = along
            markTime = time
            onWayOut = true
            besidePlace = position
            besideM = out
            farFixes = 0
            relevel = true
            fixTime = time
            return
        }
        val from = min(max(indexAt(here - 300), stops.begin(along)), end)
        val around = line.nearest(position, from, min(max(indexAt(here + 300 + 60 * seconds) + 1, from), end))
        val anywhere = line.nearest(position, 0, end)
        // A ship can pass near a later road of the plan.
        val spot = if (sea != null && steady || around.distanceM <= anywhere.distanceM + 50) around else anywhere
        val at = metresAt(spot)
        if (spot.distanceM > if (off) BACK_ON_ROUTE_M else OFF_ROUTE_M) {
            if (steady && !off && (if (sea != null) atSea(crossings.indexOf(sea), position) else plan.startsOnShip && !onRoad)) {
                // Ships do not sail along the straight line of the plan. And a plan made on board starts at the other port.
                if (sea != null) along = max(along, min(at, sea.endInclusive - ON_BOARD_M))
                aboard = true
                relevel = true
                return
            }
            if (++farFixes >= 2) {
                if (!off) pause()
                off = true
                aboard = false
            }
            return
        }
        farFixes = 0
        onRoad = true
        val jumped = at < along - 1000 || at > along + 1300 + 60 * seconds
        if (before == null || off || jumped) relevel = true
        val wasOff = off
        if (before == null) startedOnTheWay = at > OFF_ROUTE_M
        // The battery was taken as it is while nobody knew where the car was, so the road since then does not belong to it.
        if (before != null && markTime > before + FRESH_FIX_S) relevel = true
        off = false
        if (aboard || crossings.any { along < it.endInclusive && at > it.start + ON_BOARD_M }) relevel = true
        // No car is that fast, so the last positions were old ones, and the battery has moved on without them. When it seemed to stand, all of it has.
        if (before != null && at > along && road.between(along, at).seconds / speed > if (levelShown) seconds + 10 else 2 * seconds + FRESH_FIX_S) relevel = true
        // The model takes the way without positions only now, and the car has told it before.
        if (seconds > FRESH_FIX_S || relevel && at > along + BACK_M) less = 0.0
        // Much longer than this road takes, so it has driven somewhere else too, or stood.
        if (seconds > FRESH_FIX_S && seconds > road.between(along, max(at, along)).seconds / speed * 1.2 + FRESH_FIX_S) relevel = true
        if (seconds > GAP_S) {
            gapSinceMark = true
            if (stopM.indices.any { stopM[it] > along && stopM[it] < at && plan.stops[it].chargeMinutes > 0 }) relevel = true
        }
        // The way back and forth again is on no plan, but in the battery.
        if (at < along - BACK_M) {
            // The way until here first, because the car can be set back on it.
            advance()
            battery -= beside(position, at)
            relevel = true
        } else {
            besidePlace = position
            besideM = at
        }
        if (onWayOut && at > along) {
            along = at
            markM = at
            markTime = time
        } else if (before != null && !wasOff) leaveOut(at, gapS)
        onWayOut = false
        // GPS swings a few metres back and forth.
        val wasAt = min(along, at)
        if (at > along || jumped) along = at
        if (along < markM) markM = along
        // What the car told since the last position is newer than what the model knows from there.
        toldSince(seenBefore)?.takeIf { relevel }?.let {
            battery = it - lastWh(wasAt, along)
            markM = along
            markTime = time
            less = 0.0
        }
        aboard = crossings.any { along > it.start + ON_BOARD_M && along < it.endInclusive - LANDED_M }
        if (!aboard) roadSoc = soc
        fixTime = time
    }

    /** The last place that counted, and where it is on the road, for a car that drives on the road of the plan but not as the plan does. */
    private var besidePlace: LatLon? = null
    private var besideM = 0.0

    /** What the way since the last call took from the battery. GPS moves a car that stands, and that takes nothing. */
    private fun beside(position: LatLon, atM: Double): Double {
        val step = distanceM(besidePlace ?: position.also { besidePlace = it; besideM = atM }, position)
        if (step <= SAME_PLACE_M) return 0.0
        val from = besideM
        besidePlace = position
        besideM = atM
        // It has changed to another part of the road, which can be just beside this one.
        if (abs(atM - from) > 1.5 * step + BACK_M) return step * mean
        val part = road.between(min(from, atM), max(from, atM))
        val hillWh = if (atM >= from) part.hillWh else if (part.hillWh > 0) -part.hillWh * GIVEN_BACK else -part.hillWh / GIVEN_BACK
        return driving * part.drivingWh(speed) + part.heatWh / speed + hillWh
    }

    private fun metresAt(spot: Spot) = road.distanceAt(lineM[spot.index] + (lineM.getOrElse(spot.index + 1) { lineM.last() } - lineM[spot.index]) * spot.part)

    /** The longest time without a new position on the last kilometre. A phone in a tunnel repeats the last one, and that tells nothing. */
    private var gapS = 0.0
    private var gapM = 0.0
    private var seenPlace: LatLon? = null
    private var seenTime = 0.0

    /** The phone says that the car drives. When its position is the same for a minute then, it is one of a tunnel, and teaches nothing. */
    private var tellsDrive = false

    /** Past a charger that is still the next stop, on the road out of it. */
    private var onWayOut = false

    /** The battery that the car or the driver told well after the last new position. */
    private fun toldSince(seen: Double) = soc?.takeIf { socTime > seen + FRESH_FIX_S }?.let(::wh)

    /** What the way took since the last value of the battery: all of it when there was time for it, else its last part. */
    private fun lastWh(fromM: Double, toM: Double): Double {
        val way = road.between(fromM, toM)
        val share = min(1.0, (time - socTime) * speed * QUICK / max(way.seconds, 1.0))
        return road.between(toM - (toM - fromM) * share, toM).wh(correction)
    }

    /** What the road takes from one place to another, without a detour that the car cannot have driven in [seconds]. */
    private fun wayWh(fromM: Double, toM: Double, seconds: Double): Double {
        var at = fromM
        var wh = 0.0
        while (true) {
            val (fork, back) = detour(at, toM) ?: break
            if (seconds > road.between(fork, back).seconds / speed / FASTEST) break
            wh += road.between(at, fork).wh(correction)
            at = back
        }
        return wh + road.between(at, max(at, toM)).wh(correction)
    }

    private fun see(position: LatLon) {
        if (seenPlace?.let { distanceM(it, position) <= SAME_PLACE_M } == true) return
        val gap = if (seenPlace == null) 0.0 else time - seenTime
        if (gap >= gapS || along > gapM + 1_000) {
            gapS = gap
            gapM = along
        }
        seenPlace = position
        seenTime = time
    }

    /**
     * Who drives past a charger beside the road has not used the energy of the way there and back. That counts only when the car cannot have
     * driven it in [seconds], the longest time in which nobody saw it. In doubt the energy is gone: too little only warns early.
     */
    private fun leaveOut(toM: Double, seconds: Double) {
        var found = false
        while (true) {
            val (fork, back) = detour(along, toM) ?: break
            if (seconds > road.between(fork, back).seconds / speed / FASTEST) break
            along = max(along, fork)
            advance()
            along = back
            markM = back
            found = true
        }
        if (found) markTime = time - road.between(along, toM).seconds / speed
    }

    /** The part of the road from a fork to the next charge stop and back to the same fork, when it is between here and [toM]. */
    private fun detour(fromM: Double, toM: Double): Pair<Double, Double>? {
        val stop = stopM.indices.firstOrNull { stopM[it] > fromM && stopM[it] < toM && plan.stops[it].chargeMinutes > 0 } ?: return null
        val end = lineEnd(stop)
        val last = min(indexAt(road.lineAt(toM)) + 1, line.lastIndex)
        var at = fromM
        while (at < stopM[stop]) {
            val back = line.nearest(placeAt(at), end, last)
            if (back.distanceM <= ON_LINE_M) return at to metresAt(back).coerceIn(stopM[stop], toM)
            at += FORK_STEP_M
        }
        return null
    }

    private fun placeAt(distanceM: Double): LatLon {
        val at = road.lineAt(distanceM)
        val i = indexAt(at).coerceAtMost(line.lastIndex - 1)
        val part = ((at - lineM[i]) / max(lineM[i + 1] - lineM[i], 1e-9)).coerceIn(0.0, 1.0)
        return LatLon(line[i].lat + (line[i + 1].lat - line[i].lat) * part, line[i].lon + (line[i + 1].lon - line[i].lon) * part)
    }

    /**
     * Where a new plan begins for the car, or null while it is not there yet. The road can pass the same place again near its end,
     * after a missed exit for example, so the first match on it counts, and a later part only when the car goes on along that one.
     */
    private fun begin(position: LatLon): Double? {
        fun at(spot: Spot) = lineM[spot.index] + (lineM.getOrElse(spot.index + 1) { lineM.last() } - lineM[spot.index]) * spot.part
        val reach = min(indexAt(START_M) + 1, line.lastIndex)
        val start = line.nearest(position, 0, reach)
        val later = line.nearest(position)
        if (start.distanceM > ON_LINE_M && start.distanceM > later.distanceM + 50) {
            if (later.distanceM > OFF_ROUTE_M || distanceM(position, line.first()) > START_M) return along
            // Found after minutes without a position, it is not on its way to the start any more.
            if (laterFrom == null && time - startTime > GAP_S) {
                fresh = false
                return road.distanceAt(at(later))
            }
            val from = min(laterFrom ?: at(later), at(later)).also { laterFrom = it }
            if (at(later) - from < GOES_ON_M) return null
            fresh = false
            return road.distanceAt(at(later))
        }
        fresh = false
        val first = (0 until reach).first { line.nearest(position, it, it + 1).distanceM <= start.distanceM + 50 }
        return min(START_M, road.distanceAt(at(line.nearest(position, first, min(indexAt(lineM[first] + 200) + 1, reach)))))
    }

    private fun indexAt(line: Double) = lineM.binarySearch(line).let { if (it >= 0) it else max(-it - 2, 0) }

    /** How far the estimate may be off after this much driving, in points. */
    private fun doubtNow(drive: Double) = percent(sqrt(max(0.0, batteryVar - 2 * drive * bothVar + drive * drive * drivingVar)))

    /** The driver typed what the dashboard shows. It is right, and there are few of them, so each one teaches, also at a stop. */
    private fun typed(value: Double) {
        val far = abs(value - percent(estimateWh())) > max(TYPED_POINTS, 4 * doubtNow(road.between(markM, along).drivingWh(speed)))
        val unknownRoad = relevel && (soc != null || startedOnTheWay) || stoodSilent || fixTime?.let { time - it > FRESH_FIX_S } == true || time - seenTime > FRESH_FIX_S && tellsDrive
        // The first value before the car drives off. The battery of the plan has nothing against it.
        val atStart = soc == null && along < BACK_M
        soc = value
        socTime = time
        roadSoc = roadSoc ?: value
        odd.clear()
        if (off || aboard || far || unknownRoad || atStart) return level()
        val part = road.between(markM, along)
        book.type(value, along - markM, part.drivingWh(speed), part.hillWh, part.heatWh / speed, time)
        advance()
        val before = battery
        correct(battery, TYPED_NOISE)
        relevel = false
        guessed = false
        levelShown = false
        step(StepKind.CORRECTION, "typed ${text(value)}, estimate ${text(percent(before))}")
    }

    private fun believe(value: Double, charges: Boolean): Boolean {
        // Before its first value there is only the plan, and what the car says while it charges is better.
        if (guessed || charges && soc == null) {
            odd.clear()
            soc = value
            if (roadSoc == null) roadSoc = value
            socTime = time
            return true
        }
        // While it stands or left the road, the model says nothing about the battery.
        val expected = if (standing || off || aboard) soc ?: percent(battery) else percent(estimateWh())
        val doubt = doubtNow(if (standing || off || aboard) 0.0 else road.between(markM, along).drivingWh(speed))
        if (abs(value - expected) > max(JUMP_POINTS, 4 * doubt)) {
            odd += value
            val rises = charges && odd.takeLast(SURE_AT_CHARGER).let { it.size == SURE_AT_CHARGER && it.all { value -> value > expected } }
            val last = odd.takeLast(SURE)
            if (!rises && (last.size < SURE || last.max() - last.min() > JUMP_POINTS)) {
                step(StepKind.REJECTED, "the car says ${text(value)}, expected ${text(expected)}")
                return false
            }
            relevel = true
        }
        odd.clear()
        soc = value
        if (roadSoc == null) roadSoc = value
        socTime = time
        return true
    }

    /** Takes the battery % of the car as it is. */
    private fun level() {
        book.begin(soc!!, time)
        battery = shownNow()
        batteryVar = wh(BATTERY_NOISE).pow(2)
        bothVar = 0.0
        markM = along
        markTime = time
        gapSinceMark = false
        relevel = false
        guessed = false
        stoodSilent = false
        if (!levelShown) step(StepKind.LEVEL, if (off) "off the route" else if (aboard) "on the ferry" else if (standing) "standing or charging" else "start, gap or jump")
        levelShown = true
    }

    /** The car stands still or is on a ferry, and is silent: it is switched off, so it needs nothing until it drives again. */
    private fun pause() {
        // Who stops to type the battery has driven until here. A charger or a long stop could have changed the battery.
        if (standing && !stops.isVisiting && !carTells && time - stops.standsSince < LONG_STOP_S) {
            road.between(markM, along).let { book.drive(along - markM, it.drivingWh(speed), it.hillWh, it.heatWh / speed) }
        } else book.close()
        // Who only types stops for that, but the values of a car are missing for another reason.
        if (standing && time - stops.standsSince >= if (carTells) GAP_S else LONG_STOP_S) stoodSilent = true
        advance()
        guessed = true
    }

    /** Moves the last comparison to here, by the model alone. */
    private fun advance() {
        val part = road.between(markM, along)
        val now = rolling()
        predict(part.drivingWh(speed), part.hillWh, along - markM)
        battery = now
        markM = along
        markTime = time
    }

    /** How the errors grow on a part of the road. */
    private fun predict(driven: Double, hillWh: Double, metres: Double) {
        batteryVar += -2 * driven * bothVar + driven * driven * drivingVar + (HILL_NOISE * hillWh).pow(2)
        bothVar -= driven * drivingVar
        drivingVar = min(drivingVar + DRIFT_PER_20_KM.pow(2) * metres / SMOOTH_M, DRIVING_SPREAD.pow(2))
    }

    /** The difference between the car and the [expected] energy moves the battery and the factor, each by its share of the doubt. */
    private fun correct(expected: Double, noise: Double = COMPARE_NOISE, shown: Double = wh(soc!!)) {
        val doubt = batteryVar + wh(noise).pow(2)
        val difference = shown - expected
        val batteryShare = batteryVar / doubt
        val drivingShare = bothVar / doubt
        battery = min(fullWh, expected + batteryShare * difference)
        driving = (driving + drivingShare * difference).coerceIn(MIN_DRIVING, MAX_DRIVING)
        drivingVar -= drivingShare * bothVar
        bothVar *= 1 - batteryShare
        batteryVar *= 1 - batteryShare
    }

    /** What the car took from the battery while its value was on the way, so that the value counts for here and now. */
    private fun shownNow(): Double {
        val shown = wh(soc!!)
        if (standing || off || aboard) return shown
        val lateS = min(LATE_S, time - drivingSince)
        kw?.takeIf { time - kwTime <= POWER_FRESH_S }?.let { return shown - it / 3.6 * lateS }
        val part = road.between(max(0.0, along - 500), along)
        return if (part.seconds > 0) shown - part.wh(correction) / part.seconds * speed * lateS else shown
    }

    private fun learn() {
        val part = road.between(markM, along)
        val seconds = max(time - markTime, 1.0)
        val metres = along - markM
        val realSpeed = (part.seconds / seconds).coerceIn(0.3, 2.0)
        val driven = part.drivingWh(realSpeed)
        val heating = part.heatWh * seconds / max(part.seconds, 1.0)
        val expected = battery - driving * driven - part.hillWh - heating
        // On a ferry nothing moves the car, and in a full battery regeneration is lost.
        val kept = after(battery, markM, along) { driving * it.drivingWh(realSpeed) + it.hillWh + it.heatWh * seconds / max(part.seconds, 1.0) }
        if (driven <= 0 || kept < expected - 1) return level()

        val before = battery
        book.add(soc!!, metres, driven, part.hillWh, heating, time)
        predict(driven, part.hillWh, metres)
        correct(expected, shown = shownNow())
        climbedWh += max(0.0, part.hillWh)

        if (!gapSinceMark && realSpeed > JAM_SPEED) {
            val keep = exp(-metres / SMOOTH_M)
            speedWeight = speedWeight * keep + part.airWh
            // Twice the planned speed on a street says that the plan was wrong about the street, not that the driver is that fast.
            speedSum = speedSum * keep + part.airWh * realSpeed.coerceIn(MIN_SPEED, MAX_SPEED)
            speedPrior *= keep
            speed = (speedSum / speedWeight).coerceIn(MIN_SPEED, MAX_SPEED)
        }
        markM = along
        markTime = time
        gapSinceMark = false
        levelShown = false
        step(
            StepKind.CORRECTION,
            "${metres.roundToInt()} m in ${seconds.roundToInt()} s, from ${text(percent(before))}: driving ${driven.roundToInt()} Wh, " +
                "hills ${part.hillWh.roundToInt()} Wh, heating ${heating.roundToInt()} Wh, model ${text(percent(expected))}, car ${text(soc!!)}",
        )
    }

    /** The same road with a newer forecast. */
    fun use(profile: EnergyProfile) {
        val new = EnergyRoad(profile)
        val before = driving
        driving = correction.after(road, new, along).driving
        road = new
        step(StepKind.WEATHER, "new forecast, driving factor ${factor(before)} -> ${factor(driving)}")
        watch()
    }

    /** Where the forecast begins. */
    private fun startWh() = estimateWh() - less

    /** Without this a car that needs much more than planned arrives at a near charger before the first comparison. */
    private fun compare(value: Double, typed: Boolean) {
        val shown = if (typed) value else max(value, socBefore ?: value)
        socBefore = value
        less = max(0.0, estimateWh() - wh(shown + ABOVE_CAR))
    }

    /** The battery now, also between two values of the car. */
    private fun estimateWh(): Double {
        // Off the route the plan knows nothing of the road. Everywhere else the model goes on, also when the car never said a value.
        return if (off) battery else rolling()
    }

    private fun rolling(): Double {
        val part = road.between(markM, along)
        // Much longer than the drive takes means that the car stood somewhere, switched off.
        val running = min(time - markTime, part.seconds * 1.5 + GAP_S)
        val heating = if (part.seconds > 0) running / part.seconds else 0.0
        return after(battery, markM, along) { driving * it.drivingWh(speed) + it.hillWh + it.heatWh * heating }
    }

    /** The battery is at its [lowest] at the place [lowestM]. The careful values count [CLIMB_CARE] too. They decide about warnings, and the driver sees the others. */
    private class Arrival(val index: Int, val percent: Double, val lowest: Double, val lowestM: Double, val careful: Double, val carefulLowest: Double)

    /** How far the arrival at the next stop may be off, in points: two out of three times it is less. */
    private fun doubt(arrival: Arrival): Double {
        val part = road.between(along, stopM[arrival.index])
        val drive = part.drivingWh(speed) + if (standing || relevel) 0.0 else road.between(markM, along).drivingWh(speed)
        val battery = batteryVar - 2 * drive * bothVar + drive * drive * drivingVar
        val fast = 2 * driving * part.airWh * SPEED_SPREAD * speedPrior / speedWeight
        return max(0.0, battery + fast * fast).let(::sqrt) / fullWh * 100
    }

    /** The battery at each stop ahead. It charges as planned, except at the stop [without]. */
    private fun arrivals(road: EnergyRoad, startWh: Double, correction: Correction, without: Int = -1): List<Arrival> {
        var at = along
        // Past the charger, the way back to it is on no plan.
        val back = stops.pastStop?.let { max(0.0, stops.away(it) * BESIDE - (stopM[it] - along)) } ?: 0.0
        var left = startWh - back * mean
        var care = 0.0
        return (nextStop()..plan.stops.lastIndex).map { i ->
            var lowest = left
            var carefulLowest = left - care
            var lowestM = at
            var here = at
            road.walk(at, stopM[i]) {
                left = min(fullWh, left - it.wh(correction))
                care += climbCare(it)
                here += it.metres
                carefulLowest = min(carefulLowest, left - care)
                if (left < lowest) {
                    lowest = left
                    lowestM = here
                }
            }
            val arrival = Arrival(i, left / fullWh * 100, lowest / fullWh * 100, lowestM, (left - care) / fullWh * 100, carefulLowest / fullWh * 100)
            val stop = plan.stops[i]
            // Only where the car has not been yet. Everywhere else the battery is what it is.
            if (stops[i] == StopVisit.OPEN && i != without) {
                left = max(left, wh(stop.departurePercent ?: 0.0))
                care = 0.0
            }
            at = max(at, stopM[i])
            arrival
        }
    }

    private fun climbCare(part: Part) = if (part.hillWh <= 0) 0.0 else part.hillWh * CLIMB_CARE * exp(-climbedWh / CLIMB_SHOWN_WH)

    /** How far the car gets before the battery is at the lowest the driver allows, without charging, and the battery at the destination. */
    private fun reach(startWh: Double): Pair<Double, Double> {
        var left = startWh
        var at = along
        var reach: Double? = null
        val floor = wh(profile.floorPercent)
        road.walk(along, stopM.last()) {
            val used = it.wh(correction) + climbCare(it)
            if (reach == null && left - used < floor) reach = at + it.metres * ((left - floor) / used).coerceIn(0.0, 1.0)
            left = min(fullWh, left - used)
            at += it.metres
        }
        return (reach ?: at) - along to left / fullWh * 100
    }

    /** The highest top speed that saves enough for the next stop. When none does, the one that at least gets there. */
    private fun slower(arrival: Arrival, startWh: Double): SlowerAdvice? {
        fun at(kmh: Int): Double {
            var left = startWh
            road.walk(along, stopM[arrival.index]) { left = min(fullWh, left - it.wh(correction, kmh / 3.6) - climbCare(it)) }
            return left / fullWh * 100
        }
        val tried = SLOWER_KMH.map { SlowerAdvice(it, at(it)) }.filter { it.arrivalPercent > arrival.percent + 0.5 }
        return tried.firstOrNull { it.arrivalPercent >= minimum(plan.stops[arrival.index]) } ?: tried.lastOrNull { it.arrivalPercent >= LAST_RESERVE }
    }

    /** A low arrival is news from here on. */
    private fun limit(stop: PlanStop) = limit(minimum(stop), stop.arrivalPercent ?: 0.0)

    private fun limit(minimum: Double, planned: Double) = max(minimum, min(minimum + LOW_MARGIN, planned - LOW_BELOW_PLAN))

    /** The battery % at a place ahead without charging. Below zero it is what is missing. */
    fun percentAt(distanceM: Double) = after(startWh(), along, max(along, distanceM)) / fullWh * 100

    /** What is left of [startWh] after a part of the road. A full battery takes nothing on a descent, so it counts piece by piece. */
    private fun after(startWh: Double, fromM: Double, toM: Double, use: (Part) -> Double = { it.wh(correction) }): Double {
        var left = startWh
        road.walk(fromM, toM) { left = min(fullWh, left - use(it)) }
        return left
    }

    /** A stop counts as next until the car is well past it, because it charges there. */
    private fun nextStop() = (1..plan.stops.lastIndex).firstOrNull { stops[it] == StopVisit.OPEN || stops[it] != StopVisit.SKIPPED && stopM[it] > along - AT_STOP_M } ?: plan.stops.lastIndex

    /** At a stop the battery is what it is, and the question is the next one. But an open charge stop is one until the car was there, and the destination is one until the end. */
    private fun isAhead(stop: Int) = stops[stop].let { it == StopVisit.OPEN || it == null && (stop == plan.stops.lastIndex || stopM[stop] > along + AT_STOP_M) }

    /** Only the charges that are known to have happened are in it. */
    private fun expected(at: Double): Double {
        val here = min(at, stops.open?.let { stopM[it] } ?: at)
        // At a stop itself the plan still has the battery from before the charge.
        val near = stopM.indices.firstOrNull { stops[it] != null && abs(stopM[it] - here) <= 2 }
        val missing = stops.states.keys.filter { stopM[it] < here - 2 && stops[it] != StopVisit.CHARGED }.sumOf { gain(it) }
        val charged = if (near != null && stops[near] == StopVisit.CHARGED) gain(near) else 0.0
        return max(0.0, planned(near?.let { stopM[it] } ?: here) - missing + charged)
    }

    private fun gain(stop: Int) = plan.stops[stop].run { (departurePercent ?: 0.0) - (arrivalPercent ?: 0.0) }

    private fun planned(at: Double): Double {
        val next = plan.battery.indexOfFirst { it.distanceM >= at }
        if (next == -1) return plan.battery.last().percent
        val b = plan.battery[next]
        if (next == 0 || b.distanceM == at) return b.percent
        val a = plan.battery[next - 1]
        return a.percent + (b.percent - a.percent) * (at - a.distanceM) / (b.distanceM - a.distanceM)
    }

    fun status(): LiveStatus {
        val age = soc?.let { time - socTime }
        val live = age != null && age <= FRESH_S
        val now = startWh()
        val arrivals = if (off) emptyList() else arrivals(road, now, correction)
        val reach = if (off) null else reach(now)
        return LiveStatus(
            utc = time,
            batteryPercent = soc?.takeIf { live } ?: percent(now),
            batteryLive = live,
            batteryAgeS = age?.toLong(),
            expectedPercent = expected(along),
            distanceM = along,
            offRoute = off,
            onFerry = aboard,
            correction = correction,
            stops = arrivals.map {
                val stop = plan.stops[it.index]
                StopForecast(
                    it.index, stop.kind, stop.name, max(0.0, stopM[it.index] - along), max(0.0, it.percent), stop.arrivalPercent ?: 0.0,
                    minimum(stop), max(0.0, it.lowest), max(0.0, -it.percent),
                )
            },
            why = if (off) null else why(now),
            notices = active.toList(),
            replan = active.any { it.kind != NoticeKind.SURPLUS },
            reachM = reach?.first,
            endPercent = reach?.second,
            slower = arrivals.firstOrNull { isAhead(it.index) }?.takeIf { it.percent < limit(plan.stops[it.index]) }?.let { slower(it, now) },
            chargeStop = stops.open,
            openEndM = stops.open?.let { stopM[it] },
            chargeStopM = stops.open?.let(stops::away),
            pastChargeStop = stops.past,
            visits = stops.states.toMap(),
            passedChargeStop = stops.passed,
        )
    }

    private fun minimum(stop: PlanStop) = stop.minimumPercent ?: profile.floorPercent

    private fun why(now: Double): ArrivalChange {
        fun next(road: EnergyRoad, correction: Correction) = arrivals(road, now, correction).first().let { max(0.0, it.percent) }
        val start = plan.correction
        val battery = next(planned, start)
        val weather = next(road, start)
        val speed = next(road, start.copy(speed = speed))
        val driving = next(road, correction)
        return ArrivalChange(battery - (plan.stops[nextStop()].arrivalPercent ?: 0.0), weather - battery, speed - weather, driving - speed)
    }

    /** The warnings that ended since the last call. */
    fun takeEnded(): List<Notice> = ended.toList().also { ended.clear() }

    /** Starts and ends the warnings. Each one needs more to end than to start, so it does not flap. */
    private fun watch() {
        if (aboard) return
        // Another road charges nothing, so a low battery stays news.
        if (off) return set(active.filter { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY } + Notice(NoticeKind.OFF_ROUTE, time, text = "You left the planned road. Replan?"))
        val arrivals = arrivals(road, startWh(), correction)
        val ahead = arrivals.filter { isAhead(it.index) }
        if (stops.passed != null && works(ahead)) stops.forgetPassed()
        set(listOfNotNull(ahead.firstOrNull()?.let(::low), ahead.firstOrNull { plan.stops[it.index].chargeMinutes > 0 }?.let(::surplus)))
    }

    /** The car gets to the next place to charge, or to the destination, with the usual reserve. */
    private fun works(ahead: List<Arrival>): Boolean {
        val until = ahead.indexOfFirst { stops[it.index] == StopVisit.OPEN }.let { if (it == -1) ahead.lastIndex else it }
        return ahead.isNotEmpty() && ahead.take(until + 1).all { it.careful >= minimum(plan.stops[it.index]) && it.carefulLowest >= profile.floorPercent }
    }

    private fun isOn(kind: NoticeKind, stop: Int) = active.any { it.kind == kind && it.stopIndex == stop }

    private fun low(arrival: Arrival): Notice? {
        val stop = plan.stops[arrival.index]
        val plannedPercent = stop.arrivalPercent ?: 0.0
        val minimum = minimum(stop)
        fun notice(kind: NoticeKind, percent: Double, plannedPercent: Double, minimum: Double, text: String) =
            Notice(kind, time, arrival.index, max(0.0, percent), plannedPercent, minimum, text = text)

        // At the charger the next stop is always far, so also a warning that was on for the way there waits for the charge.
        if (stops.isQuiet) return null
        // It goes on when the car gets to the next stop without a charge.
        val on = active.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }
        val doubt = doubt(arrival)
        /** Close to the minimum it waits for a sure estimate. Below the minimum it waits less and less, the nearer the place is. */
        fun isLow(percent: Double, limit: Double, minimum: Double, atM: Double) =
            if (on) percent < limit + LOW_END else percent < limit - doubt || percent < minimum - min(doubt, max(WAIT_LEAST, (atM - along) / 1000 * WAIT_POINTS_PER_KM))

        val plannedLowest = plan.battery.filter { it.distanceM > along && it.distanceM <= stopM[arrival.index] }.minOfOrNull { it.percent } ?: plannedPercent
        // A replan in need goes below the minimum on purpose.
        val floor = if (plannedLowest >= profile.floorPercent) profile.floorPercent else min(profile.floorPercent, max(LAST_RESERVE, plannedLowest - LOW_BELOW_PLAN))
        // The way comes first, because a good arrival after a pass says nothing about its top.
        val worseBefore = arrival.lowest < arrival.percent - if (arrival.percent < minimum) 1.0 else 0.1
        if (worseBefore && isLow(arrival.carefulLowest, limit(floor, plannedLowest), floor, arrival.lowestM)) {
            return notice(
                NoticeKind.LOW_ON_THE_WAY, arrival.lowest, plannedLowest, profile.floorPercent,
                "Down to ${text(max(0.0, arrival.lowest))} on the way to ${stop.name}, ${if (arrival.lowest < profile.floorPercent) "below" else "close to"} your ${text(profile.floorPercent)}. Replan?",
            )
        }
        if (isLow(arrival.careful, limit(stop), minimum, stopM[arrival.index])) {
            val than = if (arrival.percent < minimum) "below" else "close to"
            return notice(NoticeKind.LOW_ARRIVAL, arrival.percent, plannedPercent, minimum, "Arrive ${stop.name} at ${text(max(0.0, arrival.percent))}, $than your ${text(minimum)}. Replan?")
        }
        return null
    }

    private fun surplus(arrival: Arrival): Notice? {
        val stop = plan.stops[arrival.index]
        val more = arrival.percent - (stop.arrivalPercent ?: 0.0)
        val on = isOn(NoticeKind.SURPLUS, arrival.index)
        val canSkip = stop.kind == StopKind.CHARGER && canSkip(arrival.index, if (on) SKIP_END else SKIP_START + doubt(arrival))
        if (!canSkip && more < if (on) SURPLUS_END else SURPLUS_START + doubt(arrival)) return null
        val text = "Arrive ${stop.name} at ${text(arrival.percent)}, planned ${text(stop.arrivalPercent ?: 0.0)}. " +
            if (canSkip) "You can skip this stop" else "You can charge less there"
        return Notice(NoticeKind.SURPLUS, time, arrival.index, arrival.percent, stop.arrivalPercent, minimum(stop), canSkip, text)
    }

    /** Whether the car gets to the next place to charge, or to the destination, without charging at this stop. */
    private fun canSkip(index: Int, margin: Double): Boolean {
        val after = arrivals(road, startWh(), correction, without = index).filter { it.index > index }
        val until = after.indexOfFirst { plan.stops[it.index].chargeMinutes > 0 }.let { if (it == -1) after.lastIndex else it }
        return after.take(until + 1).all { it.careful >= minimum(plan.stops[it.index]) + margin && it.carefulLowest >= profile.floorPercent + margin }
    }

    private fun set(notices: List<Notice>) {
        fun same(a: Notice, b: Notice) = a.kind == b.kind && a.stopIndex == b.stopIndex
        for (old in active) {
            if (notices.any { same(it, old) }) continue
            ended += old
            step(StepKind.ENDED, old.text, old.kind)
        }
        val next = notices.map { new -> active.find { same(it, new) }?.let { new.copy(sinceUtc = it.sinceUtc) } ?: new.also { step(StepKind.WARNING, it.text, it.kind) } }
        active.clear()
        active += next
    }

    private fun step(kind: StepKind, detail: String, notice: NoticeKind? = null) =
        onStep(LiveStep(time, kind, along, soc ?: percent(battery), expected(along), correction, notice, detail))

    private fun factor(value: Double) = (value * 1000).roundToInt() / 1000.0

    private fun text(percent: Double) = "${(percent * 10).roundToInt() / 10.0}".removeSuffix(".0") + "%"
}
