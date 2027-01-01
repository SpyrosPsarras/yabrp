package yabrp.android

import yabrp.android.drive.Fix
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.eastM
import yabrp.shared.geo.northM
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tanh

/**
 * The arrow of the car between two positions. GPS gives one each 1 to 5 seconds, and the arrow moves at every frame: along the road with
 * the last speed while the car is on it, else straight on. A new position corrects it softly within about a second, and never backwards.
 */
internal class Glide {
    private var road = emptyList<LatLon>()
    private var roadAt = DoubleArray(1)

    private class Seen(val atMs: Long, val place: LatLon, val speed: Double, val brake: Double, val heading: Double?, val along: Double?, val corner: Double)

    private var seen: Seen? = null

    private var wayFrom: Pair<LatLon, Long>? = null
    private var way: Double? = null

    /** Times in a row that the direction of GPS was far from the way the car went. */
    private var wrong = 0

    /** Seconds between two positions, about. */
    private var every = 1.0
    private var shown: LatLon? = null
    private var shownAt = 0L

    /** Where the arrow points, in degrees from north. */
    var heading = 0.0
        private set

    /** The newest position says that the car stands. */
    val stands get() = seen?.speed == 0.0

    /** Where the car stopped, as GPS said it. Null while it moves. */
    private var stoppedAt: LatLon? = null

    /** Nothing moves: no frame is needed until the next position. */
    var still = true
        private set

    /** The road ahead of the car. The arrow follows it, but not past a turn that the car has not taken yet. */
    fun road(points: List<Pair<Double, Double>>) {
        road = points.map { LatLon(it.first, it.second) }
        roadAt = road.zipWithNext(::distanceM).runningFold(0.0, Double::plus).toDoubleArray()
        seen = seen?.let { at(it.atMs, it.place, it.speed, it.brake, it.heading) }
    }

    /** A new position that came at [nowMs]. */
    fun fix(nowMs: Long, fix: Fix) {
        val place = LatLon(fix.lat, fix.lon)
        val atMs = nowMs - fix.ageMs.coerceIn(0, 5_000)
        val before = seen
        val seconds = before?.let { (atMs - it.atMs) / 1000.0 }
        val metres = before?.let { distanceM(it.place, place) } ?: 0.0
        val speed = fix.speedMps ?: seconds?.takeIf { it in 0.3..10.0 }?.let { metres / it } ?: 0.0
        // Only braking counts. A guess that the car goes on faster would run ahead of it.
        val brake = if (fix.speedMps != null && before != null && seconds != null && seconds in 0.3..6.0) ((speed - before.speed) / seconds).coerceIn(-5.0, 0.0).takeIf { it < -0.3 } ?: 0.0 else 0.0
        val here = shown
        // A car that stands beside the road, at a charger for one, far from the arrow on the road: once the arrow has come to rest, a new
        // position near where the car stopped changes nothing. Else the arrow would creep by a fraction of a pixel with each one.
        val stopped = stoppedAt?.takeIf { speed < STANDS_MPS && distanceM(it, place) < WANDER_M }
        stoppedAt = if (speed < STANDS_MPS) stopped ?: place else null
        if (stopped != null && still && here != null && before != null) return
        // A car that stands: GPS wanders around it by some metres, and the arrow stays as it is.
        val stands = speed < STANDS_MPS && here != null && distanceM(here, place) < WANDER_M
        // Nothing moves that slowly, and GPS hardly knows the direction then.
        val pace = if (speed < STANDS_MPS) 0.0 else speed
        // The way the car went over the last 15 m or more, a few seconds back at most.
        val from = wayFrom
        if (from == null || atMs - from.second > 10_000) {
            wayFrom = place to atMs
            way = null
        } else if (pace > 0 && distanceM(from.first, place) > 15) {
            val went = bearing(from.first, place)
            way = went
            wayFrom = place to atMs
            // In a turn the two differ for a moment. Always, and GPS says a wrong direction: the emulator, for one, always says north.
            fix.headingDeg?.let { wrong = if (abs((it - went + 540).mod(360.0) - 180) > 45) wrong + 1 else 0 }
        }
        val way = way
        val told = fix.headingDeg?.takeIf { speed > 1.5 && wrong < 3 }
        val heading = if (stands || pace == 0.0) this.heading else told ?: way ?: before?.heading
        if (seconds != null && seconds in 0.2..10.0) every = (every * 0.7 + seconds * 0.3).coerceIn(1.0, 5.0)
        // Which way along the road: the direction, or else what GPS says, or the way the car went. In a sharp turn they differ.
        val raw = at(atMs, place, pace, brake, heading, listOfNotNull(fix.headingDeg?.takeIf { speed > 1.5 }, way))
        // A position is off by some metres. Soon after the one before, the guess from that one counts too. On the road or beside it, as the new one says.
        val recent = before?.takeIf { seconds != null && seconds in 0.0..6.0 }
        val trust = seconds?.let { 1 - exp(-it / TRUST_S) } ?: 1.0
        val guess = recent?.let { travelled(it, atMs) }
        seen = when {
            stands -> at(atMs, here!!, 0.0, 0.0, heading)
            recent == null -> raw
            raw.along != null -> if (guess == null) raw else (guess + (raw.along - guess) * trust).let { Seen(atMs, point(it), pace, brake, heading, it, corner(it)) }
            else -> target(recent, atMs).first.let { Seen(atMs, it.moved(eastM(it, place) * trust, northM(it, place) * trust), pace, brake, heading, null, 0.0) }
        }
        if (shown == null) {
            shown = target(seen!!, nowMs).first
            shownAt = nowMs
            this.heading = heading ?: this.heading
        }
        // A car that stands and an arrow that is there already: no frame.
        still = stands && target(seen!!, nowMs).let { (goal, toward) -> distanceM(goal, here!!) < 0.05 && abs(((toward ?: this.heading) - this.heading + 540).mod(360.0) - 180) < 0.5 }
    }

