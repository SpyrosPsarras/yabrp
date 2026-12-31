package yabrp.shared.live

import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StopKind
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertTrue
import yabrp.shared.live.old091.TripTracker as OldTracker

/**
 * Ways that nobody saw, found by a review. The tracker and the one of version 0.9.1 get the same samples, and the truth is the made-up car.
 * Its battery may not be better than the one of the car.
 */
class HiddenWayTest {
    private data class P(val e: Double, val n: Double) {
        fun to(o: P) = hypot(e - o.e, n - o.n)
        fun ll() = (60 + n / 111.19492664455873).let { LatLon(it, 10 + e / 111.19492664455873 / cos(it * PI / 180)) }
    }

    private fun climbWh(m: Double) = if (m > 0) m * 5 else m * 3

    private fun makePlan(road: List<P>, chargers: List<Int>, start: Double, leave: Double = 80.0, height: (P) -> Double = { 0.0 }): Plan {
        val km = road.zipWithNext { a, b -> a.to(b) }.runningFold(0.0, Double::plus)
        val n = (km.last() * 4).roundToInt()
        val m = List(n) { (km.last() * 1000 * (it + 1) / n).roundToInt() - (km.last() * 1000 * it / n).roundToInt() }
        fun place(at: Double): P {
            val i = km.indexOfLast { it <= at }.coerceIn(0, road.lastIndex - 1)
            val f = ((at - km[i]) / max(1e-9, km[i + 1] - km[i])).coerceIn(0.0, 1.0)
            return P(road[i].e + (road[i + 1].e - road[i].e) * f, road[i].n + (road[i + 1].n - road[i].n) * f)
        }
        val hills = List(n) { climbWh(height(place(km.last() * (it + 1) / n)) - height(place(km.last() * it / n))).roundToInt() }
        val profile = EnergyProfile(BATTERY_WH, 10.0, m, m, List(n) { 10 }, List(n) { 20 }, List(n) { 12 }, hills, List(n) { 5 }, List(n + 1) { 0 })
        fun used(a: Double, b: Double): Double = (0 until n).sumOf { i -> val s = km.last() * i / n; if (s >= a - 1e-6 && s < b - 1e-6) (37.0 + hills[i]) / 320 else 0.0 }
        var now = start
        var last = 0.0
        val battery = mutableListOf(BatteryPoint(0.0, now))
        val stops = mutableListOf(road.first().ll().let { PlanStop(StopKind.ORIGIN, "Start", it.lat, it.lon, 0.0, 0.0, departurePercent = now) })
        for (i in chargers + road.lastIndex) {
            val end = i == road.lastIndex
            now -= used(last, km[i])
            val full = max(leave, now)
            stops += road[i].ll().let { PlanStop(if (end) StopKind.DESTINATION else StopKind.CHARGER, if (end) "End" else "C$i", it.lat, it.lon, (km[i] - last) * 1000, (km[i] - last) / 1.5, now, full.takeIf { !end }, if (end) 0.0 else 25.0, minimumPercent = 10.0) }
            battery += BatteryPoint(km[i] * 1000, now)
            if (!end) battery += BatteryPoint(km[i] * 1000 + 1, full).also { now = full }
            last = km[i]
        }
        return Plan(PlanStatus.OK, stops = stops, polyline = encodePolyline(road.map { it.ll() }), battery = battery, profile = profile)
    }

    private enum class Gps { SEEN, NONE, STUCK }

