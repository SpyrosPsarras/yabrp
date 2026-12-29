package yabrp.shared.live

import yabrp.shared.api.StopVisit
import yabrp.shared.api.StopVisit.CHARGED
import yabrp.shared.api.StopVisit.OPEN
import yabrp.shared.api.StopVisit.SKIPPED
import yabrp.shared.api.StopVisit.UNSURE
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.plan.Plan
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Who drives past a charger turns round soon. Further away on the road out of it, the car goes on without it. */
private const val GONE_M = 2_000.0
private const val GONE_FIXES = 3

/** On the road, as good as GPS and the drawn line are. */
private const val ON_ROAD_M = 60.0

/** Another charger this close to the planned one is used instead of it. Nobody waits at a crossing for [LONG_STAND_S]. */
private const val INSTEAD_M = 1_000.0
private const val AT_CHARGER_M = 200.0
private const val LONG_STAND_S = 300.0

/** The driver is asked when the car is this far from where it stood. */
private const val LEFT_M = 500.0

/** Less movement than this for [STAND_S], with a position at least every [FRESH_FIX_S], is standing. */
private const val STAND_M = 100.0
private const val STAND_S = 120.0
internal const val FRESH_FIX_S = 60.0
private const val WALKING_KMH = 7.0

/** Without a position for longer than this, nobody saw what the car did. */
private const val UNSEEN_S = 300.0

/** The measured battery went up by this much, twice in a row, so that one wrong value is no charge. */
private const val CHARGED_POINTS = 5.0
private const val NO_VALUE_S = 120.0

/**
 * What is known about each charge stop of a plan. All of it comes from observations: positions, the measured battery, "it charges" and
 * the driver. It never looks at what the model expects.
 *
 * - [OPEN]: the car has not been there. The road into a charger is often the road out of it too, so the car can only be before it.
 * - [UNSURE]: it was there, or nobody saw what it did there.
 * - [CHARGED]: it said so, its battery went up during the visit, or the driver said so.
 * - [SKIPPED]: it is on the road out that is not the road in, or the driver goes on without it.
 *
 * One observation belongs to one visit, the newest.
 *
 * [known] is what is known at the start. Empty for a new plan, and null when nobody knows, because this follows a drive that has begun without it.
 */
internal class ChargeStops(private val plan: Plan, private val line: List<LatLon>, private val stopM: List<Double>, private val lineEnd: (Int) -> Int, private val known: Map<Int, StopVisit>?) {
    private val visits = plan.stops.indices.filter { it > 0 && plan.stops[it].chargeMinutes > 0 }.associateWithTo(sortedMapOf()) { known?.get(it) ?: OPEN }
    val states: Map<Int, StopVisit> get() = visits

    operator fun get(stop: Int) = visits[stop]

    val open get() = visits.entries.firstOrNull { it.value == OPEN }?.key
    private val settled get() = visits.entries.lastOrNull { it.value != OPEN }?.key

    /** The [open] stop, when the car has driven past it and is still near it. Null as soon as another one is open. */
    var pastStop: Int? = null
        get() = field.takeIf { it == open }
        private set
    val past get() = pastStop != null

    /** Left behind without a stop there. */
    var passed: Int? = null
        private set
    private var goneFixes = 0

    /** Seen on the road in since the last time that nobody saw it. */
    private var watched = false

    private var place: LatLon? = null
    private var placeTime = Double.NaN
    private var time = 0.0

    /** Where the car stands or stood last, and since when it is seen there without a break. */
    private var stand: LatLon? = null
    private var standSince = 0.0
    val standsSince get() = standSince

    /**
     * The phone sends its position and the values of the car in samples of their own. So a flag that is missing says nothing, and the last
     * one counts until the car moves, or tells something else, or is silent for [UNSEEN_S].
     */
    private var parks = false
    private var charges = false
    private var flagTime = Double.NEGATIVE_INFINITY