    /** The arrow jumps to the newest place, as when the camera starts to follow. */
    fun snap(nowMs: Long) {
        val seen = seen ?: return
        val (place, heading) = target(seen, nowMs)
        shown = place
        shownAt = nowMs
        this.heading = heading ?: this.heading
    }

    fun clear() {
        stoppedAt = null
        wayFrom = null
        way = null
        wrong = 0
        seen = null
        shown = null
        still = true
    }

    /** The place of the arrow at [nowMs], one frame further. Null before the first position. */
    fun at(nowMs: Long): LatLon? {
        val seen = seen ?: return null
        val from = shown ?: return null
        // After a pause it goes on as after one frame, so a correction is soft also then.
        val seconds = ((nowMs - shownAt) / 1000.0).coerceIn(0.0, FRAME_S)
        val (goal, toward) = target(seen, nowMs)
        val (before, _) = target(seen, nowMs - (seconds * 1000).toLong())
        val (errorEast, errorNorth) = eastM(from, before) to northM(from, before)
        if (hypot(errorEast, errorNorth) > SNAP_M) {
            snap(nowMs)
            return shown
        }
        // A large correction takes a bit longer than a second, so that the map does not fly.
        val k = hypot(errorEast, errorNorth).coerceAtLeast(1e-9).let { error -> min(1 - exp(-seconds / CORRECT_S), max(CATCH_UP_MPS, error / CATCH_UP_S) * seconds / error) }
        var east = eastM(before, goal) + errorEast * k
        var north = northM(before, goal) + errorNorth * k
        val way = Math.toRadians(toward ?: heading)
        val (wayEast, wayNorth) = sin(way) to cos(way)
        val ahead = east * wayEast + north * wayNorth
        // Ahead of the car it goes slower until the car is there, and never back, unless it is far ahead: then the last position was much later than this one.
        val least = SLOWER * (eastM(before, goal) * wayEast + northM(before, goal) * wayNorth).coerceAtLeast(0.0)
        val near = errorEast * wayEast + errorNorth * wayNorth > -BACK_M
        if (ahead < least && near) {
            east += (least - ahead) * wayEast
            north += (least - ahead) * wayNorth
        }
        // Nor against the arrow while it still turns to the new way.
        val (arrowEast, arrowNorth) = sin(Math.toRadians(heading)) to cos(Math.toRadians(heading))
        val forward = east * arrowEast + north * arrowNorth
        if (forward < 0 && near) {
            east -= forward * arrowEast
            north -= forward * arrowNorth
        }
        val moved = hypot(east, north)
        shown = from.moved(east, north)
        shownAt = nowMs
        val turn = toward?.let { (it - heading + 540).mod(360.0) - 180 } ?: 0.0
        heading = (heading + turn * (1 - exp(-seconds / TURN_S))).mod(360.0)
        // Also when it waits ahead of a car that stands.
        still = seconds > 0 && moved < 0.002 && abs(turn) < 0.05 && distanceM(before, goal) < 0.001
        return shown
    }

