package yabrp.shared.live

import yabrp.shared.api.LiveSample
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.BatteryPoint
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanFerry
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.StopKind
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

private const val WH_PER_KM = 150.0
private const val MINIMUM = 10.0
private const val PER_KM = 2

/** A place on the made-up map, in km. */
private data class Spot2(val east: Double, val north: Double) {
    fun latLon() = at(north, east)
    fun to(other: Spot2) = hypot(east - other.east, north - other.north)
}

/** A road as a list of places, with the places in it where the car charges. [forks] are where the road in leaves the road out of each charger. */
private class Shape(val name: String, val road: List<Spot2>, val chargers: List<Int>, val forks: List<Pair<Int, Int>?>, val ferry: IntRange? = null)

/**
 * Drives with made-up events against the rules of the charge stops, and not against examples. The test knows where the car was and what it
 * did, and looks after each sample whether the tracker says something that cannot be true. `-Pdrives=1..20000` runs more of them, and `-Pdrives=42` a single one.
 */
class RandomDrivesTest {
    private fun line(vararg places: Pair<Double, Double>) = places.map { Spot2(it.first, it.second) }

    /** The motorway goes north. A charger is [side] km beside it. */
    private fun shape(kind: Int, random: Random): Shape {
        val c = random.nextDouble(12.0, 22.0)
        val side = random.nextDouble(0.1, 0.8)
        return when (kind) {
            // A side road to the charger and back, then on.
            0 -> Shape("spur", line(0.0 to 0.0, 0.0 to c, side to c, 0.0 to c, 0.0 to 45.0), listOf(2), listOf(1 to 3))
            // From the first real drive: past the charger, round, back to it, and out the same way.
            1 -> Shape("past and back", line(0.0 to 0.0, 0.0 to c, 0.0 to c + 0.35, 0.06 to c + 0.35, 0.06 to c, 0.06 to c + 0.35, 0.0 to c + 0.35, 0.0 to 45.0), listOf(4), listOf(2 to 6))
            // The road in is the road out for 8 km, and then it goes east.
            2 -> Shape("same road", line(0.0 to 0.0, 0.0 to c - 8, 0.0 to c, 0.0 to c - 8, 30.0 to c - 8), listOf(2), listOf(1 to 3))
            3 -> Shape("roundabout", line(0.0 to 0.0, 0.0 to c, 0.02 to c + 0.02, 0.3 to c + 0.02, 0.02 to c + 0.02, 0.0 to c + 0.04, 0.0 to 45.0), listOf(3), listOf(2 to 4))
            // In at one exit and out at the next.
            4 -> Shape("motorway", line(0.0 to 0.0, 0.0 to c, 0.15 to c + 0.3, 0.0 to c + 0.6, 0.0 to 45.0), listOf(2), listOf(1 to 3))
            5 -> Shape("two chargers", line(0.0 to 0.0, 0.0 to c, side to c, 0.0 to c, 0.0 to c + 0.8, side to c + 0.8, 0.0 to c + 0.8, 0.0 to 48.0), listOf(2, 5), listOf(1 to 3, 4 to 6))
            else -> Shape("ferry", line(0.0 to 0.0, 0.0 to 5.0, 0.0 to 9.0, 0.0 to c, side to c, 0.0 to c, 0.0 to 45.0), listOf(4), listOf(3 to 5), 1..2)
        }
    }

