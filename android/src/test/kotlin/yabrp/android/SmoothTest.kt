package yabrp.android

import org.junit.Assert.assertTrue
import org.junit.Test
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

    class Result(val pauseMs: Double, val jumpM: Double, val jumpPx: Double, val turnDeg: Double, val worstM: Double, val p95M: Double, val back: Int, val fps: Double, val standing: Int)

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
            }
        }
        off.sort()
        return Result(pause, jumpM, jumpPx, turn, off.last(), off[(off.size * 0.95).toInt()], back, frames / (movingMs / 1000), standing)
    }

    private val speeds = listOf(30.0, 50.0, 90.0, 120.0)
    private val rhythms = listOf("1 s", "2 s", "5 s", "1 to 5 s", "late", "one missing")

    private fun table(name: String, arrow: () -> Arrow): Map<Pair<Double, String>, Result> {
        val all = LinkedHashMap<Pair<Double, String>, Result>()
        val text = StringBuilder("| $name | Largest pause, ms | Largest jump, m | px | Turn in a frame, ° | Off the true place, worst m | 95% m | Backwards | Frames a second | Frames while standing |\n|---|---|---|---|---|---|---|---|---|---|\n")
        for (kmh in speeds) for (kind in rhythms) {
            val r = drive(arrow(), kmh, kind)
            all[kmh to kind] = r
            text.append("| ${kmh.toInt()} km/h, $kind | ${r.pauseMs.toInt()} | ${"%.1f".format(r.jumpM)} | ${"%.0f".format(r.jumpPx)} | ${"%.1f".format(r.turnDeg)} | ${"%.0f".format(r.worstM)} | ${"%.1f".format(r.p95M)} | ${r.back} | ${"%.0f".format(r.fps)} | ${r.standing} |\n")
        }
        File("build").mkdirs()
        File("build/smooth-$name.md").writeText(text.toString())
        println(text)
        return all
    }

    @Test
    fun `the arrow before stood still between positions`() {
        val before = table("before", ::Before)
        // What the owner saw on the road: with a position each 5 s the arrow stands for 4 of them.
        assertTrue(before.getValue(50.0 to "5 s").pauseMs > 3_500)
    }

    private companion object {
        const val M_PER_DEG = 6_371_000 * PI / 180
        const val GROUND = 40_075_017.0
    }
}