    private fun at(atMs: Long, place: LatLon, speed: Double, brake: Double, heading: Double?, others: List<Double> = emptyList()): Seen {
        val along = along(place, heading) ?: others.firstNotNullOfOrNull { along(place, it) }
        return Seen(atMs, place, speed, brake, heading, along, along?.let(::corner) ?: 0.0)
    }

    /** Metres on the road from its start, where the car is on it, or null when it is beside the road or drives the other way. */
    private fun along(place: LatLon, heading: Double?): Double? {
        var best: Pair<Double, Double>? = null
        for (i in 0 until road.lastIndex) {
            val (a, b) = road[i] to road[i + 1]
            val (east, north) = eastM(a, b) to northM(a, b)
            val length = roadAt[i + 1] - roadAt[i]
            if (length < 0.01) continue
            if (heading != null && abs((Math.toDegrees(atan2(east, north)) - heading + 540).mod(360.0) - 180) > 60) continue
            val part = (eastM(a, place) * east + northM(a, place) * north) / (length * length)
            // Past the end of a piece the car has gone straight on at a corner, and is not on the road.
            if (part < -PAST_M / length || part > 1 + PAST_M / length) continue
            val beside = distanceM(a.moved(east * part.coerceIn(0.0, 1.0), north * part.coerceIn(0.0, 1.0)), place)
            if (beside < ON_ROAD_M && (best == null || beside < best.second)) best = roadAt[i] + part.coerceIn(0.0, 1.0) * length to beside
        }
        return best?.first
    }

    /** The first sharp turn ahead of [along], where the car may still go straight on. A curve or a roundabout is no such turn. */
    private fun corner(along: Double): Double {
        var i = after(along).takeIf { it in 1..roadAt.lastIndex } ?: return roadAt.last()
        // Further than a car drives without a position does not count.
        while (i < road.lastIndex && roadAt[i] < along + LOOK_M) {
            if (abs((direction(roadAt[i] + SHARP_M) - direction(roadAt[i] - 0.01) + 540).mod(360.0) - 180) > CORNER_DEG) return roadAt[i]
            i++
        }
        return min(roadAt.last(), along + LOOK_M)
    }

    private fun index(along: Double) = (after(along).takeIf { it <= roadAt.lastIndex } ?: 0).minus(1).let { if (it < 0) road.lastIndex - 1 else it }.coerceIn(0, max(0, road.lastIndex - 1))