    /** A plan over [road], from [percent]. It leaves each charger with 70%. */
    private fun plan(road: List<Spot2>, chargers: List<Int>, percent: Double, ferry: IntRange?, stays: Boolean = false): Plan {
        val km = road.zipWithNext { a, b -> a.to(b) }.runningFold(0.0, Double::plus)
        val pieces = max(1, (km.last() * PER_KM).roundToInt())
        fun sea(i: Int) = ferry != null && (i + 0.5) / PER_KM in km[ferry.first]..km[ferry.last]
        val profile = EnergyProfile(
            BATTERY_WH, MINIMUM, List(pieces) { 500 }, List(pieces) { 500 }, List(pieces) { if (sea(it)) 90 else 20 }, List(pieces) { if (sea(it)) 0 else 40 }, List(pieces) { if (sea(it)) 0 else 25 },
            List(pieces) { 0 }, List(pieces) { if (sea(it)) 0 else 10 }, List(pieces + 1) { 0 },
        )
        fun used(from: Double, to: Double) = (to - from - (ferry?.let { max(0.0, min(to, km[it.last]) - max(from, km[it.first])) } ?: 0.0)) * WH_PER_KM / 320
        var now = percent
        var last = 0.0
        val battery = mutableListOf(BatteryPoint(0.0, now))
        val stops = mutableListOf(road.first().latLon().let { PlanStop(StopKind.ORIGIN, "Start", it.lat, it.lon, 0.0, 0.0, departurePercent = now) })
        for (i in chargers + road.lastIndex) {
            val place = road[i].latLon()
            now -= used(last, km[i])
            val end = i == road.lastIndex
            val full = max(70.0, now)
            val sea = ferry?.takeIf { km[it.first] >= last && km[it.last] <= km[i] }?.let {
                val (a, b) = road[it.first].latLon() to road[it.last].latLon()
                val metres = (km[it.last] - km[it.first]) * 1000
                PlanFerry("A - B", metres / 5.5, 0.0, metres, (km[it.first] - last) * 1000, 0.0, 0.0, a.lat, a.lon, b.lat, b.lon)
            }
            stops += PlanStop(
                if (end) StopKind.DESTINATION else if (stays) StopKind.STOP else StopKind.CHARGER, if (end) "End" else if (stays) "Shop $i" else "Charger $i", place.lat, place.lon, (km[i] - last) * 1000, (km[i] - last) / 90 * 60,
                arrivalPercent = now, departurePercent = full.takeIf { !end }, chargeMinutes = if (end) 0.0 else 25.0, minimumPercent = MINIMUM, ferries = listOfNotNull(sea),
            )
            battery += BatteryPoint(km[i] * 1000, now)
            if (!end) battery += BatteryPoint(km[i] * 1000 + 1, full).also { now = full }
            last = km[i]
        }
        return Plan(PlanStatus.OK, stops = stops, polyline = encodePolyline(road.map { it.latLon() }), battery = battery, profile = profile)
    }

    private class Broken(message: String) : Exception(message)

    /** What came out of a drive that broke no rule. */
    private class Counts { var samples = 0; var charges = 0; var warned = 0; var falseLow = 0; var asked = 0; var needed = 0; var ended = 0; var seenCharges = 0; var events = sortedMapOf<String, Int>() }

