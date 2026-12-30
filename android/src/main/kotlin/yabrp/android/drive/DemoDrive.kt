package yabrp.android.drive

import yabrp.shared.api.LiveSample
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.nearest
import yabrp.shared.live.LATE_S
import yabrp.shared.plan.Plan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class DemoKind(val label: String, val use: Double, val dongleUntil: Double) {
    NORMAL("Planned", 1.0, 1.0),
    MORE_USE("+25% use", 1.25, 1.0),
    LOST_DONGLE("No dongle", 1.0, 0.15),
}

/**
 * The time of the demo: [startUtc] and then the time of the phone, times the pace. Another pace comes within a second, so nothing that is
 * drawn by this clock jumps. The time is that of SystemClock.uptimeMillis, as for the frames of the screen.
 */
class DemoClock(startMs: Long, startUtc: Double, pace: Double) {
    private var fromMs = startMs
    private var at = startUtc
    private var was = pace
    private var will = pace

    private fun seconds(nowMs: Long) = max(0L, nowMs - fromMs) / 1000.0
    fun pace(nowMs: Long) = was + (will - was) * min(1.0, seconds(nowMs) / CHANGE_S)
    fun utc(nowMs: Long): Double {
        val seconds = seconds(nowMs)
        val changing = min(seconds, CHANGE_S)
        return at + was * changing + (will - was) * changing * changing / (2 * CHANGE_S) + will * (seconds - changing)
    }

    fun go(nowMs: Long, pace: Double, atOnce: Boolean = false) {
        if (pace == will) return
        at = utc(nowMs)
        was = if (atOnce) pace else pace(nowMs)
        will = pace
        fromMs = nowMs
    }

    private companion object { const val CHANGE_S = 1.0 }
}

/** A car that knows where it is at every moment, so nobody has to guess between two positions. For the arrow of a demo. */
interface Track {
    /** The pace that the user chose. */
    val times: Int
    val still: Boolean

    /** The place and the direction at [nowMs] of SystemClock.uptimeMillis. */
    fun at(nowMs: Long): Pair<LatLon, Double>
}

/** A car that drives a plan at the planned speed. Only for debug builds: no GPS, no dongle, no real car. */
class DemoDrive(plan: Plan, private val kind: DemoKind, startUtc: Double, private val stepS: Double = 5.0) {
    var utc = startUtc
        private set
    var percent = plan.battery.first().percent
        private set
    private lateinit var road: Road
    private var along = 0.0
    private var next = 1
    private var chargeUntil: Double? = null
    private var dongle = true

    /** The battery values on their way to the dashboard, with their times. */
    private val shown = ArrayDeque<Pair<Double, Double>>()

    private class Road(val plan: Plan) {
        val profile = plan.profile!!
        val at = profile.distanceM.runningFold(0.0, Double::plus)
        val lineAt = profile.lineM.runningFold(0.0, Double::plus)
        val stopM = plan.stops.runningFold(0.0) { sum, stop -> sum + stop.distanceM }.drop(1)
        private val line = decodePolyline(plan.polyline)
        fun along(here: LatLon): Double {
            val spot = line.nearest(here)
            val metres = lineM[spot.index] + (lineM.getOrElse(spot.index + 1) { lineM.last() } - lineM[spot.index]) * spot.part
            val i = lineAt.binarySearch(metres).let { if (it >= 0) it else -it - 2 }.coerceIn(profile.lineM.indices)
            return at[i] + (metres - lineAt[i]) / max(profile.lineM[i], 1) * profile.distanceM[i]
        }

        private val lineM = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)

        /** The piece of the road that begins at or before [along]. The last one of them, because a piece can have no length. */
        fun piece(along: Double): Int {
            var i = at.binarySearch(along).let { if (it >= 0) it else -it - 2 }.coerceIn(profile.distanceM.indices)
            while (i < profile.distanceM.lastIndex && at[i + 1] <= along) i++
            return i
        }

