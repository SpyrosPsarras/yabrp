package yabrp.shared.live

import yabrp.shared.api.LiveSample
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
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The drives of the reviewers through the tracker of 0.9.1 and the one of now, see [Shadow]. Rewrites of the tracker lost warnings on such
 * drives, so what changes there needs a reason and a name. `-Pdrives=1..500` runs others.
 */
class SameAs091Test {
    private data class P(val e: Double, val n: Double) {
        fun to(o: P) = hypot(e - o.e, n - o.n)
        fun toward(o: P, part: Double) = P(e + (o.e - e) * part, n + (o.n - n) * part)
        fun ll() = (60 + n / 111.19492664455873).let { LatLon(it, 10 + e / 111.19492664455873 / cos(it * PI / 180)) }
    }

    private fun climbWh(m: Double) = if (m > 0) m * 5 else m * 3

    /** [stops]: the points of the road where the car stops, and whether it charges there. */
    private fun makePlan(road: List<P>, stops: Map<Int, Boolean>, start: Double, height: (P) -> Double): Plan {
        val km = road.zipWithNext { a, b -> a.to(b) }.runningFold(0.0, Double::plus)
        val n = (km.last() * 4).roundToInt()
        val m = List(n) { (km.last() * 1000 * (it + 1) / n).roundToInt() - (km.last() * 1000 * it / n).roundToInt() }
        fun place(at: Double): P {
            val i = km.indexOfLast { it <= at }.coerceIn(0, road.lastIndex - 1)
            return road[i].toward(road[i + 1], ((at - km[i]) / max(1e-9, km[i + 1] - km[i])).coerceIn(0.0, 1.0))
        }
        val hills = List(n) { climbWh(height(place(km.last() * (it + 1) / n)) - height(place(km.last() * it / n))).roundToInt() }
        fun used(a: Double, b: Double) = (0 until n).sumOf { i -> val s = km.last() * i / n; if (s >= a - 1e-6 && s < b - 1e-6) (37.0 + hills[i]) / 320 else 0.0 }
        var now = start
        var last = 0.0
        val battery = mutableListOf(BatteryPoint(0.0, now))
        val all = mutableListOf(road.first().ll().let { PlanStop(StopKind.ORIGIN, "Start", it.lat, it.lon, 0.0, 0.0, departurePercent = now) })
        for (i in stops.keys.sorted() + road.lastIndex) {
            val end = i == road.lastIndex
            val charges = !end && stops.getValue(i)
            now -= used(last, km[i])
            val leaves = if (charges) max(80.0, now) else now
            val kind = if (end) StopKind.DESTINATION else if (charges) StopKind.CHARGER else StopKind.STOP
            all += road[i].ll().let { PlanStop(kind, "S$i", it.lat, it.lon, (km[i] - last) * 1000, (km[i] - last) / 1.5, now, leaves.takeIf { !end }, if (charges) 25.0 else 0.0, minimumPercent = 10.0) }
            battery += BatteryPoint(km[i] * 1000, now)
            if (charges) battery += BatteryPoint(km[i] * 1000 + 1, leaves)
            now = leaves
            last = km[i]
        }
        return Plan(PlanStatus.OK, stops = all, polyline = encodePolyline(road.map { it.ll() }), battery = battery, profile = EnergyProfile(BATTERY_WH, 10.0, m, m, List(n) { 10 }, List(n) { 20 }, List(n) { 12 }, hills, List(n) { 5 }, List(n + 1) { 0 }))
    }

    private enum class Gps { SEEN, NONE, STUCK }
    private class Different(message: String) : Exception(message)

