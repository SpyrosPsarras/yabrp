package yabrp.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import yabrp.android.drive.Fix
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.eastM
import yabrp.shared.geo.northM
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The arrow of the car on the map, frame by frame on a 60 Hz screen, while made-up positions come in the rhythms of a real phone: a made-up
 * road with a motorway, curves, an exit, a roundabout, a stop and a corner, at 30, 50, 90 and 120 km/h, with GPS noise.
 */
class SmoothTest {
    /** A phone of 1080 × 2400 pixels at 420 dpi. */
    private val density = 2.625f
    private val vsyncMs = 1000 / 60.0
    private val origin = LatLon(60.0, 11.0)

    /** What draws the arrow: it hears of each position and gives a place at each refresh of the screen, or null when it draws no frame. */
    interface Arrow {
        fun fix(nowMs: Long, place: LatLon, speedMps: Double, headingDeg: Double?, ageMs: Long)
        fun frame(nowMs: Long): Pair<LatLon, Double>?
    }

    /** The arrow before: a glide from where it was to the newest position, as long as the last step took and at most a second, then it stands. */
    class Before : Arrow {
        private var car: LatLon? = null
        private var drawn: LatLon? = null
        private var heading = 0.0
        private var drawnHeading = 0.0
        private var movedAt = 0L
        private var glide: DoubleArray? = null
        private var from = LatLon(0.0, 0.0)
        private var to = LatLon(0.0, 0.0)
        private var frameAt = 0L

        override fun fix(nowMs: Long, place: LatLon, speedMps: Double, headingDeg: Double?, ageMs: Long) {
            val before = car
            car = place
            glide = null
            val start = drawn
            if (start == null || before == null) {
                drawn = place
                return
            }
            val (east, north) = eastM(before, place) to northM(before, place)
            if (hypot(east, north) > 3) heading = Math.toDegrees(atan2(east, north))
            val time = (nowMs - movedAt).coerceIn(100, 1_000)
            movedAt = nowMs
            from = start
            to = place
            frameAt = 0
            glide = doubleArrayOf(nowMs.toDouble(), time.toDouble(), drawnHeading, (heading - drawnHeading + 540).mod(360.0) - 180)
        }

        override fun frame(nowMs: Long): Pair<LatLon, Double>? {
            val (startMs, time, start, turn) = glide ?: return null
            val part = ((nowMs - startMs) / time).coerceIn(0.0, 1.0)
            if (part < 1 && nowMs - frameAt < 30) return null
            frameAt = nowMs
            if (part >= 1) glide = null
            drawn = LatLon(from.lat + (to.lat - from.lat) * part, from.lon + (to.lon - from.lon) * part)
            drawnHeading = (start + turn * min(1.0, part * 1.5)).mod(360.0)
            return drawn!! to drawnHeading
        }
    }

    /** The arrow now, with the frames of the map: at most one in 30 ms, only when the picture moves by a pixel, none when nothing moves. */
    inner class After(road: List<LatLon>) : Arrow {
        private val glide = Glide().apply { road(road.map { it.lat to it.lon }) }
        private var running = false
        private var drawn: Pair<Double, Double>? = null
        private var drawnHeading = 0.0
        private var frameAt = -1_000L
        private var zoom = 15.5

        override fun fix(nowMs: Long, place: LatLon, speedMps: Double, headingDeg: Double?, ageMs: Long) {
            glide.fix(nowMs, Fix(place.lat, place.lon, speedMps, headingDeg, ageMs))
            zoom = followZoom(speedMps * 3.6 to null)
            running = running || !glide.still
        }

        override fun frame(nowMs: Long): Pair<LatLon, Double>? {
            if (!running) return null
            val at = glide.at(nowMs) ?: return null
            val place = at.lat to at.lon
            val turned = (glide.heading - drawnHeading + 540).mod(360.0) - 180
            running = !glide.still
            if (drawn != null && !drawsFrame(nowMs - frameAt, shiftPx(drawn!!, place, zoom, turned, 0.0, density, 1_315.0), !running)) return null
            drawn = place
            drawnHeading = glide.heading
            frameAt = nowMs
            return at to glide.heading
        }
    }

    /** The road in metres east and north, a point every few metres in curves, as a road server sends it. */
    private class Road(val points: List<Pair<Double, Double>>) {
        val at = points.zipWithNext { a, b -> hypot(b.first - a.first, b.second - a.second) }.runningFold(0.0, Double::plus)
        val length get() = at.last()

