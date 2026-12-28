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
        val road = road
        if (along >= road.at.last() || next > road.plan.stops.lastIndex) return null
        utc += stepS
        val target = chargeUntil
        if (target != null) {
            val stop = road.plan.stops[next]
            percent = min(target, percent + max(1.0, target - (stop.arrivalPercent ?: 0.0)) / (stop.chargeMinutes * 60) * stepS)
            if (percent >= target) {
                chargeUntil = null
                next++
            }
            // A real dongle is silent now, because yabrp does not ask a car that charges.
            return sample(speed = 0.0, battery = false)
        }
        val i = road.at.binarySearch(along).let { if (it >= 0) it else -it - 2 }.coerceIn(road.profile.distanceM.indices)
        val length = max(road.profile.distanceM[i], 1)
        val speed = length / max(road.profile.seconds[i], 1).toDouble()
        val to = min(along + speed * stepS, road.stopM[next])
        val p = road.profile
        val wh = (to - along) / length * (p.airWh[i] + p.rollWh[i] + p.hillWh[i] + p.heatWh[i])
        percent = (percent - (if (wh > 0) wh * kind.use else wh) / p.batteryWh * 100).coerceIn(0.0, 100.0)
        along = to
        if (along > kind.dongleUntil * road.at.last()) dongle = false
        if (along >= road.stopM[next]) {
            val stop = road.plan.stops[next]
            if (stop.chargeMinutes > 0 && (stop.departurePercent ?: 0.0) > percent) chargeUntil = stop.departurePercent else next++
        }
        // Only a ferry needs nothing, and there the car is off.
        return sample(speed * 3.6, battery = p.airWh[i] + p.rollWh[i] > 0)
    }

    private fun here(): LatLon {
        val i = road.at.binarySearch(along).let { if (it >= 0) it else -it - 2 }.coerceIn(road.profile.distanceM.indices)
        return road.position(road.lineAt[i] + (along - road.at[i]) / max(road.profile.distanceM[i], 1) * road.profile.lineM[i])
    }

    private fun sample(speed: Double, battery: Boolean): LiveSample {
        val here = here()
        // As late as the tracker expects it from a real car. A car that stops shows the right value before it goes silent.
        val last = !battery && shown.isNotEmpty()
        if (!battery) shown.clear() else shown += utc to percent
        while (shown.size > 1 && shown[1].first <= utc - LATE_S) shown.removeFirst()
        val percent = shown.firstOrNull()?.second ?: percent
        return LiveSample(utc, if ((battery || last) && dongle) (percent * 10).roundToInt() / 10.0 else null, speed = speed, lat = here.lat, lon = here.lon, source = "demo")
    }
}