    private inner class Car(val plan: Plan, var here: P, var percent: Double, val height: (P) -> Double = { 0.0 }) {
        var new = TripTracker(plan)
        var old = OldTracker(plan)

        fun restart() { new = TripTracker(plan, new.correction, null).also { it.take(new.status().visits) }; old = OldTracker(plan, old.correction, null).also { it.take(old.status().visits) } }
        var utc = 1_000.0
        var shown = here
        var speeds = true

        fun send(gps: Gps, kmh: Double?, soc: Double? = null, manual: Boolean = false, at: P? = null) {
            if (gps == Gps.SEEN) shown = at ?: here
            if (gps == Gps.NONE && soc == null) return
            val p = shown.ll().takeIf { gps != Gps.NONE }
            val s = LiveSample(utc, soc, lat = p?.lat, lon = p?.lon, speed = kmh.takeIf { speeds }, source = "manual".takeIf { manual })
            new.add(s); old.add(s)
        }

        fun type() = send(Gps.NONE, null, percent, true)

        fun drive(to: P, kmh: Double = 90.0, gps: Gps = Gps.SEEN, values: Boolean = false, offset: P = P(0.0, 0.0), everyS: Int = 5) {
            val steps = max(1, (here.to(to) / (kmh / 720)).roundToInt())
            val from = here
            for (i in 1..steps) {
                val h = height(here)
                val was = here
                here = P(from.e + (to.e - from.e) * i / steps, from.n + (to.n - from.n) * i / steps)
                percent -= (was.to(here) * 148 + climbWh(height(here) - h)) / 320
                utc += 5
                if (i % (everyS / 5) == 0 || i == steps) send(gps, kmh, percent.takeIf { values }, at = P(here.e + offset.e, here.n + offset.n))
            }
        }

        fun stand(s: Int, gps: Gps = Gps.SEEN, values: Boolean = false, perMin: Double = 0.0) = repeat(s / 5) { utc += 5; percent += perMin / 12; send(gps, 0.0, percent.takeIf { values }) }

        /** New and old: points more than the car has. */
        fun off() = new.percentAt(new.distanceM) - percent to old.percentAt(old.distanceM) - percent
    }

    private fun check(what: String, off: Pair<Double, Double>, limit: Double = 2.0) = if (off.first > limit) listOf("$what: new %+.1f, old %+.1f".format(off.first, off.second)) else emptyList()