        fun place(s: Double): Pair<Double, Double> {
            val i = (1 until points.size).firstOrNull { at[it] >= s } ?: return points.last()
            val part = ((s - at[i - 1]) / (at[i] - at[i - 1]).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
            return points[i - 1].first + (points[i].first - points[i - 1].first) * part to points[i - 1].second + (points[i].second - points[i - 1].second) * part
        }

        fun heading(s: Double): Double {
            val (a, b) = place(max(0.0, s - 2)) to place(min(length, s + 2))
            return Math.toDegrees(atan2(b.first - a.first, b.second - a.second)).mod(360.0)
        }

        /** The radius of the curve at [s], large on a straight road. */
        fun radius(s: Double): Double {
            val turn = abs((heading(s + 10) - heading(s - 10) + 540).mod(360.0) - 180)
            return if (turn < 0.5) 1e6 else 20 / Math.toRadians(turn)
        }
    }

    private class Builder {
        val points = mutableListOf(0.0 to 0.0)
        var heading = 0.0

        fun straight(metres: Double) {
            val (x, y) = points.last()
            points += x + metres * sin(Math.toRadians(heading)) to y + metres * cos(Math.toRadians(heading))
        }

        /** Positive to the right. */
        fun curve(radius: Double, degrees: Double) {
            val steps = max(2, (abs(Math.toRadians(degrees)) * radius / 5).toInt())
            repeat(steps) {
                heading += degrees / steps / 2
                straight(abs(Math.toRadians(degrees)) * radius / steps)
                heading += degrees / steps / 2
            }
        }

        fun corner(degrees: Double) {
            heading += degrees
        }
    }

    /** Motorway, a long curve, an exit, a roundabout, a street with a stop, and a corner at a crossing. */
    private val road = Builder().run {
        straight(1_500.0)
        curve(600.0, 40.0)
        straight(400.0)
        curve(80.0, 90.0)
        straight(200.0)
        // Into the roundabout to the right, round it to the left, and out to the right.
        curve(20.0, 40.0)
        curve(16.0, -260.0)
        curve(20.0, 40.0)
        straight(600.0)
        corner(-90.0)
        straight(300.0)
        Road(points)
    }

    /** Where the car stops for a while, in metres on the road. */
    private val stopAt = road.length - 500.0
    private val standS = 15.0

    private fun place(xy: Pair<Double, Double>) = LatLon(origin.lat + xy.second / M_PER_DEG, origin.lon + xy.first / (M_PER_DEG * cos(Math.toRadians(origin.lat))))

    /** The true car: [kmh] where the road allows it, 2.5 m/s² across in curves, 1.5 m/s² faster and 2.5 m/s² slower. Each 10 ms its metres and speed. */
    private fun truth(kmh: Double): List<Pair<Double, Double>> {
        val step = 1.0
        val n = (road.length / step).toInt() + 1
        val limit = DoubleArray(n) { i -> min(kmh / 3.6, sqrt(2.5 * road.radius(i * step))) }
        limit[(stopAt / step).toInt()] = 0.0
        limit[n - 1] = 0.0
        for (i in 1 until n) limit[i] = min(limit[i], sqrt(limit[i - 1].pow(2) + 2 * 1.5 * step))
        for (i in n - 2 downTo 0) limit[i] = min(limit[i], sqrt(limit[i + 1].pow(2) + 2 * 2.5 * step))
        val out = ArrayList<Pair<Double, Double>>()
        var s = 0.0
        var stood = 0.0
        val dt = 0.01
        while (s < road.length - 1) {
            val v = limit[min(n - 1, (s / step).toInt())].let { if (it < 0.3 && stood < standS) 0.0 else max(it, 0.3) }
            if (v == 0.0) stood += dt
            out += s to v
            s += v * dt
        }
        return out
    }

    /** Times of the positions in ms, and how late each one comes. */
    private fun rhythm(kind: String, endMs: Long, random: Random): List<Pair<Long, Long>> {
        val times = ArrayList<Pair<Long, Long>>()
        var t = 0L
        var i = 0
        times += 0L to 0L
        while (t < endMs) {
            when (kind) {
                "1 s", "late" -> t += 1_000
                "2 s" -> t += 2_000
                "5 s" -> t += 5_000
                "1 to 5 s" -> t += 1_000 + random.nextInt(4_001)
                "one missing" -> t += if (i % 7 == 6) 2_000 else 1_000
            }
            i++
            times += t to if (kind == "late") 500L + random.nextInt(1_001) else 0L
        }
        return times
    }