    private inner class Car(val plan: Plan, var here: P, var percent: Double, val seen: Seen, val height: (P) -> Double = { 0.0 }) {
        private var tracker = TripTracker(plan)
        private var shadow = Shadow(plan, tracker, seen = seen)
        private var shown = here
        private var known: LiveSample? = null
        var utc = 1_000.0
        var speeds = true

        /** [kept]: with the last battery value, as the app does. */
        fun restart(kept: Boolean) {
            val before = tracker
            tracker = TripTracker(plan, before.correction, null)
            shadow = Shadow(plan, tracker, before.correction, null, seen)
            before.status().visits.let { tracker.take(it); shadow.take(it) }
            known?.takeIf { kept }?.let(::tell)
        }

        /** The driver goes on without the next charger. */
        fun skip() { tracker.goOn(); shadow.goOn(); shadow.compare()?.let { throw Different(it) } }

        /** Another forecast, with so much more air drag. */
        fun weather(more: Double) = plan.profile!!.run { copy(airWh = airWh.map { (it * more).roundToInt() }) }.let { tracker.use(it); shadow.use(it) }

        private fun tell(sample: LiveSample) {
            tracker.add(sample)
            shadow.add(sample)?.let { throw Different("$it at ${here.e}/${here.n}") }
        }

        fun send(gps: Gps, kmh: Double?, soc: Double? = null, typed: Boolean = false, at: P? = null) {
            if (gps == Gps.SEEN) shown = at ?: here
            if (gps == Gps.NONE && soc == null) return
            val p = shown.ll().takeIf { gps != Gps.NONE }
            val sample = LiveSample(utc, soc, lat = p?.lat, lon = p?.lon, speed = kmh.takeIf { speeds }, source = "manual".takeIf { typed })
            if (soc != null) known = LiveSample(utc, soc, lat = shown.ll().lat, lon = shown.ll().lon, source = "manual")
            tell(sample)
        }

        /** Straight to [to], with a position each 5 seconds that is up to [noiseKm] wrong. */
        fun drive(to: P, kmh: Double = 90.0, gps: Gps = Gps.SEEN, values: Boolean = false, noise: () -> P = { P(0.0, 0.0) }) {
            val steps = max(1, (here.to(to) / (kmh / 720)).roundToInt())
            val from = here
            for (i in 1..steps) {
                val was = here
                here = from.toward(to, i / steps.toDouble())
                percent = (percent - (was.to(here) * 148 + climbWh(height(here) - height(was))) / 320).coerceIn(0.0, 100.0)
                utc += 5
                send(gps, kmh, percent.takeIf { values }, at = noise().let { P(here.e + it.e, here.n + it.n) })
            }
        }

        fun stand(s: Int, gps: Gps, values: Boolean) = repeat(s / 5) { utc += 5; send(gps, 0.0, percent.takeIf { values }) }
    }

    private fun roads(r: Random): Pair<List<P>, Map<Int, Boolean>> {
        val f = r.nextDouble(8.0, 25.0)
        val far = r.nextDouble(0.3, 12.0)
        val charges = r.nextBoolean()
        return when (r.nextInt(8)) {
            // A stop beside the road, and one right beside it with an exit of its own.
            0 -> listOf(P(0.0, 0.0), P(0.0, f), P(far, f), P(0.0, f), P(0.0, 70.0)) to mapOf(2 to charges)
            1 -> listOf(P(0.0, 0.0), P(0.0, f), P(0.3, f + 0.3), P(0.0, f + 0.6), P(0.0, 70.0)) to mapOf(2 to true)
            // The exit is far behind the charger, and a side road leads back to it.
            2 -> listOf(P(0.0, 0.0), P(0.0, f + far), P(0.15, f + far), P(0.15, f), P(0.15, f + far), P(0.0, f + far), P(0.0, 70.0)) to mapOf(3 to true)
            3 -> listOf(P(0.0, 0.0), P(0.0, f), P(far, f), P(0.0, f), P(0.0, f + 5), P(-far, f + 5), P(0.0, f + 5), P(0.0, 70.0)) to mapOf(2 to false, 5 to charges)
            // A loop.
            4 -> listOf(P(0.0, 0.0), P(0.0, f), P(0.3, f + 0.3), P(0.0, f + 0.6), P(0.0, f + 10), P(3.0, f + 10), P(3.0, f + 7), P(0.0, f + 7), P(0.0, 70.0)) to mapOf(2 to true)
            // There and back, the second time with bends and the way back some metres beside.
            5 -> listOf(P(0.0, 0.0), P(0.0, f + far), P(0.0, 0.0)) to mapOf(1 to charges)
            else -> {
                val points = mutableListOf(P(0.0, 0.0))
                var turn = 0.0
                while (points.size < 220) { turn = (turn + r.nextDouble(-0.5, 0.5)).coerceIn(-1.0, 1.0); val d = r.nextDouble(0.04, 0.25); points += points.last().let { P(it.e + d * sin(turn), it.n + d * cos(turn)) } }
                val lane = if (r.nextBoolean()) 0.0 else 0.008
                points + points.dropLast(1).reversed().map { P(it.e - lane, it.n) } to mapOf(points.lastIndex to charges)
            }
        }
    }