    /** Past the charger, on the road out, and then a tunnel or a sleeping phone. */
    @Test
    fun `past the charger and then no new position`() {
        val bad = mutableListOf<String>()
        for (gps in listOf(Gps.STUCK, Gps.NONE)) for (tunnel in listOf(4.0, 7.0, 9.0, 12.0, 24.0)) for (climb in listOf(0, 600)) {
            val height = { p: P -> ((p.n - 21) / 6).coerceIn(0.0, 1.0) * climb }
            // In at one exit, out at the next, 300 m beside the motorway.
            val road = listOf(P(0.0, 0.0), P(0.0, 20.0), P(0.3, 20.3), P(0.0, 20.6), P(0.0, 90.0))
            val c = Car(makePlan(road, listOf(2), 60.0, height = height), road[0], 60.0, height)
            c.send(Gps.SEEN, 90.0, 60.0, manual = true)
            c.drive(P(0.0, 21.2))
            c.drive(P(0.0, 21.2 + tunnel), gps = gps)
            c.drive(P(0.0, 21.2 + tunnel + 2))
            bad += check("$gps tunnel $tunnel climb $climb", c.off())
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    private val spur = listOf(P(0.0, 0.0), P(0.0, 20.0), P(7.0, 20.0), P(0.0, 20.0), P(0.0, 80.0))

    /** No position from [from] km before the fork, over the charger 7 km beside the road, to [wake] km before the fork on the way back. */
    @Test
    fun `the phone sleeps over the detour and wakes on its way back`() {
        val bad = mutableListOf<String>()
        for (gps in listOf(Gps.STUCK, Gps.NONE)) for (from in listOf(0.0, 2.0, 5.0)) for (wake in listOf(0.0, 1.0, 3.0)) for (standS in listOf(0, 1800)) {
            val c = Car(makePlan(spur, listOf(2), 60.0), spur[0], 60.0)
            c.send(Gps.SEEN, 90.0, 60.0, manual = true)
            c.drive(P(0.0, 20.0 - from))
            if (from > 0) c.drive(P(0.0, 20.0), gps = gps)
            c.drive(P(7.0, 20.0), gps = gps)
            c.stand(standS, gps)
            c.drive(P(wake, 20.0), gps = gps)
            if (wake > 0) c.drive(P(0.0, 20.0))
            c.drive(P(0.0, 26.0))
            bad += check("$gps from $from wake $wake stand $standS", c.off())
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** One wrong position beside the fork in the middle of the time without positions. */
    @Test
    fun `a repeated position with one that wanders`() {
        val bad = mutableListOf<String>()
        for (blips in listOf(0, 1, 2)) {
            val c = Car(makePlan(spur, listOf(2), 60.0), spur[0], 60.0)
            c.send(Gps.SEEN, 90.0, 60.0, manual = true)
            c.drive(P(0.0, 20.0))
            c.drive(P(4.6, 20.0), gps = Gps.STUCK)
            if (blips > 0) c.send(Gps.SEEN, 90.0, at = P(0.0, 19.95))
            c.drive(P(7.0, 20.0), gps = Gps.STUCK)
            c.drive(P(4.6, 20.0), gps = Gps.STUCK)
            if (blips > 1) c.send(Gps.SEEN, 90.0, at = P(0.0, 19.9))
            c.drive(P(0.0, 20.0), gps = Gps.STUCK)
            c.drive(P(0.0, 26.0))
            bad += check("blips $blips", c.off())
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** Down into a valley, and back up on the same road. */
    @Test
    fun `turning round after a descent`() {
        val bad = mutableListOf<String>()
        for (back in listOf(1.0, 4.0, 8.0)) for (step in listOf(5, 15)) {
            val height = { p: P -> 1000 - (p.n - 5).coerceIn(0.0, 10.0) * 80 }
            val road = listOf(P(0.0, 0.0), P(0.0, 40.0), P(0.0, 90.0))
            val c = Car(makePlan(road, listOf(1), 60.0, height = height), road[0], 60.0, height)
            c.send(Gps.SEEN, 90.0, 60.0, manual = true)
            c.drive(P(0.0, 15.0), everyS = step)
            c.drive(P(0.0, 15.0 - back), everyS = step)
            bad += check("back $back every $step", c.off())
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** Beside the road of the plan and back to it, without a value and without a server. */
    @Test
    fun `off the route and back without values`() {
        val bad = mutableListOf<String>()
        for (side in listOf(3.0, 10.0)) {
            val road = listOf(P(0.0, 0.0), P(0.0, 40.0), P(0.0, 90.0))
            val c = Car(makePlan(road, listOf(1), 60.0), road[0], 60.0)
            c.send(Gps.SEEN, 90.0, 60.0, manual = true)
            c.drive(P(0.0, 15.0)); c.drive(P(side, 15.0))
            c.drive(P(0.0, 15.0)); c.drive(P(0.0, 20.0))
            bad += check("side $side", c.off())
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** The dongle is silent for 20 minutes in a stand, and its first value is a wrong one. */
    @Test
    fun `one wrong value after a silence`() {
        val bad = mutableListOf<String>()
        for (wrong in listOf(95.0, 60.0)) {
            val road = listOf(P(0.0, 0.0), P(0.0, 40.0), P(0.0, 90.0))
            val c = Car(makePlan(road, listOf(1), 40.0), road[0], 40.0)
            c.send(Gps.SEEN, 90.0, 40.0)
            c.drive(P(0.0, 10.0), values = true)
            c.stand(1200)
            c.utc += 5
            c.send(Gps.SEEN, 0.0, wrong)
            bad += check("wrong $wrong", c.off())
            c.drive(P(0.0, 12.0))
            bad += check("wrong $wrong and silent again", c.off())
            var s = 0
            while (c.new.percentAt(c.new.distanceM) > c.percent + 2 && s < 600) { c.drive(P(0.0, c.here.n + 0.125), values = true); s += 5 }
            if (s > 30) bad += "wrong $wrong: right again only after $s s of good values"
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** The same tunnel near the end of the battery: is the warning there? */
    @Test
    fun `the low warning after such a tunnel`() {
        val bad = mutableListOf<String>()
        for (start in 38..62 step 2) {
            val road = listOf(P(0.0, 0.0), P(0.0, 20.0), P(0.3, 20.3), P(0.0, 20.6), P(0.0, 90.0))
            val c = Car(makePlan(road, listOf(2), start.toDouble()), road[0], start.toDouble())
            c.send(Gps.SEEN, 90.0, start.toDouble(), manual = true)
            c.drive(P(0.0, 21.2)); c.drive(P(0.0, 45.7), gps = Gps.STUCK); c.drive(P(0.0, 48.0))
            val arrives = c.percent - 42 * 148 / 320.0
            if (arrives < 8 && c.new.status().notices.none { it.kind == NoticeKind.LOW_ARRIVAL }) bad += "start $start arrives with %.1f and no warning, old warns ${c.old.status().notices.any { it.kind == NoticeKind.LOW_ARRIVAL }}".format(arrives)
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** The same tunnel with a dongle that reads all the time, or is silent from the tunnel on. */
    @Test
    fun `the tunnel behind the charger with a dongle`() {
        val bad = mutableListOf<String>()
        for (gps in listOf(Gps.STUCK, Gps.NONE)) for (inTunnel in listOf(true, false)) for (after in listOf(true, false)) {
            val road = listOf(P(0.0, 0.0), P(0.0, 20.0), P(0.3, 20.3), P(0.0, 20.6), P(0.0, 90.0))
            val height = { p: P -> ((p.n - 21) / 6).coerceIn(0.0, 1.0) * 600 }
            val c = Car(makePlan(road, listOf(2), 60.0, height = height), road[0], 60.0, height)
            c.drive(P(0.0, 21.2), values = true)
            c.drive(P(0.0, 33.2), gps = gps, values = inTunnel)
            c.drive(P(0.0, 33.35), values = after)
            c.drive(P(0.0, 35.2), values = after)
            bad += check("$gps in $inTunnel after $after", c.off())
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** A loop in the road, the opposite lane, and a parallel road, over a hill and without values. */
    @Test
    fun `other positions than the road`() {
        val bad = mutableListOf<String>()
        val height = { p: P -> ((p.n - 8) / 6).coerceIn(0.0, 1.0) * 500 }
        for (side in listOf(0.03, 0.3, 0.9)) for (jumps in listOf(false, true)) {
            val road = listOf(P(0.0, 0.0), P(0.0, 20.0), P(0.3, 20.3), P(0.0, 20.6), P(0.0, 30.0), P(3.0, 30.0), P(3.0, 27.0), P(0.0, 27.0), P(0.0, 80.0))
            val c = Car(makePlan(road, listOf(2), 60.0, height = height), road[0], 60.0, height)
            c.send(Gps.SEEN, 90.0, 60.0, manual = true)
            var n = 0.0
            fun on(to: P) { while (c.here.to(to) > 1e-6) { val f = min(1.0, 0.5 / c.here.to(to)); n += 1; c.drive(P(c.here.e + (to.e - c.here.e) * f, c.here.n + (to.n - c.here.n) * f), offset = if (!jumps || n.toInt() % 2 == 0) P(side, 0.0) else P(0.0, 0.0)) } }
            for (p in listOf(P(0.0, 30.0), P(3.0, 30.0), P(3.0, 27.0), P(0.0, 27.0), P(0.0, 40.0))) on(p)
            c.drive(P(0.0, 42.0))
            val off = c.off()
            bad += check("side $side jumps $jumps", off)
            if (off.first < off.second - 2) bad += "side $side jumps $jumps: %.1f too low, and 0.9.1 only %.1f".format(-off.first, -off.second)
        }
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    /** Random drives, the new tracker against the old one. No charge, so the truth is simple. */
    @Test
    fun `random drives against the old tracker`() {
        var worse = 0; var better = 0; var lostNew = 0; var lostOld = 0
        val rows = mutableListOf<Pair<Double, String>>()
        for (seed in 1..500) {
            val r = kotlin.random.Random(seed)
            val f = r.nextDouble(12.0, 25.0); val far = r.nextDouble(0.3, 8.0)
            val kind = r.nextInt(4)
            val road = when (kind) {
                0 -> listOf(P(0.0, 0.0), P(0.0, f), P(far, f), P(0.0, f), P(0.0, 80.0))
                1 -> listOf(P(0.0, 0.0), P(0.0, f), P(0.3, f + 0.3), P(0.0, f + 0.6), P(0.0, 80.0))
                // The exit is far behind the charger, and a side road leads back to it.
                2 -> listOf(P(0.0, 0.0), P(0.0, f + far), P(0.15, f + far), P(0.15, f), P(0.15, f + far), P(0.0, f + far), P(0.0, 80.0))
                else -> listOf(P(0.0, 0.0), P(0.0, f), P(0.4, f), P(0.0, f), P(0.0, f + 0.8), P(0.4, f + 0.8), P(0.0, f + 0.8), P(0.0, 80.0))
            }
            val stops = when (kind) { 2 -> listOf(3); 3 -> listOf(2, 5); else -> listOf(2) }
            val from = r.nextDouble(2.0, 40.0); val climb = listOf(0.0, r.nextDouble(-700.0, 700.0)).random(r)
            val height = { p: P -> 1000 + ((p.n - from) / 7).coerceIn(0.0, 1.0) * climb }
            val start = r.nextDouble(45.0, 75.0)
            val c = Car(makePlan(road, stops, start, height = height), road[0], start, height)
            val dongle = r.nextInt(3) == 0
            c.speeds = r.nextBoolean()
            c.send(Gps.SEEN, 90.0, start, manual = !dongle)
            val log = StringBuilder("kind $kind f %.1f far %.1f climb %.0f from %.0f dongle $dongle speeds ${c.speeds}:".format(f, far, climb, from))
            // Straight on past the charger, or the whole road.
            val past = r.nextBoolean()
            val way = if (past) listOf(P(0.0, 60.0)) else road.drop(1).dropLast(1) + P(0.0, 60.0)
            log.append(if (past) " goes past" else " takes the detour")
            var hidden = 0.0; var gps = Gps.SEEN; var quiet = 0.0
            for (to in way) while (c.here.to(to) > 1e-6) {
                if (hidden <= 0 && r.nextInt(25) == 0) { hidden = listOf(r.nextDouble(1.0, 6.0), r.nextDouble(6.0, 25.0)).random(r); gps = if (r.nextBoolean()) Gps.STUCK else Gps.NONE; log.append(" [%.1f/%.1f $gps %.1f km]".format(c.here.e, c.here.n, hidden)) }
                if (r.nextInt(40) == 0) { val s = listOf(120, 600, 2400).random(r); log.append(" stand $s"); c.stand(s, if (hidden > 0) gps else Gps.SEEN, dongle && quiet <= 0) }
                if (dongle && quiet <= 0 && r.nextInt(30) == 0) { quiet = r.nextDouble(2.0, 30.0); log.append(" silent %.0f km".format(quiet)) }
                if (!dongle && r.nextInt(60) == 0) { log.append(" typed at %.1f".format(c.here.n)); c.utc += 1; c.type() }
                if (r.nextInt(150) == 0) { log.append(" restart at %.1f".format(c.here.n)); c.restart() }
                val d = min(0.5, c.here.to(to)); val k = d / c.here.to(to)
                c.drive(P(c.here.e + (to.e - c.here.e) * k, c.here.n + (to.n - c.here.n) * k), gps = if (hidden > 0) gps else Gps.SEEN, values = dongle && quiet <= 0)
                hidden -= d; quiet -= d
            }
            c.drive(P(0.0, 63.0))
            val a = c.new.percentAt(c.new.distanceM) - c.percent; val b = c.old.percentAt(c.old.distanceM) - c.percent
            if (c.new.status().offRoute) continue
            if (a > 2.5) lostNew++
            if (b > 2.5) lostOld++
            if (a > max(b, 0.0) + 2) worse++ else if (b > max(a, 0.0) + 2) better++
            rows += a to "seed $seed new %+.1f old %+.1f ${c.new.status().visits} $log".format(a, b)
        }
        assertTrue(lostNew == 0 && worse <= 3, "more than 2.5 points too good: new $lostNew, old $lostOld. New is worse in $worse, better in $better\n" + rows.sortedByDescending { it.first }.take(5).joinToString("\n") { it.second })
    }
}