    private inner class Drive(private val seed: Int, private val counts: Counts) {
        private val random = Random(seed)
        private val shape = shape(random.nextInt(7), random)

        /** The user stays at the charger for hours, to shop, and charges for a part of that or not at all. */
        private val shopper = Random(-seed)
        private val noise = Random(seed + 1_000_000)
        private val stays = shopper.nextInt(4) == 0
        private var plan = plan(shape.road, shape.chargers, random.nextDouble(20.0, 45.0).let { max(it, 22.0) }, shape.ferry, stays)
        private var tracker = TripTracker(plan)
        private val factor = if (random.nextInt(3) == 0) 1.0 else random.nextDouble(0.7, 1.3)

        /** Sometimes the car has less than the plan thinks. */
        private var percent = plan.stops.first().departurePercent!! - if (random.nextInt(3) == 0) random.nextDouble(0.0, 14.0) else 0.0
        private val start = percent
        private var utc = 1e6
        private var here = shape.road.first()
        private val log = mutableListOf<String>()

        private var gpsFrom = 0.0
        private var gpsUntil = 0.0
        /** The phone repeats its last position while the car drives on, as in a tunnel. */
        private val tunnels = Random(seed + 2_000_000)
        private var frozenUntil = 0.0
        private var frozen = here

        /** An old position without a speed: then nobody can tell which one of two chargers side by side it was. */
        private var blind = false
        private var valuesFrom = 0.0
        private var valuesUntil = 0.0
        private var speedTold = random.nextBoolean()

        /** The chargers where it really charged, by their place in [stopOf], and whether anybody could see it. */
        private val charged = mutableMapOf<Int, Boolean>()
        private var stopOf = shape.chargers.indices.associateWith { it + 1 }
        private var expected = Double.MAX_VALUE
        private var along = 0.0
        private var changes = 0.0
        private var kmDriven = 0.0
        private var learnedFrom = 0.0
        private var needSince: Double? = null
        private var falseSince: Double? = null
        private var stands = false
        private var asks = false

        /** Something hid a charge that values could have shown. */
        private var hidden = mutableSetOf<Int>()

        /** The chargers where the car was, and those that it has left behind. A gap or a restart means that nobody knows. */
        private var reached = mutableSetOf<Int>()
        private var beyond = mutableSetOf<Int>()
        private var unseen = false
        private var stoodFor = 0
        private var liveSince = 0.0

        private fun event(name: String) { log += "%.1f km %s".format(kmDriven, name); counts.events.merge(name.substringBefore(' '), 1, Int::plus) }

        private fun fail(rule: String): Nothing = throw Broken("$rule | ${shape.name}, factor %.2f, start %.1f, now %.1f at %.2f/%.2f | $log | ${tracker.status().run { "$visits past $pastChargeStop asks ${tracker.unseenCharge} at $distanceM factor ${correction.driving} trust ${correction.trust} speed ${correction.speed} arrives ${stops.map { it.arrivalPercent }} expected $expectedPercent battery $batteryPercent off $offRoute ${notices.map { it.kind to it.stopIndex }}" }}".format(factor, start, percent, here.north, here.east))

        private fun sample(kmh: Double, charging: Boolean? = null) {
            val gps = utc !in gpsFrom..gpsUntil
            val value = utc !in valuesFrom..valuesUntil
            if (!value) liveSince = utc
            val stuck = utc < frozenUntil
            // Without a speed nobody can tell that from standing.
            if (stuck && !speedTold) { unseen = true; blind = shape.chargers.size > 1 }
            val place = (if (stuck) frozen else here).latLon()
            fun shake() = random.nextDouble(-10.0, 10.0) / 111_195
            // A dashboard swings between two numbers, and now and then a dongle talks nonsense.
            val shown = if (noise.nextInt(250) == 0) noise.nextInt(101).toDouble() else (percent + noise.nextDouble(-0.6, 0.6)).roundToInt().toDouble().coerceIn(0.0, 100.0)
            tracker.add(LiveSample(utc, shown.takeIf { value }, lat = (place.lat + shake()).takeIf { gps }, lon = (place.lon + shake()).takeIf { gps }, speed = kmh.takeIf { speedTold }, isCharging = charging?.let { if (it) 1 else 0 }))
            counts.samples++
            check(gps && !stuck && utc > frozenUntil + 180)
        }

        private fun check(gps: Boolean) {
            val status = tracker.status()
            // No charge without a charge, and one charge is one stop.
            val known = status.visits.filter { it.value == StopVisit.CHARGED }.keys
            val real = charged.keys.mapNotNull(stopOf::get).toSet()
            if (!blind && !real.containsAll(known)) fail("RULE B/C: charged at $known, really at $real")
            if (tracker.unseenCharge != null && !asks) counts.asked++
            asks = tracker.unseenCharge != null
            if (gpsUntil - gpsFrom > 290 && utc > gpsFrom + 290) unseen = true
            for ((n, stop) in stopOf) {
                val charger = shape.road[shape.chargers[n]]
                if (stoodFor >= 115 && here.to(charger) < 1.05) reached += n
                val state = status.visits[stop] ?: continue
                if (state == StopVisit.SKIPPED && n !in beyond) fail("RULE D: stop $stop is skipped, and the car is not past it")
                if (state != StopVisit.OPEN && n !in reached && n !in beyond && !unseen) fail("RULE E: stop $stop is $state, and the car was not there")
            }
            if (charged.isEmpty() && status.distanceM >= along - 1 && status.expectedPercent > expected + 0.2) fail("RULE A: the expected battery rises from $expected without a charge")
            expected = status.expectedPercent
            along = status.distanceM
            low(gps, status)
        }

        /** Metres of the road of the plan from the tracker's place to its next open charge stop, or to the end. */
        private fun low(gps: Boolean, status: LiveStatus) {
            val on = status.notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }
            if (on) counts.warned++
            // Only what a tracker with fresh values and positions can know, and not on a ship or beside the road. Where the car stands at a
            // charger, a new warning waits until it leaves.
            if (!gps || utc - liveSince < 180 || status.onFerry || status.offRoute || stands || stoodFor > 0 && reached.isNotEmpty()) { needSince = null; falseSince = null; return }
            val goal = status.chargeStop?.let { plan.stops.take(it + 1).sumOf { s -> s.distanceM } } ?: plan.stops.sumOf { it.distanceM }
            val left = if (status.pastChargeStop) status.chargeStopM!! else goal - status.distanceM
            if (left < 600 && status.chargeStop == null) { needSince = null; falseSince = null; return }
            val sea = plan.stops.flatMap { it.ferries }.sumOf { if (status.distanceM < 9_000) it.distanceM else 0.0 }
            val arrives = percent - max(0.0, left - sea) / 1000 * WH_PER_KM * factor / 320
            // The design waits for a sure estimate: 0.05 points for each km, and it has to learn the car first.
            val sure = min(1.0, (kmDriven - learnedFrom) / 25)
            val unsure = 1.5 + left / 1000 * 0.05 + (1 - sure) * left / 1000 * WH_PER_KM * abs(factor - 1) / 320
            if (arrives < MINIMUM - unsure) counts.needed++
            if (arrives < MINIMUM - unsure && !on) {
                val since = needSince ?: utc.also { needSince = it }
                if (utc - since > 120) fail("RULE A: no warning, but it arrives with %.1f".format(arrives))
            } else needSince = null
            if (on && arrives > MINIMUM + 3 + unsure) {
                val since = falseSince ?: utc.also { falseSince = it }
                if (utc - since > 120) { counts.falseLow++; falseSince = utc + 1e9; if (counts.falseLow <= 12) println("RANDOM LOW arrives %.1f, unsure %.1f, factor %.2f of tracker %.2f, ${shape.name}, %.1f km | $log | ${status.visits} ${status.notices.map { it.kind to it.percent }} past ${status.pastChargeStop} goal $goal at ${status.distanceM}".format(arrives, unsure, factor, status.correction.driving, kmDriven)) }
            } else if (!on) falseSince = null
        }