    private fun drive(seed: Int, seen: Seen) {
        val r = Random(seed * 7_919)
        val (road, stops) = roads(r)
        val from = r.nextDouble(2.0, 40.0)
        val climb = if (r.nextBoolean()) 0.0 else r.nextDouble(-700.0, 700.0)
        val height = { p: P -> 1000 + ((p.n - from) / 7).coerceIn(0.0, 1.0) * climb }
        val start = r.nextDouble(20.0, 85.0)
        val c = Car(makePlan(road, stops, start, height), road[0], (start - if (r.nextInt(3) == 0) r.nextDouble(0.0, 14.0) else 0.0).coerceAtLeast(3.0), seen, height)
        val dongle = r.nextInt(3) == 0
        c.speeds = r.nextInt(3) > 0
        val noise = listOf(0.0, 0.005, 0.01).random(r)
        // 300 to 900 m beside the road for the whole drive, or each second position.
        val side = if (r.nextInt(6) == 0) r.nextDouble(0.03, 0.9) else 0.0
        val wobbles = r.nextBoolean()
        fun off() = P(r.nextDouble(-1.0, 1.0) * noise + if (!wobbles || r.nextBoolean()) side else 0.0, r.nextDouble(-1.0, 1.0) * noise)
        c.send(Gps.SEEN, 90.0, if (dongle || r.nextBoolean()) c.percent else null, typed = !dongle)
        var hidden = 0.0
        var gps = Gps.SEEN
        var quiet = 0.0
        var slow = 0.0
        var bad = false
        val straightOn = r.nextInt(3) == 0 && road.first().e == 0.0 && road.last().n == 70.0
        for (to in if (straightOn) listOf(road.last()) else road.drop(1)) while (c.here.to(to) > 1e-6) {
            if (hidden <= 0 && r.nextInt(25) == 0) { hidden = r.nextDouble(1.0, 25.0); gps = if (r.nextBoolean()) Gps.STUCK else Gps.NONE; bad = r.nextInt(3) == 0 }
            if (dongle && quiet <= 0 && r.nextInt(25) == 0) quiet = r.nextDouble(2.0, 40.0)
            if (slow <= 0 && r.nextInt(40) == 0) slow = r.nextDouble(0.3, 3.0)
            val values = dongle && quiet <= 0
            if (r.nextInt(40) == 0) c.stand(listOf(60, 130, 300, 600, 2_400).random(r), if (hidden > 0) gps else Gps.SEEN, values)
            if (!dongle && r.nextInt(50) == 0) { c.utc += 1; c.send(Gps.NONE, null, c.percent.roundToInt().toDouble(), typed = true) }
            if (dongle && r.nextInt(80) == 0) { c.utc += 1; c.send(Gps.NONE, null, r.nextDouble(0.0, 100.0)) }
            if (r.nextInt(100) == 0) { c.utc += listOf(15, 400).random(r); c.restart(kept = r.nextBoolean()) }
            if (r.nextInt(200) == 0) c.skip()
            if (r.nextInt(100) == 0) c.weather(r.nextDouble(0.8, 1.3))
            val d = min(0.25, c.here.to(to))
            val was = hidden
            c.drive(c.here.toward(to, d / c.here.to(to)), if (slow > 0) 12.0 else 85.0, if (hidden > 0) gps else Gps.SEEN, values, ::off)
            hidden -= d; quiet -= d; slow -= d
            // The first position after a tunnel is up to 200 m wrong.
            if (was > 0 && hidden <= 0 && bad) { c.utc += 5; c.send(Gps.SEEN, 85.0, at = r.nextDouble(0.0, 0.14).let { P(c.here.e + it, c.here.n + it) }) }
        }
    }

    @Test
    fun `the drives of the reviewers are as with 0 9 1`() {
        val wanted = System.getProperty("drives") ?: "1..40"
        val seeds = wanted.split(",").flatMap { part -> part.split("..").let { it.first().toInt()..it.last().toInt() } }
        val seen = Seen()
        val different = seeds.stream().let { if (System.getProperty("drives") != null) it.parallel() else it }.map { seed ->
            val own = Seen()
            val message = try { drive(seed, own); "" } catch (e: Different) { "seed $seed: ${e.message}" }
            synchronized(seen) { seen += own }
            message
        }.toList().filter { it.isNotEmpty() }
        println("SAME reviewers $wanted: $seen, different ${different.size}")
        different.take(5).forEach { println("SAME $it") }
        assertTrue(different.isEmpty(), "${different.size} of ${seeds.size} drives. ${different.firstOrNull()}")
    }
}