    /** The first point further along than [along], or the size when there is none: a search in halves, because it runs at each frame. */
    private fun after(along: Double): Int {
        var (low, high) = 0 to roadAt.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (roadAt[middle] > along) high = middle else low = middle + 1
        }
        return low
    }

    private fun direction(along: Double) = index(along).let { bearing(road[it], road[it + 1]) }

    private fun point(along: Double): LatLon {
        val i = index(along)
        val part = ((along - roadAt[i]) / (roadAt[i + 1] - roadAt[i]).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
        return LatLon(road[i].lat + (road[i + 1].lat - road[i].lat) * part, road[i].lon + (road[i + 1].lon - road[i].lon) * part)
    }

    /** How far the car is likely to have gone at [nowMs] since [seen]. */
    private fun metres(seen: Seen, nowMs: Long): Double {
        val seconds = ((nowMs - seen.atMs) / 1000.0).coerceIn(-2.0, if (seen.along != null) ROAD_S else STRAIGHT_S)
        val stops = if (seen.brake < 0) seen.speed / -seen.brake else Double.MAX_VALUE
        return if (seconds <= 0) seen.speed * seconds else min(seconds, stops).let { seen.speed * it + seen.brake * it * it / 2 }
    }

    /** Where on the road the car is likely to be at [nowMs], null beside the road. It slows down before a corner and stops there, because the car may go straight on. */
    private fun travelled(seen: Seen, nowMs: Long): Double? {
        val along = seen.along ?: return null
        val metres = metres(seen, nowMs)
        val room = seen.corner - along
        return (along + if (metres > 0 && room > 0) room * tanh(metres / max(room, 2 * seen.speed * every)) else min(metres, 0.0)).coerceAtLeast(0.0)
    }

    /** Where the car is likely to be at [nowMs], and its direction. */
    private fun target(seen: Seen, nowMs: Long): Pair<LatLon, Double?> {
        val at = travelled(seen, nowMs)
        if (at == null || road.size < 2) return metres(seen, nowMs).let { metres -> (seen.heading?.let { seen.place.moved(metres * sin(Math.toRadians(it)), metres * cos(Math.toRadians(it))) } ?: seen.place) to seen.heading }
        // A bit ahead on the road, so the arrow turns with the curve and not after it.
        val ahead = min(at + (seen.speed * 0.5).coerceIn(5.0, 25.0), seen.corner)
        return point(at) to if (ahead - at < 2) direction(at - 0.01) else bearing(point(at), point(ahead))
    }

    private companion object {
        /** Along the road it goes on this long without a position, as in a tunnel. Beside it only a moment. */
        const val ROAD_S = 15.0
        const val STRAIGHT_S = 3.0

        /** Slower than this, and nearer than that, the car stands. */
        const val STANDS_MPS = 1.0
        const val WANDER_M = 12.0

        /** A position nearer than this to the road is on it. */
        const val ON_ROAD_M = 25.0
        const val PAST_M = 5.0

        /** So much of a turn within so many metres is a turn that the car can still miss. A roundabout turns less. */
        const val CORNER_DEG = 60.0
        const val SHARP_M = 15.0

        /** A frame at 30 frames a second. */
        const val FRAME_S = 0.034

        /** Ahead of the car the arrow still goes at this part of its speed. */
        const val SLOWER = 0.3

        /** A guess from a position this old counts as much as a new position. */
        const val TRUST_S = 1.5
        const val LOOK_M = 700.0

        /** A correction is mostly done after three times this. */
        const val CORRECT_S = 0.35
        const val TURN_S = 0.3

        /** Further ahead than the car, the arrow goes back softly. */
        const val BACK_M = 50.0

        /** The arrow catches up at most this much faster than the car. */
        const val CATCH_UP_MPS = 30.0
        const val CATCH_UP_S = 1.5

        /** Further away it is a new place, and no drive. */
        const val SNAP_M = 1_000.0
        const val METRES_PER_DEGREE = 6_371_000 * PI / 180
    }

    private fun LatLon.moved(east: Double, north: Double) = LatLon(lat + north / METRES_PER_DEGREE, lon + east / (METRES_PER_DEGREE * cos(Math.toRadians(lat))))

    private fun bearing(a: LatLon, b: LatLon) = Math.toDegrees(atan2(eastM(a, b), northM(a, b))).mod(360.0)
}