    class Result(val pauseMs: Double, val jumpM: Double, val jumpPx: Double, val turnDeg: Double, val worstM: Double, val p95M: Double, val back: Int, val fps: Double, val standing: Int, val lineM: Double)

    private fun gauss(random: Random, sigma: Double) = random.nextGaussian() * sigma

    /** Drives the road once with [arrow]. */
    fun drive(arrow: Arrow, kmh: Double, kind: String, noiseM: Double = 3.0, seed: Long = 1): Result {
        val random = Random(seed)
        val car = truth(kmh)
        val endMs = car.size * 10L
        val fixes = rhythm(kind, endMs, random).filter { it.first + it.second < endMs }.sortedBy { it.first + it.second }
        var next = 0
        var drawn: Pair<LatLon, Double>? = null
        var lastMove = 0.0
        var movingSince = Double.MAX_VALUE
        var pause = 0.0
        var jumpM = 0.0
        var jumpPx = 0.0
        var turn = 0.0
        val off = ArrayList<Double>()
        var back = 0
        var frames = 0
        var movingMs = 0.0
        var standing = 0
        val standStart = car.indexOfFirst { it.second == 0.0 } * 10.0
        // The line of the road as the map draws it: a new scene from the place that the trip knows, which gets a position each 5 s,
        // each 500 m, at the turn and with a new plan half way. Between two scenes it is cut at the arrow, at most each 80 ms.
        val whole = line.map { it.lat to it.lon }
        var trip: LatLon? = null
        var tripAt = -10_000L
        var sceneKey: Any? = null
        var near = emptyList<Pair<Double, Double>>()
        var lineStart: LatLon? = null
        var nearAt = 0L
        var nearFrom: LatLon? = null
        var lineGap = 0.0
        var t = 0.0
        while (t < endMs - 20) {
            t += vsyncMs
            val now = t.toLong()
            while (next < fixes.size && fixes[next].first + fixes[next].second <= now) {
                val (at, late) = fixes[next++]
                val (s, v) = car[(at / 10).toInt().coerceIn(0, car.lastIndex)]
                val (x, y) = road.place(s)
                val noisy = place(x + gauss(random, noiseM) to y + gauss(random, noiseM))
                arrow.fix(now, noisy, max(0.0, v + gauss(random, 0.3)), if (v > 1) (road.heading(s) + gauss(random, 3.0)).mod(360.0) else null, late)
                if (now - tripAt >= 4_500) {
                    trip = noisy
                    tripAt = now
                    val key = listOf((s / 500).toInt(), s > road.length - 900, now > endMs / 2)
                    if (key != sceneKey) {
                        sceneKey = key
                        near = (whole.from(noisy) ?: whole).splitAt(3_000.0).first
                        // As LibreMap.fill: the new line is cut at the arrow at once.
                        val at = drawn?.first ?: noisy
                        lineStart = near.under(at, noisy).first().let { LatLon(it.first, it.second) }
                        near = near.from(at, anywhere = false) ?: near
                        nearAt = now
                    }
                }
            }
            val (s, v) = car[(now / 10).toInt().coerceIn(0, car.lastIndex)]
            val real = place(road.place(s))
            val zoom = followZoom(v * 3.6 to null)
            val metresPerPx = cos(Math.toRadians(origin.lat)) * GROUND / (512 * 2.0.pow(zoom)) / density
            val shown = arrow.frame(now)
            if (shown != null) {
                if (drawn != null) {
                    val (a, b) = drawn.first to shown.first
                    val moved = distanceM(a, b)
                    if (moved > 0.01) {
                        if (lastMove == 0.0) movingSince = Double.MAX_VALUE
                        lastMove = t
                        val heading = Math.toRadians(drawn.second)
                        if (eastM(a, b) * sin(heading) + northM(a, b) * cos(heading) < -0.05) {
                            back++
                        }
                    }
                    if (t > 3_000) {
                        jumpM = max(jumpM, moved)
                        jumpPx = max(jumpPx, moved / metresPerPx)
                        turn = max(turn, abs((shown.second - drawn.second + 540).mod(360.0) - 180))
                    }
                }
                drawn = shown
                if (near.size > 1 && nearAgain(now - nearAt, nearFrom, shown.first)) {
                    nearAt = now
                    nearFrom = shown.first
                    lineStart = near.under(shown.first, trip ?: shown.first).first().let { LatLon(it.first, it.second) }
                    near = near.from(shown.first, anywhere = false) ?: near
                }
                if (v > 0.5) frames++
                if (t > standStart + standS * 1000 - 5_000 && t < standStart + standS * 1000 && v == 0.0) {
                    standing++
                }
            }
            if (v > 3) movingSince = min(movingSince, t) else movingSince = Double.MAX_VALUE
            if (v > 0.5) movingMs += vsyncMs
            // While the car has moved for 6 s: a start after a stop can show only with the next position.
            if (lastMove > 0 && t - movingSince > 6_000) {
                pause = max(pause, t - lastMove)
                drawn?.let { off += distanceM(it.first, real) }
                drawn?.let { a -> lineStart?.let { lineGap = max(lineGap, distanceM(a.first, it)) } }
            }
        }
        off.sort()
        return Result(pause, jumpM, jumpPx, turn, off.last(), off[(off.size * 0.95).toInt()], back, frames / (movingMs / 1000), standing, lineGap)
    }