    /** Where it told them. Null until the next position when the last one is old. */
    private var flagPlace: LatLon? = null

    /** The last speed was one of driving. It wins over the flags, because a flag can be stuck, and some cars say "charging" on a descent. */
    private var fast = false
    private var speedTime = 0.0

    /** Whether the last speed was one of driving, also when it did not count. */
    private var drove = false
    private var kmhTime = Double.NEGATIVE_INFINITY
    private val isFast get() = fast && time - speedTime <= FRESH_FIX_S
    private val flagCounts get() = time - flagTime <= UNSEEN_S

    /** The car says so. */
    val isCharging get() = charges && flagCounts

    /** Metres by the speed of the car since its position has not changed. A phone in a tunnel can repeat the last one. */
    private var hiddenM = 0.0

    /** Near [stop]. [lowest] is the lowest measured battery since then. It counts for the stop until the first values after the car has left. */
    private class Visit(val stop: Int, var lowest: Double?) {
        var first: Double? = null

        /** Where it stood, once it is known that it was there. */
        var stood: LatLon? = null
        var left = false

        /** It was seen at this stop, and not only near it before the positions ended. */
        var placed = false
        var above = 0
        var valuesAfter = 0
    }

    private var visit: Visit? = null

    /** Where the car stood for each stop. */
    private val stoodAt = mutableMapOf<Int, LatLon>()
    private var value: Double? = null

    /** No value since the last visit. A rise after it can come from there, so it proves nothing about another stop. */
    private var doubtful = false

    /** The higher one of the last two values, because one can be nonsense. */
    private var before: Double? = null
        get() = field.takeIf { !doubtful }
    private var valueTime = Double.NEGATIVE_INFINITY

    /** The stop to ask the driver about, and where the car stood. */
    private var question: Pair<Int, LatLon>? = null
        set(value) {
            field = value
            farFromIt = false
        }

    /** Once far away the question stays, or it would come and go with every swing of the position. */
    private var farFromIt = false

    val isStanding get() = (parks || charges) && flagCounts || time - placeTime <= FRESH_FIX_S && time - standSince >= STAND_S

    /** It charges now, or stands where it stopped for the charger. */
    val isVisiting get() = isCharging || isStanding && visit?.stood != null && !visit!!.left

    /** Only the driver knows whether it charged there. Null again with the next battery value. */
    val asks get() = question?.takeIf { time - valueTime > NO_VALUE_S && farFromIt }?.first

    /** It stood near the stop of [asks] and not at it, so it was perhaps at another charger. */
    val instead get() = question?.let { (stop, at) -> distanceM(at, at(stop)) > AT_CHARGER_M } == true

    private fun at(stop: Int) = plan.stops[stop].run { LatLon(lat, lon) }

    fun away(stop: Int) = place?.let { distanceM(it, at(stop)) }

    /** The first point of the line where the car can be after its last stop, when it is there already. */
    fun begin(along: Double) = settled?.takeIf { stopM[it] <= along + 5 }?.let(lineEnd) ?: 0

    /** A new position. Returns up to which point of the line the car can be. */
    fun move(position: LatLon, utc: Double, kmh: Double?): Int {
        time = utc
        val unseen = placeTime.isNaN() || utc - placeTime > UNSEEN_S
        if (placeTime.isNaN()) watched = known?.isEmpty() == true && distanceM(position, line.first()) < LEFT_M else if (unseen) watched = false
        val before = place
        place = position
        question?.let { (_, at) -> if (distanceM(position, at) > LEFT_M) farFromIt = true }
        val moved = stand.let { it == null || distanceM(it, position) > STAND_M }
        if (moved) stand = position
        val told = flagPlace ?: position.also { flagPlace = it }
        if (distanceM(told, position) > STAND_M) {
            parks = false
            charges = false
        }
        hiddenM = if (moved) 0.0 else hiddenM + (kmh ?: 0.0) / 3.6 * min(utc - placeTime, FRESH_FIX_S)
        if (moved || !(utc - placeTime <= FRESH_FIX_S)) standSince = utc
        placeTime = utc
        drives(kmh)
        // As long as it stands, everything belongs to the same stop.
        if (moved || visit == null || visit!!.left && isCharging) come(position)
        // It was near before and after the time in which nobody saw it.
        if (unseen && before != null) open?.takeIf { distanceM(before, at(it)) < INSTEAD_M && distanceM(position, at(it)) < INSTEAD_M && visit?.stop == it }?.let { settle(UNSURE) }
        return end(position)
    }

