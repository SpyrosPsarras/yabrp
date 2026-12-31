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
private const val STILL_M = 50.0

/** GPS moves a car that stands by less than this. */
private const val SWING_M = 30.0
private const val STAND_S = 120.0
internal const val FRESH_FIX_S = 60.0
private const val WALKING_KMH = 7.0

/** Without a position for longer than this, nobody saw what the car did. */
private const val UNSEEN_S = 300.0

/** The measured battery went up by this much, twice in a row, so that one wrong value is no charge. */
private const val CHARGED_POINTS = 5.0
private const val NO_VALUE_S = 120.0

/**
 * A new low battery warning waits this long at each charge stop, for the plug, the app and the first points of a slow charge. It is known
 * after [STAND_S] that the car stands, so this is 10 minutes after it came. Then only a sign of charging keeps it quiet, so a wrong idea
 * about the place never costs more.
 */
private const val QUIET_S = 480.0

/** Without values nobody knows anything against the plan. So it waits for the planned stay and this much more, once at each stop. */
private const val QUIET_AFTER_PLAN_S = 600.0

/** A slow charge gives a point in some minutes. */
private const val ROSE_S = 600.0
private const val ROSE_POINTS = 2.0

/**
 * What is known about each charge stop of a plan. All of it comes from observations: positions, the measured battery, "it charges" and
 * the driver. It never looks at what the model expects, but for
 * one case: a driver who types the battery at the charger corrects what the app shows there.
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

    /** The same with a smaller circle, which GPS noise can leave. */
    private var still: LatLon? = null
    private var stillSince = 0.0
    val standsSince get() = standSince

    /**
     * The phone sends its position and the values of the car in samples of their own. So a flag that is missing says nothing, and the last
     * one counts until the car moves, or tells something else, or is silent for [UNSEEN_S].
     */
    private var parks = false
    private var charges = false
    private var parksTime = Double.NEGATIVE_INFINITY
    private var chargesTime = Double.NEGATIVE_INFINITY

    /** The driver said so and not the car. He says it once, so it counts until the car moves or tells something else. */
    private var driverSaid = false

    /** Where it said "charging". Null until the next position when the last one is old. */
    private var flagPlace: LatLon? = null

    /** The first position far from there. */
    private var jumpPlace: LatLon? = null

    /** The last speed was one of driving. It wins over the flags, because a flag can be stuck, and some cars say "charging" on a descent. */
    private var fast = false
    private var speedTime = 0.0

    /** Whether the last speed was one of driving, also when it did not count. */
    private var drove = false
    private var kmhTime = Double.NEGATIVE_INFINITY
    private val isFast get() = fast && time - speedTime <= FRESH_FIX_S

    /** The car or the driver says so. */
    val isCharging get() = charges && (driverSaid || time - chargesTime <= UNSEEN_S)

    /** Metres by the speed of the car since its position has not changed. A phone in a tunnel can repeat the last one. */
    private var hiddenM = 0.0
    private var samePlace: LatLon? = null

    /** Near [stop]. [lowest] is the lowest measured battery since then. It counts for the stop until the first values after the car has left. */
    private class Visit(val stop: Int, var lowest: Double?) {
        var first: Double? = null

        /** The battery that the app showed before the driver typed the first value here. */
        var shown: Double? = null

        /** Where it stood, once it is known that it was there. */
        var stood: LatLon? = null
        var left = false

        /** It was seen at this stop, and not only near it before the positions ended. */
        var placed = false
        var above = 0
        var valuesAfter = 0

        /** The lowest battery while it stood, the level of the last rise, and when that was. It takes two values for each, because one can be wrong. */
        var low: Double? = null
        var level: Double? = null
        var roseTime = Double.NEGATIVE_INFINITY
    }

    private var visit: Visit? = null

    /** Where the car stood for each stop. */
    private val stoodAt = mutableMapOf<Int, LatLon>()

    /** Since when it is known that the car was there, once for each stop. */
    private val quietSince = mutableMapOf<Int, Double>()

    /** Where it stood at the charger itself, and not only near it. */
    private val atCharger = mutableMapOf<Int, LatLon>()

    /** How long the car told nothing there. In that time nobody knew whether it charges, so it does not count. */
    private val silentS = mutableMapOf<Int, Double>()
    private var carTime = Double.NEGATIVE_INFINITY

    /** The car was there before this tracker began, and nobody knows for how long. A restart gives no new quiet time. */
    private val restored = known.orEmpty().filterValues { it != OPEN }.keys.toMutableSet()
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

    val isStanding get() = isCharging || parks && time - parksTime <= UNSEEN_S || time - placeTime <= FRESH_FIX_S && time - standSince >= STAND_S

    /** It charges now, or stands where it stopped for the charger. */
    val isVisiting get() = isCharging || isStanding && visit?.run { stood != null && !left } == true

    /** Found at the open charge stop after a time without positions, and since when. It takes [STAND_S] to see whether it stands there. */
    private var found: Pair<Double, LatLon>? = null

    /** The car stands at a charger, or stood at one and has told no battery since. Then more battery is no surprise. */
    val mayHaveCharged get() = isVisiting || question != null

    /** A new low battery warning waits: the car charges, or it has just come to the charger. */
    val isQuiet get() = isCharging || found?.let { (since) -> time - since <= STAND_S + FRESH_FIX_S / 2 } == true || isVisiting && visit?.run {
        val since = quietSince[stop] ?: time
        val planned = plan.stops[stop].run { chargeMinutes + waitMinutes } * 60
        if (time - carTime > NO_VALUE_S) time - since <= planned + QUIET_AFTER_PLAN_S
        else stop !in restored && time - since - (silentS[stop] ?: 0.0) <= QUIET_S || time - roseTime <= ROSE_S
    } == true

    /** Only the driver knows whether it charged there. Null again with the next battery value. */
    val asks get() = question?.takeIf { time - valueTime > NO_VALUE_S && farFromIt }?.first

    /** It stood near the stop of [asks] and not at it, so it was perhaps at another charger. */
    val instead get() = question?.let { (stop, at) -> distanceM(at, at(stop)) > AT_CHARGER_M } == true

    private fun at(stop: Int) = plan.stops[stop].run { LatLon(lat, lon) }

    /** Without a position it is nowhere near. */
    fun away(stop: Int) = place?.let { distanceM(it, at(stop)) } ?: Double.MAX_VALUE

    /**
     * The car stood at [stop], or is behind it, and is seen driving or away from it. Silence is no sign, because a phone sleeps at a charger.
     * Nor is a queue on the way there, which makes the stop [UNSURE] too.
     */
    fun hasLeft(stop: Int): Boolean {
        val here = place ?: return false
        if (visits[stop].let { it == null || it == OPEN } || !isFast && away(stop) <= AT_CHARGER_M) return false
        val end = lineEnd(stop)
        val isBehind = line.nearest(here, end, line.lastIndex).distanceM <= ON_ROAD_M && line.nearest(here, 0, end).distanceM > ON_ROAD_M
        return isBehind || atCharger[stop]?.let { away(stop) >= distanceM(it, at(stop)) } == true
    }

    /** The first point of the line where the car can be after its last stop, when it is there already. */
    fun begin(along: Double) = settled?.takeIf { stopM[it] <= along + 5 }?.let(lineEnd) ?: 0

    /** A new position. Returns up to which point of the line the car can be. */
    fun move(position: LatLon, utc: Double, kmh: Double?): Int {
        time = utc
        val unseen = placeTime.isNaN() || utc - placeTime > UNSEEN_S
        if (placeTime.isNaN()) watched = known?.isEmpty() == true && distanceM(position, line.first()) < LEFT_M else if (unseen) watched = false
        // Before the lines below decide about the stop.
        if ((kmh ?: 0.0) > WALKING_KMH || found?.let { (_, at) -> distanceM(at, position) > STAND_M } == true) found = null
        else if (unseen) found = open?.takeIf { distanceM(position, at(it)) <= AT_CHARGER_M }?.let { utc to position }
        val before = place
        place = position
        question?.let { (_, at) -> if (distanceM(position, at) > LEFT_M) farFromIt = true }
        val moved = stand.let { it == null || distanceM(it, position) > STAND_M }
        val drives = kmh != null && (drove || kmh > WALKING_KMH)
        if (moved) stand = position
        if (still?.let { distanceM(it, position) <= STILL_M } != true || !(utc - placeTime <= FRESH_FIX_S)) {
            still = position
            stillSince = utc
        }
        // With a speed of zero, a jump is the phone that finds the right place again, and no way that the car drove.
        val jumped = moved && kmh != null && !drives && utc - placeTime <= FRESH_FIX_S
        if (moved && !jumped) parks = false
        if (jumped) flagPlace = position
        val toldM = distanceM(flagPlace ?: position.also { flagPlace = it }, position)
        if (toldM > LEFT_M) charges = false
        else if (toldM > STAND_M) {
            // A phone can repeat an old position and then find the right one. While the car charges it takes a speed too, or another move.
            val jump = jumpPlace
            if (jump == null && isCharging && (kmh ?: 0.0) <= WALKING_KMH) jumpPlace = position
            else if (jump == null || distanceM(jump, position) > STAND_M) charges = false
        }
        val same = samePlace?.let { distanceM(it, position) <= STAND_M } == true
        if (!same) samePlace = position
        hiddenM = if (!same) 0.0 else hiddenM + (kmh ?: 0.0) / 3.6 * min(utc - placeTime, FRESH_FIX_S)
        // A phone sleeps while the car charges. At the same place it has stood there all the time.
        val stays = !drives && visit?.run { stood != null && !left } == true
        // The last place can be up to 100 m before the one where it stopped. When GPS noise passes that border, it has not driven.
        if (moved && !jumped || !(utc - placeTime <= FRESH_FIX_S) && !stays) standSince = stillSince
        placeTime = utc
        drives(kmh)
        // As long as it stands, everything belongs to the same stop.
        if (moved || drives || visit.let { it == null || it.left && (isCharging || isStanding && away(it.stop) <= AT_CHARGER_M) }) come(position)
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
        // A phone that stands says a wrong speed now and then. At a charger it takes two, or a movement.
        if (single && isVisiting) return
        fast = drove
        speedTime = time
        if (!fast) return
        standSince = time
        stillSince = time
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
                visits[it] == OPEN -> away <= INSTEAD_M && (it == open || open?.let { open -> stopM[it] - stopM[open] < 3 * INSTEAD_M } == true)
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

    /** Nobody asks about the stop that the car has [passed] any more. It stays [SKIPPED]. */
    fun forgetPassed() {
        passed = null
    }

    /** The driver goes on without the next stop, or the car is gone. */
    fun skip() {
        visits[open ?: return] = SKIPPED
        goneFixes = 0
        if (visit?.stood == null) visit = null
    }

    /**
     * The battery as the car or the driver says it, and what the driver saw before it. Both without the points that the descents so far gave
     * back, because they are no charge.
     */
    fun battery(now: Double, typed: Boolean, shown: Double) {
        val last = value
        before = if (last == null || doubtful) now else max(last, now)
        value = now
        valueTime = time
        if (!typed) {
            visit?.takeIf { isVisiting }?.let { visit ->
                val silent = time - max(carTime, quietSince[visit.stop] ?: time) - NO_VALUE_S
                if (silent > 0) silentS.merge(visit.stop, silent, Double::plus)
            }
            carTime = time
        }
        question = null
        doubtful = false
        val visit = visit ?: return
        if (visit.stood != null && last != null) {
            val sure = min(last, now)
            val low = max(last, now).let { min(visit.low ?: it, it) }.also { visit.low = it }
            if (sure >= (visit.level ?: low) + ROSE_POINTS) {
                visit.level = sure
                visit.roseTime = time
            }
        }
        if (typed && isVisiting) {
            // The last value can be from long ago, or there is none. The driver compares with what the app showed on arrival, and corrects that.
            val arrived = visit.shown ?: shown.also { visit.shown = it }
            if (now >= arrived + CHARGED_POINTS) return settle(if (isPlaced(visit)) CHARGED else UNSURE)
        }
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
        if (visit.left && away(visit.stop) > INSTEAD_M && visit.above == 0 && ++visit.valuesAfter >= 2) this.visit = null
    }

    /** Whether the car is known to be at this stop and at no other one. When it is not seen at the charger itself, it can be at the next one. */
    private fun isPlaced(visit: Visit): Boolean {
        if (visit.placed || visit.left) return true
        val near = away(visit.stop) <= AT_CHARGER_M
        val alone = visits.none { (stop, state) -> stop != visit.stop && state == OPEN && abs(stopM[stop] - stopM[visit.stop]) < 3 * INSTEAD_M }
        val seen = time - placeTime <= FRESH_FIX_S && hiddenM < AT_CHARGER_M
        return if (seen) near || alone else near && alone
    }

    /** What a sample says about the car. Null is unknown and changes nothing. Call it after [move] and before [battery]. */
    fun tell(utc: Double, charges: Boolean?, parks: Boolean?, kmh: Double?, byDriver: Boolean) {
        time = utc
        drives(kmh)
        // One speed does not end a charge, but none begins on the way out of the place. At the place itself the speed was a wrong one.
        val leaves = drove && utc - kmhTime <= FRESH_FIX_S && visit?.stood?.let { stood -> place?.let { distanceM(it, stood) > SWING_M } } != false
        if (charges != null) this.charges = charges && !isFast && (isCharging || !leaves)
        if (parks != null) this.parks = parks && !isFast
        if (parks != null) parksTime = utc
        if (charges != null) {
            chargesTime = utc
            driverSaid = charges && (byDriver || driverSaid)
            jumpPlace = null
            flagPlace = place?.takeIf { utc - placeTime <= FRESH_FIX_S }
        }
    }

    /** Whether it is at a charger. Call it after [battery]. */
    fun observe() {
        val visit = visit?.takeIf { !it.left } ?: return
        val stood = time - standSince
        if (isCharging) settle(if (isPlaced(visit)) CHARGED else UNSURE)
        else if (isStanding && time - placeTime <= FRESH_FIX_S && (away(visit.stop) <= AT_CHARGER_M || stood >= LONG_STAND_S)) settle(UNSURE)
    }

    /** Another tracker of the same drive has seen more. */
    fun take(known: Map<Int, StopVisit>) = known.forEach { (stop, state) ->
        if (stop !in visits) return@forEach
        if (state != OPEN && stop !in quietSince) restored += stop
        visits[stop] = state
    }

    /** What the driver says about the stop of [asks]. */
    fun answer(charged: Boolean) {
        question?.let { if (charged) visits[it.first] = CHARGED }
        question = null
    }

    private fun settle(state: StopVisit) {
        val visit = visit ?: return
        // The stops before it are behind the car, and nobody saw a charge there.
        for (stop in visits.keys) if (stop < visit.stop && visits[stop] == OPEN) visits[stop] = UNSURE
        if (visits[visit.stop] != CHARGED) visits[visit.stop] = state
        if (visit.stood == null || !visit.left && (isCharging || !drove && time - stillSince >= STAND_S && away(visit.stop) <= AT_CHARGER_M)) visit.stood = if (visit.left) at(visit.stop) else place
        val stood = visit.stood ?: at(visit.stop)
        stoodAt[visit.stop] = stood
        // Without positions it can only be known that it was near, and its time begins when it stands there.
        if (isStanding && !visit.left) {
            // A queue before the charger does not use up the time of the charge.
            val here = place
            if (here != null && away(visit.stop) <= AT_CHARGER_M) {
                val before = atCharger[visit.stop]
                if (before == null) {
                    quietSince[visit.stop] = min(time, stillSince + STAND_S)
                    silentS -= visit.stop
                }
                if (before == null || away(visit.stop) < distanceM(before, at(visit.stop))) atCharger[visit.stop] = here
            }
            quietSince.getOrPut(visit.stop) { min(time, standSince + STAND_S) }
        }
        if (isPlaced(visit)) visit.placed = true
        doubtful = true
        passed = null
        pastStop = null
        goneFixes = 0
        if (state == CHARGED) {
            question = null
            if (visit.left) this.visit = null
        } else if (visits[visit.stop] == UNSURE) {
            question = visit.stop to stood
        }
    }
}