    private val speeds = listOf(30.0, 50.0, 90.0, 120.0)
    private val rhythms = listOf("1 s", "2 s", "5 s", "1 to 5 s", "late", "one missing")

    private fun table(name: String, arrow: () -> Arrow): Map<Pair<Double, String>, Result> {
        val all = LinkedHashMap<Pair<Double, String>, Result>()
        val text = StringBuilder("| $name | Largest pause, ms | Largest jump, m | px | Turn in a frame, ° | Off the true place, worst m | 95% m | Backwards | Frames a second | Frames while standing | Line from the arrow, worst m |\n|---|---|---|---|---|---|---|---|---|---|---|\n")
        for (kmh in speeds) for (kind in rhythms) {
            val r = drive(arrow(), kmh, kind)
            all[kmh to kind] = r
            text.append("| ${kmh.toInt()} km/h, $kind | ${r.pauseMs.toInt()} | ${"%.1f".format(r.jumpM)} | ${"%.0f".format(r.jumpPx)} | ${"%.1f".format(r.turnDeg)} | ${"%.0f".format(r.worstM)} | ${"%.1f".format(r.p95M)} | ${r.back} | ${"%.0f".format(r.fps)} | ${r.standing} | ${"%.1f".format(r.lineM)} |\n")
        }
        File("build").mkdirs()
        File("build/smooth-$name.md").writeText(text.toString())
        println(text)
        return all
    }

    private val line get() = road.points.map(::place)

    @Test
    fun `the arrow moves at every frame, near the true place, and never backwards`() {
        val before = table("before", ::Before)
        // What the owner saw on the road: with a position each 5 s the arrow stands for 4 of them.
        check(before.getValue(50.0 to "5 s").pauseMs > 3_500)
        val after = table("after") { After(line) }
        for ((case, r) in after) {
            val name = "${case.first.toInt()} km/h, ${case.second}"
            // With 5 s between positions it waits at a turn or a roundabout exit until it knows which way the car went.
            assertTrue("$name: a pause of ${r.pauseMs} ms", r.pauseMs <= if (case.second == "5 s" || case.second == "1 to 5 s") 2_500 else 500)
            assertEquals("$name: backwards", 0, r.back)
            // At most the last frame of its way to the place where the car stopped.
            assertTrue("$name: ${r.standing} frames while it stands", r.standing <= 1)
            assertTrue("$name: ${r.jumpPx} px in one frame", r.jumpPx <= 12)
            assertTrue("$name: ${r.fps} frames a second", r.fps in 20.0..31.0)
            // Under the arrow, which is 44 dp wide.
            assertTrue("$name: the line begins ${r.lineM} m from the arrow", r.lineM <= 3)
            val old = before.getValue(case)
            assertTrue("$name: ${r.p95M} m off, before ${old.p95M}", r.p95M < old.p95M)
        }
    }

