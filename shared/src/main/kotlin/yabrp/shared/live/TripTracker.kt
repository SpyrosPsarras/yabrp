package yabrp.shared.live

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import yabrp.shared.api.ArrivalChange
import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.Notice
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopForecast
import yabrp.shared.geo.LatLon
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
private const val LEARN_EVERY_M = 2_000.0

/**
 * The battery % of the car is right to about this many points. Rounding is 0.3 of it. The rest is delay: 30 seconds late on a
 * climb is almost a point, and it stays for many km.
 */
private const val BATTERY_NOISE = 1.0

/** Before the trip, two out of three cars are within this share of the model. */
private const val DRIVING_SPREAD = 0.15

/** How far the consumption drifts on 20 km. It sets how fast old road is forgotten. */
private const val DRIFT_PER_20_KM = 0.03

/** The model of hills is right to this share. */
private const val HILL_NOISE = 0.1
internal const val MIN_DRIVING = 0.7
internal const val MAX_DRIVING = 1.6
private const val MIN_SPEED = 0.8
private const val MAX_SPEED = 1.25

/** Slower than this share of the plan is a traffic jam, not the driver. */
private const val JAM_SPEED = 0.5
private const val SMOOTH_M = 20_000.0

/** Less movement than this in 2 minutes is standing. */
private const val STILL_M = 100.0
private const val STILL_S = 120.0

/** Without a position for longer than this, the car may have stopped or charged unseen. */
private const val GAP_S = 300.0
private const val FRESH_S = 120.0

/** A battery value this far from the estimate is wrong, unless [SURE] in a row say the same. */
private const val JUMP_POINTS = 5.0
private const val SURE = 3

private const val OFF_ROUTE_M = 1_000.0
private const val BACK_ON_ROUTE_M = 500.0
private const val AT_STOP_M = 500.0

/** The queue for a ferry is within this distance of the port. */
private const val AT_PORT_M = 500.0

private const val LOW_MARGIN = 3.0

/** The planner uses the battery down to the minimum, so a low arrival is news only when the plan did not say it. */
private const val LOW_BELOW_PLAN = 3.0
private const val LOW_END = 2.0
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
 * It keeps two numbers and how sure it is of each: the battery, and a factor on the energy for driving. After each 2 km it moves
 * the battery by what the model gives exactly that road, at the real speed and with the hills, and compares the result with the car.
 * The difference moves both numbers, each by its share of the doubt (a Kalman filter). Early in a trip a difference is most
 * likely rounding of the battery %, later it is the consumption.
 */