        private fun drive(to: Spot2, kmh: Double, sea: Boolean = false) {
            stands = false
            stoodFor = 0
            val km = here.to(to)
            val count = max(1, (km / (kmh / 720)).toInt())
            val from = here
            for (i in 1..count) {
                here = Spot2(from.east + (to.east - from.east) * i / count, from.north + (to.north - from.north) * i / count)
                utc += 5
                if (!sea) { percent = max(0.0, percent - km / count * WH_PER_KM * factor / 320); kmDriven += km / count }
                sample(if (sea) 0.0 else kmh)
            }
        }

        private fun stand(seconds: Int, pointsPerMinute: Double = 0.0, charging: Boolean? = null, atCharger: Boolean = false) {
            stands = atCharger
            repeat(seconds / 5) {
                utc += 5
                stoodFor += 5
                percent = min(97.0, percent + pointsPerMinute / 12)
                sample(0.0, charging)
            }
        }

        private fun noGps(seconds: Double) { gpsFrom = utc; gpsUntil = utc + seconds; event("noGps ${seconds.roundToInt()} s"); changes = kmDriven }
        private fun noValues(seconds: Double) { valuesFrom = utc; valuesUntil = utc + seconds; event("noValues ${seconds.roundToInt()} s"); changes = kmDriven }

        private fun restart(knows: Boolean) {
            event("restart knows=$knows")
            val old = tracker
            if (!knows) { hidden += shape.chargers.indices; unseen = true }
            tracker = TripTracker(plan, if (knows) old.correction else plan.correction, if (knows) old.status().visits else null)
            expected = Double.MAX_VALUE
            along = 0.0
            learnedFrom = kmDriven
            changes = kmDriven
        }