    /** The arrow on a straight road, positions each [everyS] s at 50 km/h, none from [silentS]. Each frame: metres north, metres east, and whether it is a frame. */
    private fun straight(plan: Road, everyS: Int, silentS: IntRange = IntRange.EMPTY, seconds: Int = 60): List<Triple<Double, Double, Boolean>> {
        val glide = After(plan.points.map(::place))
        val out = ArrayList<Triple<Double, Double, Boolean>>()
        var t = 0.0
        var last = 0.0 to 0.0
        while (t < seconds * 1000) {
            val now = t.toLong()
            if (now % (everyS * 1000) < vsyncMs && (now / 1000).toInt() !in silentS) glide.fix(now, place(0.0 to 50 / 3.6 * now / 1000), 50 / 3.6, 0.0, 0)
            val shown = glide.frame(now)
            if (shown != null) last = eastM(origin, shown.first) to northM(origin, shown.first)
            out += Triple(last.second, last.first, shown != null)
            t += vsyncMs
        }
        return out
    }

    @Test
    fun `a direction of GPS that is always north, or far off, does not turn the arrow`() {
        val plan = Builder().run { corner(90.0); straight(3_000.0); Road(points) }
        // The emulator says north. Its fused provider mixes that with the way, and says 300 to 345 on a road to the west.
        for (told in listOf({ _: Int -> 0.0 }, { second: Int -> 0.0 + (second * 37) % 60 })) {
            val glide = Glide().apply { road(plan.points.map { place(it).let { p -> p.lat to p.lon } }) }
            for (second in 0..20) {
                glide.fix(second * 1_000L, place(50 / 3.6 * second to 0.0).let { Fix(it.lat, it.lon, 50 / 3.6, told(second)) })
                for (frame in 1..30) glide.at(second * 1_000L + frame * 33L)
            }
            assertEquals(90.0, glide.heading, 5.0)
            assertEquals(50 / 3.6 * 21, eastM(origin, glide.at(21_000)!!), 10.0)
        }
    }

    @Test
    fun `not into a turn that the car does not take`() {
        // The plan turns right at a crossing after 300 m, and the car goes straight on.
        val plan = Builder().run { straight(300.0); corner(90.0); straight(300.0); Road(points) }
        for (every in listOf(1, 2, 5)) {
            val frames = straight(plan, every)
            val into = frames.maxOf { it.second }
            assertTrue("$every s: ${"%.1f".format(into)} m into the turn", into < 1.0)
            assertTrue("$every s: backwards", frames.zipWithNext().none { (a, b) -> b.first < a.first - 0.05 })
            assertTrue("$every s: on along the straight road", frames.last().first > 700)
        }
    }

    @Test
    fun `through a tunnel it goes on along the road for a while, then stands until the next position`() {
        val plan = Builder().run { straight(3_000.0); Road(points) }
        val frames = straight(plan, 1, 20 until 50)
        fun at(seconds: Double) = frames[(seconds * 60).toInt()].first
        val truth = { seconds: Double -> 50 / 3.6 * seconds }
        assertEquals("on at its speed in the tunnel", truth(30.0), at(30.0), 15.0)
        assertEquals("it stands after 15 s", at(40.0), at(48.0), 0.01)
        assertTrue("and draws nothing then", frames.subList(38 * 60, 48 * 60).none { it.third })
        assertTrue("never backwards", frames.zipWithNext().none { (a, b) -> b.first < a.first - 0.05 })
        assertEquals("with the car again after it", truth(55.0), at(55.0), 10.0)
    }

    @Test
    fun `the zoom rests while the speed is steady, and changes in steps`() {
        var band = speedBand(78.0)
        val steady = (0 until 600).map { band = speedBand(78 + 6 * sin(it / 7.0), band); followZoom(78.0 to null, band) }
        assertEquals("78 km/h, give or take 6", 1, steady.toSet().size)
        val faster = (50..110).map { band = speedBand(it.toDouble(), band); followZoom(it.toDouble() to null, band) }
        assertEquals("50 to 110 km/h", 2, faster.zipWithNext().count { (a, b) -> a != b })
        assertTrue("closer at a turn", followZoom(110.0 to 200.0) > followZoom(110.0 to null))
    }

    private companion object {
        const val M_PER_DEG = 6_371_000 * PI / 180
        const val GROUND = 40_075_017.0
    }
}