class TripTracker(private val plan: Plan, start: Correction = plan.correction, private val onStep: (LiveStep) -> Unit = {}) {
    private val profile = requireNotNull(plan.profile) { "The plan has no road to follow" }
    private val planned = EnergyRoad(profile)
    private var road = planned
    private val fullWh = profile.batteryWh
    private val line = decodePolyline(plan.polyline)
    private val lineM = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus).toDoubleArray()
    private val stopM = plan.stops.runningFold(0.0) { sum, stop -> sum + stop.distanceM }.drop(1)

    private class Sea(val from: LatLon, val to: LatLon, val startM: Double, val endM: Double)

    private val seas = plan.stops.flatMapIndexed { i, stop ->
        stop.ferries.map { (stopM[i] - stop.distanceM + it.afterM).let { start -> Sea(LatLon(it.fromLat, it.fromLon), LatLon(it.toLat, it.toLon), start, start + it.distanceM) } }
    }

    /** The ferry that the car waits for or is on. */
    private val sea get() = seas.find { along >= it.startM - AT_PORT_M && along < it.endM - STILL_M }

    private var time = 0.0
    private var along = 0.0
    private var fixTime: Double? = null
    private var farFixes = 0
    private var off = false
    private var stillM = 0.0
    private var stillSince = 0.0
    private var standing = false

    private var soc: Double? = null
    private var socTime = 0.0
    private val odd = mutableListOf<Double>()

    private var driving = start.driving
    private var speed = start.speed

    // What is certain about the battery, in Wh, at the last comparison, and how the errors of both numbers go together.
    private var battery = plan.battery.first().percent / 100 * fullWh
    private var batteryVar = wh(2.0).pow(2)
    private var drivingVar = DRIVING_SPREAD.pow(2) * (1 - start.trust)
    private var bothVar = 0.0
    private var markM = 0.0
    private var markTime = 0.0
    private var gapSinceMark = false

    /** The next good battery value counts as it is. */
    private var relevel = true
    private var levelShown = false

    /** The battery at the start of a charge that the car says nothing about. */
    private var chargeFrom: Double? = null

    /** The battery after such a charge is a guess, so the next value of the car counts as it is. */
    private var guessed = false

    private val active = mutableListOf<Notice>()
    private val ended = mutableListOf<Notice>()

    val correction get() = Correction(driving, speed, (1 - drivingVar / DRIVING_SPREAD.pow(2)).coerceIn(0.0, 1.0))

    private fun wh(percent: Double) = percent / 100 * fullWh

    private fun percent(wh: Double) = (wh / fullWh * 100).coerceIn(0.0, 100.0)

    /** Metres driven along the plan. */
    val distanceM get() = along

    val isOffRoute get() = off

    /** False when the sample had nothing to use: no time, older than the last one, or impossible values. */
    fun add(sample: LiveSample): Boolean {
        val utc = sample.utc?.takeIf { it.isFinite() && it >= time } ?: return false
        val battery = sample.soc?.takeIf { it in 0.0..100.0 }
        val (lat, lon) = sample.lat to sample.lon
        val position = if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) LatLon(lat, lon) else null
        if (battery == null && position == null) return false
        if (time == 0.0) {
            markTime = utc
            stillSince = utc
        }
        time = utc
        if (position != null) move(position)
        standing = utc - stillSince >= STILL_S || sample.isParked == 1 || sample.isCharging == 1
        val good = battery != null && believe(battery)
        if (!standing) chargeFrom = null
        when {
            // The wait for a ferry says nothing about the car.
            (standing || off || relevel || guessed || seas.any { markM < it.endM && along > it.startM }) && good -> level()
            !off && utc - socTime > FRESH_S && (standing || sea != null) -> if (!chargeUnseen()) pause()
            !standing && !off && !relevel && good && along - markM >= LEARN_EVERY_M -> learn()
        }
        watch()
        return true
    }

    private fun move(position: LatLon) {
        val before = fixTime
        val seconds = if (before == null) 0.0 else time - before
        // Near the last place first, because a road can pass a place twice.
        val here = road.lineAt(along)
        val around = line.nearest(position, indexAt(here - 300), min(indexAt(here + 300 + 60 * seconds) + 1, line.lastIndex))
        val anywhere = line.nearest(position)
        val spot = if (around.distanceM <= anywhere.distanceM + 50) around else anywhere
        // A ship does not sail along the drawn line.
        val aboard = sea?.takeIf { !off && distanceM(it.from, position) + distanceM(position, it.to) < 1.5 * distanceM(it.from, it.to) + 2 * OFF_ROUTE_M }
        if (aboard != null && spot.distanceM > OFF_ROUTE_M) {
            farFixes = 0
            fixTime = time
            return
        }
        if (spot.distanceM > if (off) BACK_ON_ROUTE_M else OFF_ROUTE_M) {
            if (++farFixes >= 2 && !off) {
                pause()
                off = true
            }
            return
        }
        farFixes = 0
        val at = road.distanceAt(lineM[spot.index] + (lineM.getOrElse(spot.index + 1) { lineM.last() } - lineM[spot.index]) * spot.part)
        val jumped = at < along - 1000 || at > along + 1300 + 60 * seconds
        if (before == null || off || jumped) relevel = true
        off = false
        if (seconds > GAP_S) {
            gapSinceMark = true
            val drive = road.between(along, max(at, along)).seconds / speed
            if (seconds > drive * 1.5 + GAP_S || stopM.indices.any { stopM[it] > along && stopM[it] < at && plan.stops[it].chargeMinutes > 0 }) relevel = true
        }
        // GPS swings a few metres back and forth.
        if (at > along || jumped) along = at
        if (along < markM) markM = along
        fixTime = time
        if (abs(along - stillM) > STILL_M) {
            stillM = along
            stillSince = time
        }
    }

    private fun indexAt(line: Double) = lineM.binarySearch(line).let { if (it >= 0) it else max(-it - 2, 0) }

    private fun believe(value: Double): Boolean {
        if (guessed) {
            odd.clear()
            soc = value
            socTime = time
            return true
        }
        // While it stands or left the road, the model says nothing about the battery.
        val expected = if (standing || off) soc ?: percent(battery) else percent(estimateWh())
        val drive = if (standing || off) 0.0 else road.between(markM, along).drivingWh(speed)
        val doubt = percent(sqrt(max(0.0, batteryVar - 2 * drive * bothVar + drive * drive * drivingVar)))
        if (abs(value - expected) > max(JUMP_POINTS, 4 * doubt)) {
            odd += value
            val last = odd.takeLast(SURE)
            if (last.size < SURE || last.max() - last.min() > JUMP_POINTS) {
                step(StepKind.REJECTED, "the car says ${text(value)}, expected ${text(expected)}")
                return false
            }
            relevel = true
        }
        odd.clear()
        soc = value
        socTime = time
        return true
    }

    /** Takes the battery % of the car as it is. */
    private fun level() {
        battery = wh(soc!!)
        batteryVar = wh(BATTERY_NOISE).pow(2)
        bothVar = 0.0
        markM = along
        markTime = time
        gapSinceMark = false
        relevel = false
        guessed = false
        chargeFrom = null
        if (!levelShown) step(StepKind.LEVEL, if (off) "off the route" else if (standing) "standing or charging" else "start, gap or jump")
        levelShown = true
    }

    /** The car stands still or is on a ferry, and is silent: it is switched off, so it needs nothing until it drives again. */
    private fun pause() {
        battery = rolling()
        markM = along
        markTime = time
        guessed = true
    }

    /** The car stands at a charger and is silent: yabrp does not ask a car that charges. It charges as fast as the plan says. False away from a charger. */
    private fun chargeUnseen(): Boolean {
        val i = stopM.indices.firstOrNull { standing && plan.stops[it].chargeMinutes > 0 && abs(stopM[it] - along) <= AT_STOP_M } ?: return false
        val stop = plan.stops[i]
        val from = chargeFrom ?: rolling().also { chargeFrom = it }
        val full = max(from, wh(stop.departurePercent ?: 0.0))
        val perSecond = max(0.0, wh((stop.departurePercent ?: 0.0) - (stop.arrivalPercent ?: 0.0))) / (stop.chargeMinutes * 60)
        battery = min(full, from + perSecond * (time - stillSince))
        batteryVar = wh(JUMP_POINTS).pow(2)
        bothVar = 0.0
        markM = along
        markTime = time
        relevel = false
        guessed = true
        return true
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
        if (driven <= 0 || expected > fullWh) return level()

        batteryVar += -2 * driven * bothVar + driven * driven * drivingVar + (HILL_NOISE * part.hillWh).pow(2)
        bothVar -= driven * drivingVar
        drivingVar = min(drivingVar + DRIFT_PER_20_KM.pow(2) * metres / SMOOTH_M, DRIVING_SPREAD.pow(2))
        val doubt = batteryVar + wh(BATTERY_NOISE).pow(2)
        val difference = wh(soc!!) - expected
        val batteryShare = batteryVar / doubt
        val drivingShare = bothVar / doubt
        val before = battery
        battery = min(fullWh, expected + batteryShare * difference)
        driving = (driving + drivingShare * difference).coerceIn(MIN_DRIVING, MAX_DRIVING)
        drivingVar -= drivingShare * bothVar
        bothVar *= 1 - batteryShare
        batteryVar *= 1 - batteryShare

        if (!gapSinceMark && realSpeed > JAM_SPEED) speed = (speed + (1 - exp(-metres / SMOOTH_M)) * (realSpeed - speed)).coerceIn(MIN_SPEED, MAX_SPEED)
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

    /** The battery now, also between two values of the car. */
    private fun estimateWh(): Double {
        return if (off) battery else rolling()
    }

    private fun rolling(): Double {
        val part = road.between(markM, along)
        val heating = if (part.seconds > 0) part.heatWh * (time - markTime) / part.seconds else 0.0
        return min(fullWh, battery - driving * part.drivingWh(speed) - part.hillWh - heating)
    }

    private class Arrival(val index: Int, val percent: Double, val lowest: Double)

    /** The battery at each stop ahead. It charges as planned, except at the stop [without]. */
    private fun arrivals(road: EnergyRoad, startWh: Double, correction: Correction, without: Int = -1): List<Arrival> {
        var at = along
        var left = startWh
        return (nextStop()..plan.stops.lastIndex).map { i ->
            var lowest = left
            road.walk(at, stopM[i]) {
                left = min(fullWh, left - it.wh(correction))
                lowest = min(lowest, left)
            }
            val arrival = Arrival(i, left / fullWh * 100, lowest / fullWh * 100)
            val stop = plan.stops[i]
            if (stop.chargeMinutes > 0 && i != without) left = max(left, wh(stop.departurePercent ?: 0.0))
            at = max(at, stopM[i])
            arrival
        }
    }

    /** A stop counts as next until the car is well past it, because it charges there. */
    private fun nextStop() = (1..plan.stops.lastIndex).firstOrNull { stopM[it] > along - AT_STOP_M } ?: plan.stops.lastIndex

    private fun expected(at: Double): Double {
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
        val now = estimateWh()
        val arrivals = if (off) emptyList() else arrivals(road, now, correction)
        return LiveStatus(
            utc = time,
            batteryPercent = if (live) soc!! else percent(now),
            batteryLive = live,
            batteryAgeS = age?.toLong(),
            expectedPercent = expected(along),
            distanceM = along,
            offRoute = off,
            correction = correction,
            stops = arrivals.map {
                val stop = plan.stops[it.index]
                StopForecast(
                    it.index, stop.kind, stop.name, max(0.0, stopM[it.index] - along), max(0.0, it.percent), stop.arrivalPercent ?: 0.0,
                    minimum(stop), max(0.0, it.lowest),
                )
            },
            why = if (off) null else why(now),
            notices = active.toList(),
            replan = active.any { it.kind != NoticeKind.SURPLUS },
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
        // On board nobody can do anything, and the ship moves the car.
        if (!off && sea != null) return
        if (off) return set(listOf(Notice(NoticeKind.OFF_ROUTE, time, text = "You left the planned road. Replan?")))
        val arrivals = arrivals(road, estimateWh(), correction)
        // At a stop the battery is what it is. The question is the next one.
        val ahead = arrivals.filter { stopM[it.index] > along + AT_STOP_M }
        set(listOfNotNull(ahead.firstOrNull()?.let(::low), ahead.firstOrNull { plan.stops[it.index].chargeMinutes > 0 }?.let(::surplus)))
    }

    private fun isOn(kind: NoticeKind, stop: Int) = active.any { it.kind == kind && it.stopIndex == stop }

    private fun low(arrival: Arrival): Notice? {
        val stop = plan.stops[arrival.index]
        val plannedPercent = stop.arrivalPercent ?: 0.0
        val minimum = minimum(stop)
        fun notice(kind: NoticeKind, percent: Double, plannedPercent: Double, minimum: Double, text: String) =
            Notice(kind, time, arrival.index, max(0.0, percent), plannedPercent, minimum, text = text)

        val limit = min(minimum + LOW_MARGIN, plannedPercent - LOW_BELOW_PLAN)
        if (arrival.percent < limit + if (isOn(NoticeKind.LOW_ARRIVAL, arrival.index)) LOW_END else 0.0) {
            val than = if (arrival.percent < minimum) "below" else "close to"
            return notice(NoticeKind.LOW_ARRIVAL, arrival.percent, plannedPercent, minimum, "Arrive ${stop.name} at ${text(max(0.0, arrival.percent))}, $than your ${text(minimum)}. Replan?")
        }
        val plannedLowest = plan.battery.filter { it.distanceM > along && it.distanceM <= stopM[arrival.index] }.minOfOrNull { it.percent } ?: plannedPercent
        val floor = min(profile.floorPercent, plannedLowest - LOW_BELOW_PLAN)
        if (arrival.lowest < floor + if (isOn(NoticeKind.LOW_ON_THE_WAY, arrival.index)) LOW_END else 0.0) {
            return notice(
                NoticeKind.LOW_ON_THE_WAY, arrival.lowest, plannedLowest, profile.floorPercent,
                "Down to ${text(max(0.0, arrival.lowest))} on the way to ${stop.name}, below your ${text(profile.floorPercent)}. Replan?",
            )
        }
        return null
    }

    private fun surplus(arrival: Arrival): Notice? {
        val stop = plan.stops[arrival.index]
        val more = arrival.percent - (stop.arrivalPercent ?: 0.0)
        val on = isOn(NoticeKind.SURPLUS, arrival.index)
        val canSkip = stop.kind == StopKind.CHARGER && canSkip(arrival.index, if (on) SKIP_END else SKIP_START)
        if (!canSkip && more < if (on) SURPLUS_END else SURPLUS_START) return null
        val text = "Arrive ${stop.name} at ${text(arrival.percent)}, planned ${text(stop.arrivalPercent ?: 0.0)}. " +
            if (canSkip) "You can skip this stop" else "You can charge less there"
        return Notice(NoticeKind.SURPLUS, time, arrival.index, arrival.percent, stop.arrivalPercent, minimum(stop), canSkip, text)
    }

    /** Whether the car gets to the next place to charge, or to the destination, without charging at this stop. */
    private fun canSkip(index: Int, margin: Double): Boolean {
        val after = arrivals(road, estimateWh(), correction, without = index).filter { it.index > index }
        val until = after.indexOfFirst { plan.stops[it.index].chargeMinutes > 0 }.let { if (it == -1) after.lastIndex else it }
        return after.take(until + 1).all { it.percent >= minimum(plan.stops[it.index]) + margin && it.lowest >= profile.floorPercent + margin }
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