        /** A new plan from here over the [rest] of the road, with the chargers that are left. */
        private fun replan(rest: List<Spot2>, chargers: Map<Int, Int>) {
            event("replan")
            plan = plan(listOf(here) + rest, chargers.values.map { it + 1 }, percent, null, stays)
            tracker = TripTracker(plan, tracker.correction)
            stopOf = chargers.keys.withIndex().associate { (i, charger) -> charger to i + 1 }
            charged.clear()
            expected = Double.MAX_VALUE
            along = 0.0
            changes = kmDriven
        }

        private fun something() {
            if (tunnels.nextInt(12) == 0) { frozen = here; frozenUntil = utc + tunnels.nextInt(130, 290); event("frozen GPS"); changes = kmDriven }
            when (random.nextInt(14)) {
                0 -> noGps(random.nextDouble(20.0, 900.0))
                1 -> noValues(random.nextDouble(20.0, 1_200.0))
                2 -> { event("wait on the road"); stand(random.nextInt(10, 240)) }
                3 -> restart(knows = random.nextBoolean())
                4 -> { event("speedTold"); speedTold = !speedTold }
            }
        }

        /** Along the road from one of its places to another, forwards or back, in some pieces with an event now and then. */
        private fun follow(from: Int, to: Int, events: Boolean = true) {
            for (i in if (from < to) from + 1..to else from - 1 downTo to) {
                val (a, b) = here to shape.road[i]
                val sea = shape.ferry != null && min(i, if (from < to) i - 1 else i + 1) == shape.ferry.first
                val pieces = max(1, (a.to(b) / 4).toInt())
                for (k in 1..pieces) {
                    drive(Spot2(a.east + (b.east - a.east) * k / pieces, a.north + (b.north - a.north) * k / pieces), if (sea) 20.0 else if (a.to(b) < 1.5) 40.0 else 85.0, sea)
                    if (events && !sea) something()
                }
            }
        }

        /** Some km along the road out from the fork, and back to it. */
        private fun ahead(from: Int, km: Double, back: Boolean) {
            val (a, b) = shape.road[from] to shape.road[from + 1]
            val part = min(1.0, km / a.to(b))
            drive(Spot2(a.east + (b.east - a.east) * part, a.north + (b.north - a.north) * part), 70.0)
            if (back) drive(a, 50.0)
        }

        private fun atCharger(n: Int) {
            val charger = shape.chargers[n]
            val need = random.nextInt(10)
            reached += n
            when {
                need < 2 -> { event("wait at the charger"); noneOrGap(); stand(random.nextInt(30, 1_200), atCharger = true) }
                need == 2 -> event("touch and go")
                else -> {
                    val kind = random.nextInt(4)
                    val minutes = if (kind == 2) random.nextInt(40, 90) else random.nextInt(12, 35)
                    val rate = if (kind == 2) random.nextDouble(0.25, 0.5) else random.nextDouble(1.2, 2.5)
                    event("charge ${listOf("seen", "isCharging", "slow", "silent")[kind]} $minutes min")
                    counts.charges++
                    if (kind == 3) { valuesFrom = utc; valuesUntil = utc + minutes * 60 + random.nextInt(0, 900) }
                    val before = percent
                    val seen = kind != 3 && (kind == 1 || utc !in valuesFrom..valuesUntil)
                    charged[n] = seen
                    if (!seen || utc < gpsUntil || utc < frozenUntil || utc < valuesUntil && kind != 1) hidden += n
                    if (seen && kind != 1) valuesUntil = 0.0
                    stand(minutes * 60, rate, true.takeIf { kind == 1 }, atCharger = true)
                    val state = tracker.status().visits[stopOf[n]]
                    if (seen && percent - before >= 7 && utc > gpsUntil && gpsUntil < utc - minutes * 60 && frozenUntil < utc - minutes * 60 && state != StopVisit.CHARGED) fail("RULE B: a charge of %.0f points with values is $state".format(percent - before))
                    if (state == StopVisit.CHARGED) counts.seenCharges++ else if (percent - before < 7) hidden += n
                }
            }
            if (stays) {
                event("stay after it")
                if (shopper.nextInt(3) == 0) noValues(shopper.nextDouble(100.0, 9_000.0))
                stand(shopper.nextInt(1_200, 7_200), atCharger = true)
            }
            changes = kmDriven
            check(here == shape.road[charger])
        }

