package yabrp.android.drive

import android.Manifest
import android.os.Looper
import android.os.SystemClock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import yabrp.android.CHARGER
import yabrp.android.Glide
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import yabrp.shared.geo.encodePolyline
import yabrp.shared.geo.nearest
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.PlanTotals
import yabrp.shared.plan.StopKind
import java.time.Duration
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * What the eye sees of a demo, frame by frame: a motorway, a curve, a roundabout, changes of the speed limit and a charge. At each pace the
 * arrow goes as fast as the plan says, times the pace. The clock of the test is the one of the app, and it is a bit slow, as a real phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = DriveApp::class)
class DemoClockTest {
    private val app = RuntimeEnvironment.getApplication() as DriveApp
    private val driving = app.driving

    /** Metres to the east and the north, a point every 10 m. */
    private val road: List<Pair<Double, Double>> = buildList {
        var (x, y, way) = Triple(0.0, 0.0, 0.0)
        fun go(metres: Int, turnDeg: Double = 0.0) = repeat(metres / 10) { way += turnDeg / (metres / 10) * PI / 180; x += 10 * sin(way); y += 10 * cos(way); add(x to y) }
        add(0.0 to 0.0)
        go(6_000)
        go(1_000, 90.0)
        go(1_000)
        // Into the roundabout, around it, and out.
        go(30, 60.0); go(120, -270.0); go(30, 60.0)
        go(3_820)
        go(8_000)
    }
    private val line = road.map { (x, y) -> LatLon(60 + y / 111_194.93, 10 + x / (111_194.93 * cos(60 * PI / 180))) }
    private val lineM = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)

    /** Pieces of 500 m with their speed: a motorway, a curve, 50 before the roundabout, 80 after it, and 100 after the charge. */
    private val speeds = List(12) { 110 } + List(2) { 90 } + List(3) { 50 } + List(7) { 80 } + List(16) { 100 }
    private val seconds = speeds.map { (500 / (it / 3.6)).roundToInt() }
    private val chargeS = 240.0
    private val plan: PlanResponse = run {
        val length = lineM.last()
        val piece = length / speeds.size
        val pieces = speeds.indices.map { ((it + 1) * piece).roundToInt() - (it * piece).roundToInt() }
        val chargerM = pieces.take(24).sum().toDouble()
        val there = place(chargerM)
        val end = line.last()
        fun stop(kind: StopKind, name: String, at: LatLon, metres: Double, minutes: Double, arrive: Double?, leave: Double?, charge: Double = 0.0) = PlanStop(kind, name, at.lat, at.lon, metres, minutes, arrive, leave, charge, charger = CHARGER.takeIf { charge > 0 })
        PlanResponse(
            "demo",
            Plan(
                PlanStatus.OK, polyline = encodePolyline(line), totals = PlanTotals(length, seconds.sum() / 60.0, chargeS / 60, seconds.sum() / 60.0 + chargeS / 60),
                stops = listOf(
                    stop(StopKind.ORIGIN, "Start", line.first(), 0.0, 0.0, null, START),
                    stop(StopKind.CHARGER, "Charger A", there, chargerM, seconds.take(24).sum() / 60.0, ARRIVE, LEAVE, chargeS / 60),
                    stop(StopKind.DESTINATION, "End", end, length - chargerM, seconds.drop(24).sum() / 60.0, END, null),
                ),
                battery = listOf(BatteryPoint(0.0, START), BatteryPoint(chargerM, ARRIVE), BatteryPoint(chargerM, LEAVE), BatteryPoint(length, END)),
                profile = EnergyProfile(32_000.0, 10.0, pieces, pieces, seconds, speeds.map { 90 }, speeds.map { 40 }, speeds.map { 0 }, speeds.map { 5 }, List(speeds.size + 1) { 0 }),
            ),
        )
    }
    private val pieceAt = plan.plan.profile!!.distanceM.runningFold(0.0) { sum, m -> sum + m }
    private val chargerM = pieceAt[24]

    @After
    fun end() {
        driving.end()
        wait(1.0)
    }

    private fun place(metres: Double): LatLon {
        val i = (lineM.indexOfFirst { it > metres } - 1).let { if (it < 0) line.size - 2 else it }
        val part = ((metres - lineM[i]) / (lineM[i + 1] - lineM[i])).coerceIn(0.0, 1.0)
        return LatLon(line[i].lat + (line[i + 1].lat - line[i].lat) * part, line[i].lon + (line[i + 1].lon - line[i].lon) * part)
    }

    /** Metres of the plan after [t] seconds of it. */
    private fun planned(t: Double): Double {
        var left = t
        for (i in seconds.indices) {
            if (i == 24) { if (left <= chargeS) return pieceAt[24]; left -= chargeS }
            if (left <= seconds[i]) return pieceAt[i] + (pieceAt[i + 1] - pieceAt[i]) * left / seconds[i]
            left -= seconds[i]
        }
        return pieceAt.last()
    }

    private class Shown(val ms: Long, val metres: Double, val frame: LatLon)

    /** Metres along the road where the arrow is. It never looks far from where it was, because the roundabout crosses itself. */
    private fun along(place: LatLon, last: Double): Double {
        val from = max(0, lineM.indexOfFirst { it >= last } - 30)
        val spot = line.nearest(place, from, minOf(line.lastIndex, from + 700))
        return lineM[spot.index] + (lineM[spot.index + 1] - lineM[spot.index]) * spot.part
    }

    /** Runs the demo and looks at each refresh of a 60 Hz screen, as the map does. */
    private fun watch(times: Int, untilMs: Long, each: (Long) -> Unit = {}): List<Shown> {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val arrow = Arrow()
        val start = SystemClock.uptimeMillis()
        driving.demo(plan, DemoKind.NORMAL, times)
        val frames = mutableListOf<Shown>()
        var frame = 0
        while (SystemClock.uptimeMillis() - start < untilMs && driving.live.state.value.running && !driving.live.state.value.arrived) {
            // A frame is late now and then.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(if (frame % 40 == 39) 50 else if (frame % 3 == 0) 16 else 17))
            frame++
            val now = SystemClock.uptimeMillis()
            each(now - start)
            val at = arrow.at(now) ?: continue
            frames += Shown(now - start, along(at, frames.lastOrNull()?.metres ?: 0.0), at)
        }
        return frames
    }

    /** The arrow of the map. */
    private inner class Arrow {
        private val glide = Glide().apply { road(line.map { it.lat to it.lon }) }
        private var seen: Fix? = null
        fun at(now: Long): LatLon? {
            driving.place.value?.track?.let { return it.at(now).first }
            driving.place.value?.takeIf { it !== seen }?.let { seen = it; glide.fix(now, it) }
            return glide.at(now)
        }
    }

    private fun check(times: Int) {
        val whole = (seconds.sum() + chargeS) / times * 1000
        val frames = watch(times, (whole * 1.5).toLong().coerceAtMost(if (times == 1) 60_000 else 400_000))
        val problems = mutableListOf<String>()
        // From the tap on. The arrow is there with the first position, some moments later, and then where the clock says.
        val offset = 0L
        fun plannedAt(ms: Long) = planned((ms - offset) / 1000.0 * times)
        for (half in 1 until (frames.last().ms - offset) / 500) {
            val (a, b) = offset + half * 500 to offset + (half + 1) * 500
            val (from, to) = frames.last { it.ms <= a } to frames.last { it.ms <= b }
            val (shown, wanted) = to.metres - from.metres to plannedAt(to.ms) - plannedAt(from.ms)
            if (kotlin.math.abs(shown - wanted) > max(1.0, wanted * 0.1)) problems += "${times}x at ${a - offset} ms: ${shown.roundToInt()} m shown, ${wanted.roundToInt()} m planned"
        }
        val back = frames.zipWithNext().filter { (a, b) -> b.metres < a.metres - 0.5 }
        if (back.isNotEmpty()) problems += "${times}x goes back ${back.size} times, first at ${back.first().second.ms - offset} ms"
        val jumps = frames.zipWithNext().filter { (a, b) -> b.metres - a.metres > 1 + 1.5 * (110 / 3.6) * times * (b.ms - a.ms) / 1000 }
        if (jumps.isNotEmpty()) problems += "${times}x jumps ${jumps.size} times, first at ${jumps.first().second.ms - offset} ms by ${jumps.maxOf { (a, b) -> b.metres - a.metres }.roundToInt()} m"
        val state = driving.live.state.value
        if (times > 1) {
            if (!state.arrived && state.running) problems += "${times}x has not arrived after ${frames.last().ms} ms, planned ${whole.roundToInt()} ms"
            else if (kotlin.math.abs(frames.last().ms - offset - whole) > whole * 0.05 + 500) problems += "${times}x took ${frames.last().ms - offset} ms, planned ${whole.roundToInt()} ms"
        }
        println("DEMO ${times}x: ${problems.size} problems in ${frames.size} frames\n" + problems.take(6).joinToString("\n") + (if (problems.size > 6) "\n… " + problems.takeLast(3).joinToString("\n") else ""))
        assertEquals(problems.take(6).joinToString("\n"), 0, problems.size)
    }

    /** While yabrp waits for an answer the demo goes at 5x. The arrow gets slower and faster within a second, without a jump. */
    @Test
    fun `another pace comes softly`() {
        val clock = DemoClock(1_000, 0.0, 20.0)
        var before = clock.utc(1_000)
        var pace = 20.0
        for (ms in 1_016L..9_000L step 16) {
            if (ms == 3_000L) clock.go(ms, 5.0)
            if (ms == 6_008L) clock.go(ms, 20.0)
            val now = clock.utc(ms)
            assertTrue("never back", now > before)
            val seen = (now - before) / 0.016
            assertEquals("at $ms ms", pace, seen, 0.5)
            pace = seen
            before = now
        }
        assertEquals("fast again", 20.0, pace, 0.01)
        // 2 s at 20x, 1 s from 20 to 5, 2 s at 5x, 1 s back to 20, and the rest at 20x.
        assertEquals(2 * 20 + 12.5 + 2.008 * 5 + 12.5 + (8.984 - 1 - 6.008) * 20 , clock.utc(8_984), 0.5)
        clock.go(9_000, 0.0, atOnce = true)
        assertEquals("a pause is at once", clock.utc(9_000), clock.utc(20_000), 0.0)
    }

    @Test fun `1x`() = check(1)
    @Test fun `5x`() = check(5)
    @Test fun `20x`() = check(20)
    @Test fun `100x`() = check(100)

    /** So tight that yabrp has nothing better to look for: 135 Wh for each of the 24 and 16 pieces, from 32 kWh. */
    private companion object {
        const val START = 24.0
        const val ARRIVE = START - 24 * 135 / 320.0
        const val LEAVE = ARRIVE + 24
        const val END = LEAVE - 16 * 135 / 320.0
    }
}