    private fun drives(kmh: Double?) {
        // One sample can come here twice.
        if (kmh == null || time == kmhTime) return
        kmhTime = time
        val single = kmh > WALKING_KMH && !drove
        drove = kmh > WALKING_KMH
        // A phone that stands says a wrong speed now and then. While the car charges it takes two, or the movement that ends the flag.
        if (single && isCharging) return
        fast = drove
        speedTime = time
        if (!fast) return
        standSince = time
        parks = false
        charges = false
    }

    private fun come(position: LatLon) {
        // Only what the battery does while the car stands there says something about the charger, so it counts from the last move.
        visit?.takeIf { it.stood == null && !doubtful }?.let {
            it.lowest = before
            it.above = 0
        }
        val near = visits.keys.filter {
            val away = distanceM(position, at(it))
            when {
                visits[it] == OPEN -> away <= INSTEAD_M && (it == open || stopM[it] - stopM[open!!] < 3 * INSTEAD_M)
                // After it has left, only the way back to the place counts, and not a queue on the road beside it.
                away <= AT_CHARGER_M || stoodAt[it]?.let { at -> distanceM(position, at) <= AT_CHARGER_M } == true -> true
                else -> visits[it] == UNSURE && isCharging && away <= INSTEAD_M
            }
        }
        val now = visit
        if (near.isEmpty()) {
            if (now?.stood == null) visit = null else now.left = true
            return
        }
        // Two stops of a trip can be the same charger. Then it is the one that is still open.
        val stop = near.minWith(compareBy({ (distanceM(position, at(it)) / STAND_M).toInt() }, { visits[it] != OPEN }, { it }))
        if (now == null || now.stop != stop) visit = Visit(stop, before) else now.left = false
    }

    /** Up to the next open stop. On the road out of it that is not the road in, the car has passed it. */
    private fun end(position: LatLon): Int {
        pastStop = null
        while (true) {
            val stop = open ?: return line.lastIndex
            val end = lineEnd(stop)
            val onWayIn = line.nearest(position, 0, end).distanceM <= ON_ROAD_M
            val onWayOut = line.nearest(position, end, line.lastIndex).distanceM <= ON_ROAD_M
            if (onWayIn || !onWayOut) {
                goneFixes = 0
                if (onWayIn && !onWayOut) watched = true
                return end
            }
            if (!watched) {
                if (visit?.left == false && visit?.stop != stop) {
                    // The car is at another stop now, so what comes belongs to that one.
                    visits[stop] = UNSURE
                } else {
                    // It can have charged there, and the next values tell it.
                    visit = Visit(stop, before).also { it.left = true }
                    settle(UNSURE)
                }
                continue
            }
            val away = distanceM(position, at(stop))
            // No wrong position is on the road of the plan that far away.
            if (away < GONE_M || ++goneFixes < GONE_FIXES && away < 5 * GONE_M) {
                pastStop = stop
                return end
            }
            skip()
            passed = stop
        }
    }

    /** The driver goes on without the next stop, or the car is gone. */
    fun skip() {
        visits[open ?: return] = SKIPPED
        goneFixes = 0
        if (visit?.stood == null) visit = null
    }