        private fun noneOrGap() { if (random.nextInt(4) == 0) noValues(random.nextDouble(100.0, 1_500.0)) }

        fun run() {
            var place = 0
            sample(0.0)
            for ((n, charger) in shape.chargers.withIndex()) {
                val (into, out) = shape.forks[n]!!
                follow(place, into)
                if (random.nextInt(12) == 0) replan(shape.road.drop(into + 1), (n..shape.chargers.lastIndex).associateWith { shape.chargers[it] - into - 1 })
                when (random.nextInt(8)) {
                    0 -> { event("miss and back"); beyond += n; ahead(out, random.nextDouble(0.2, 1.8), back = true); changes = kmDriven }
                    1 -> { event("gone"); beyond += n; changes = kmDriven; place = out; here = shape.road[out]; continue }
                    2 -> { event("turn round"); val a = here; val b = shape.road[into - 1]; val part = min(0.9, random.nextDouble(0.5, 3.0) / a.to(b)); drive(Spot2(a.east + (b.east - a.east) * part, a.north + (b.north - a.north) * part), 60.0); drive(a, 60.0); changes = kmDriven }
                }
                follow(into, charger, events = false)
                atCharger(n)
                beyond += n
                follow(charger, out, events = false)
                place = out
            }
            // Far enough from the last charger and the last event, nothing may be open any more.
            follow(place, shape.road.lastIndex - 1)
            val (a, b) = here to shape.road.last()
            val rest = a.to(b)
            fun part(km: Double) = Spot2(a.east + (b.east - a.east) * km / rest, a.north + (b.north - a.north) * km / rest)
            val quiet = 8.0
            var km = 0.0
            while (km < rest - quiet) {
                km = min(rest - quiet, km + 4)
                drive(part(km), 85.0)
                something()
            }
            if (random.nextInt(10) == 0) replan(listOf(b), emptyMap())
            gpsUntil = min(gpsUntil, utc)
            frozenUntil = min(frozenUntil, utc)
            valuesUntil = min(valuesUntil, utc)
            drive(part(rest - 1), 85.0)
            settled()
        }

        private fun settled() {
            if (blind) return
            counts.ended++
            val status = tracker.status()
            for ((n, stop) in stopOf) {
                val state = status.visits[stop]
                val fits = when {
                    state == StopVisit.OPEN -> false
                    n in charged -> state == StopVisit.CHARGED || n in hidden && state == StopVisit.UNSURE
                    else -> state != StopVisit.CHARGED
                }
                if (!fits) fail("STUCK: stop $stop is $state, charged ${charged[n]}, hidden ${n in hidden}")
            }
        }
    }

    @Test
    fun `no drive breaks a rule of the charge stops`() {
        val counts = Counts()
        val (from, to) = (System.getProperty("drives") ?: "1..300").split("..").let { it.first().toInt() to it.last().toInt() }
        val broken = mutableListOf<String>()
        for (seed in from..to) {
            try {
                Drive(seed, counts).run()
            } catch (e: Broken) {
                broken += "seed $seed: ${e.message}"
            }
        }
        println("RANDOM drives $from to $to, ${counts.samples} samples, ${counts.charges} charges, ${counts.seenCharges} of them seen, checked at the end ${counts.ended}, samples that need a warning ${counts.needed}, false low ${counts.falseLow}, asked ${counts.asked}, events ${counts.events}, broken ${broken.size}")
        broken.groupingBy { it.substringAfter(": ").substringBefore(" |").replace(Regex("[-0-9.\\[\\], ]+"), " ") }.eachCount().forEach { println("RANDOM $it") }
        broken.take(25).forEach { println("RANDOM $it") }
        assertTrue(broken.isEmpty(), "${broken.size} of ${to - from + 1} drives. ${broken.firstOrNull()}")
    }
}