        fun position(lineAt: Double): LatLon {
            val i = lineM.binarySearch(lineAt).let { if (it >= 0) it else -it - 2 }.coerceIn(0, max(0, line.size - 2))
            val part = ((lineAt - lineM[i]) / max(lineM[i + 1] - lineM[i], 0.001)).coerceIn(0.0, 1.0)
            return LatLon(line[i].lat + (line[i + 1].lat - line[i].lat) * part, line[i].lon + (line[i + 1].lon - line[i].lon) * part)
        }
    }

    init {
        follow(plan)
    }

    /** A replan. The car goes on from here with the battery it has. */
    fun follow(plan: Plan) {
        // The new plan begins where it was asked for, and the car has gone on since then.
        val here = if (this::road.isInitialized) here() else null
        road = Road(plan)
        along = here?.let(road::along) ?: 0.0
        next = 1
        chargeUntil = null
    }

    /** What the car says [stepS] seconds later. Null at the destination. */
    fun next(stepS: Double = this.stepS): LiveSample? {
        if (arrived) return null
        move(stepS)
        return sample()
    }

    private val arrived get() = along >= road.at.last() || next > road.plan.stops.lastIndex

    /** When it said something last. */
    private var saidAt = startUtc

    /** Goes on until [until], and gives what the car says on the way, one sample in each [everyS] of its own time. */
    fun run(until: Double, everyS: Double): List<LiveSample> = buildList {
        while (!arrived && saidAt + everyS <= until) {
            move(saidAt + everyS - utc)
            saidAt = utc
            add(sample())
        }
        if (!arrived) move(until - utc)
    }

    /** m/s now, and whether the car can tell its battery. */
    private var speed = 0.0
    private var tells = true

    /** Exactly as the plan says, also when the speed changes, a stop comes or the charge ends on the way. */
    private fun move(seconds: Double) {
        var left = seconds
        while (left > 1e-9) {
            val road = road
            val stop = road.plan.stops.getOrNull(next)
            if (stop == null || along >= road.at.last()) {
                utc += left
                return
            }
            val target = chargeUntil
            if (target != null) {
                val perSecond = max(1.0, target - (stop.arrivalPercent ?: 0.0)) / (stop.chargeMinutes * 60)
                val time = min(left, max(0.0, target - percent) / perSecond)
                percent = min(target, percent + perSecond * time)
                utc += time
                left -= time
                // A real dongle is silent now, because yabrp does not ask a car that charges.
                speed = 0.0
                tells = false
                if (percent >= target - 1e-9) {
                    chargeUntil = null
                    next++
                }
                continue
            }
            val i = road.piece(along)
            val p = road.profile
            val length = max(p.distanceM[i], 1)
            speed = length / max(p.seconds[i], 1).toDouble()
            val end = min(road.at[i + 1], road.stopM[next])
            val time = min(left, (end - along) / speed)
            // The last bit of a piece can be too short for a number.
            val to = if (time < left) max(end, along) else min(end, along + speed * time)
            val wh = (to - along) / length * (p.airWh[i] + p.rollWh[i] + p.hillWh[i] + p.heatWh[i])
            percent = (percent - (if (wh > 0) wh * kind.use else wh) / p.batteryWh * 100).coerceIn(0.0, 100.0)
            along = to
            utc += time
            left -= time
            // Only a ferry needs nothing, and there the car is off.
            tells = p.airWh[i] + p.rollWh[i] > 0
            if (along > kind.dongleUntil * road.at.last()) dongle = false
            if (along >= road.stopM[next]) {
                if (stop.chargeMinutes > 0 && (stop.departurePercent ?: 0.0) > percent) chargeUntil = stop.departurePercent else next++
            }
        }
    }

    /** Where the car is now, and the direction to a place on its road [aheadM] further on. Null when it stands or is at the end. */
    val place get() = here()
    fun heading(aheadM: Double): Double? {
        val (a, b) = here() to here(aheadM)
        return if (speed == 0.0 || distanceM(a, b) < 1) null else Math.toDegrees(kotlin.math.atan2(yabrp.shared.geo.eastM(a, b), yabrp.shared.geo.northM(a, b))).mod(360.0)
    }

    private fun here(aheadM: Double = 0.0): LatLon {
        val along = min(along + aheadM, road.at.last())
        val i = road.piece(along)
        return road.position(road.lineAt[i] + (along - road.at[i]) / max(road.profile.distanceM[i], 1) * road.profile.lineM[i])
    }

    private fun sample(): LiveSample {
        val here = here()
        val battery = tells
        // As late as the tracker expects it from a real car. A car that stops shows the right value before it goes silent.
        val last = !battery && shown.isNotEmpty()
        if (!battery) shown.clear() else shown += utc to percent
        while (shown.size > 1 && shown[1].first <= utc - LATE_S) shown.removeFirst()
        val percent = shown.firstOrNull()?.second ?: percent
        return LiveSample(utc, if ((battery || last) && dongle) (percent * 10).roundToInt() / 10.0 else null, speed = speed * 3.6, lat = here.lat, lon = here.lon, source = "demo")
    }
}