    /** The battery as the car or the driver says it. Without the points that the descents so far gave back, because they are no charge. */
    fun battery(now: Double, typed: Boolean) {
        val last = value
        before = if (last == null || doubtful) now else max(last, now)
        value = now
        valueTime = time
        question = null
        doubtful = false
        val visit = visit ?: return
        val lowest = visit.lowest
        if (lowest == null) {
            // Nobody knows what it had before, so it counts from here. The first value can be a wrong one.
            if (typed || visit.first != null) visit.lowest = max(visit.first ?: now, now) else visit.first = now
        } else {
            visit.above = if (now >= lowest + CHARGED_POINTS) visit.above + 1 else 0
            // A car that only drives through charges nothing there. The values of the charger before can be late.
            if (visit.stood != null && visit.above >= if (typed) 1 else 2) return settle(if (isPlaced(visit)) CHARGED else UNSURE)
            visit.lowest = min(lowest, if (typed) now else max(last ?: now, now))
        }
        // Near the charger a value from before can still come.
        if (visit.left && away(visit.stop)!! > INSTEAD_M && visit.above == 0 && ++visit.valuesAfter >= 2) this.visit = null
    }

    /** Whether the car is known to be at this stop and at no other one. When it is not seen at the charger itself, it can be at the next one. */
    private fun isPlaced(visit: Visit): Boolean {
        if (visit.placed || visit.left) return true
        val near = away(visit.stop)!! <= AT_CHARGER_M
        val alone = visits.none { (stop, state) -> stop != visit.stop && state == OPEN && abs(stopM[stop] - stopM[visit.stop]) < 3 * INSTEAD_M }
        val seen = time - placeTime <= FRESH_FIX_S && hiddenM < AT_CHARGER_M
        return if (seen) near || alone else near && alone
    }

    /** What a sample says about the car. Null is unknown and changes nothing. Call it after [move] and before [battery]. */
    fun tell(utc: Double, charges: Boolean?, parks: Boolean?, kmh: Double?) {
        time = utc
        drives(kmh)
        if (charges != null) this.charges = charges && !isFast
        if (parks != null) this.parks = parks && !isFast
        if (charges != null || parks != null) {
            flagTime = utc
            flagPlace = place?.takeIf { utc - placeTime <= FRESH_FIX_S }
        }
    }

    /** Whether it is at a charger. Call it after [battery]. */
    fun observe() {
        val visit = visit?.takeIf { !it.left } ?: return
        val stood = time - standSince
        if (isCharging) settle(if (isPlaced(visit)) CHARGED else UNSURE)
        else if (isStanding && time - placeTime <= FRESH_FIX_S && (away(visit.stop)!! <= AT_CHARGER_M || stood >= LONG_STAND_S)) settle(UNSURE)
    }

    /** Another tracker of the same drive has seen more. */
    fun take(known: Map<Int, StopVisit>) = known.forEach { (stop, state) -> if (stop in visits) visits[stop] = state }

    /** What the driver says about the stop of [asks]. */
    fun answer(charged: Boolean) {
        question?.let { if (charged) visits[it.first] = CHARGED }
        question = null
    }

    private fun settle(state: StopVisit) {
        val visit = visit!!
        // The stops before it are behind the car, and nobody saw a charge there.
        for (stop in visits.keys) if (stop < visit.stop && visits[stop] == OPEN) visits[stop] = UNSURE
        if (visits[visit.stop] != CHARGED) visits[visit.stop] = state
        // The place moves only to the charger, or a slow queue would take it along.
        if (visit.stood == null || !visit.left && (isCharging || away(visit.stop)!! <= AT_CHARGER_M)) visit.stood = if (visit.left) at(visit.stop) else stand
        stoodAt[visit.stop] = visit.stood!!
        if (isPlaced(visit)) visit.placed = true
        doubtful = true
        passed = null
        pastStop = null
        goneFixes = 0
        if (state == CHARGED) {
            question = null
            if (visit.left) this.visit = null
        } else if (visits[visit.stop] == UNSURE) {
            question = visit.stop to visit.stood!!
        }
    }
}
