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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import yabrp.shared.live.old091.TripTracker as OldTracker

private const val WH_PER_KM = 150.0
private const val MINIMUM = 10.0
private const val PER_KM = 2

/** A warning may come this many seconds after everybody could know it. At 85 km/h that is 900 m. */
private const val GRACE_S = 40

/** The same when the car leaves a charger, where a new warning waits. */
private const val GRACE_AFTER_CHARGER_S = 15

/** The learned consumption may be this far outside of the plan and the real car. A dashboard with whole numbers alone makes 0.15 on 10 km. */
private const val LEARN_WRONG = 0.2

/** No true low warning may ever be later: 10 minutes from the arrival at a charge stop and [GRACE_S]. */
private const val LATEST_S = 600 + GRACE_S

/** False warnings for each 1,000 km. The tracker had about 0.08. */
private const val MOST_FALSE = 0.25

/** A place on the made-up map, in km. */
private data class Spot2(val east: Double, val north: Double) {
    /** With the real width of a degree here, so that the drawn line is as long as the road. */
    fun latLon() = at(north).let { LatLon(it.lat, it.lon + east / 111.195 / cos(it.lat * PI / 180)) }
    fun to(other: Spot2) = hypot(east - other.east, north - other.north)
}

/** A road as a list of places, with the places in it where the car charges. [forks] are where the road in leaves the road out of each charger. */
private class Shape(val name: String, val road: List<Spot2>, val chargers: List<Int>, val forks: List<Pair<Int, Int>?>, val ferry: IntRange? = null)

/**
 * Drives with made-up events against the rules of the charge stops, and not against examples. The truth comes only from the simulated car
 * and its road, never from the tracker: where the car is, what is in its battery, what it uses and where it charged. After each sample the
 * test looks whether the tracker says something that cannot be true. `-Pdrives=1..20000` runs more of them, `-Pdrives=7,42` these, and `-Pdrives=42` a single one with its trace.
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
            // After a missed exit: on to the next one, and back on the other side of the same road, past the place where the plan began.
            7 -> Shape("way back", line(0.0 to 0.0, 0.0 to c - 10, -0.055 to c - 10, -0.055 to -3.0, -0.055 - side to -3.0, -0.055 to -3.0, -0.055 to -25.0), listOf(4), listOf(3 to 5))
            // The way to it costs as much as many km of the trip, for who drives past it.
            8 -> random.nextDouble(2.0, 8.0).let { far -> Shape("far charger", line(0.0 to 0.0, 0.0 to c, far to c, 0.0 to c, 0.0 to 45.0), listOf(2), listOf(1 to 3)) }
            else -> Shape("ferry", line(0.0 to 0.0, 0.0 to 5.0, 0.0 to 9.0, 0.0 to c, side to c, 0.0 to c, 0.0 to 45.0), listOf(4), listOf(3 to 5), 1..2)
        }
    }

    /** A plan over [road], from [percent]. It leaves each charger with 70%. */
    private fun plan(road: List<Spot2>, chargers: List<Int>, percent: Double, ferry: IntRange?, stays: Boolean = false, minutes: Double = 25.0, heightM: (Spot2) -> Double = { 0.0 }): Plan {
        val km = road.zipWithNext { a, b -> a.to(b) }.runningFold(0.0, Double::plus)
        val pieces = max(1, (km.last() * PER_KM).roundToInt())
        fun sea(i: Int) = ferry != null && (i + 0.5) / PER_KM in km[ferry.first]..km[ferry.last]
        // As long as the road, or the stops are beside their place on it.
        val metres = List(pieces) { (km.last() * 1000 * (it + 1) / pieces).roundToInt() - (km.last() * 1000 * it / pieces).roundToInt() }
        fun place(at: Double): Spot2 {
            val i = km.indexOfLast { it <= at }.coerceIn(0, road.lastIndex - 1)
            val part = ((at - km[i]) / max(1e-9, km[i + 1] - km[i])).coerceIn(0.0, 1.0)
            return Spot2(road[i].east + (road[i + 1].east - road[i].east) * part, road[i].north + (road[i + 1].north - road[i].north) * part)
        }
        val hills = List(pieces) { if (sea(it)) 0 else climbWh(heightM(place(km.last() * it / pieces)), heightM(place(km.last() * (it + 1) / pieces))).roundToInt() }
        val profile = EnergyProfile(
            BATTERY_WH, MINIMUM, metres, metres, List(pieces) { if (sea(it)) 90 else 20 }, List(pieces) { if (sea(it)) 0 else 40 }, List(pieces) { if (sea(it)) 0 else 25 },
            hills, List(pieces) { if (sea(it)) 0 else 10 }, List(pieces + 1) { 0 },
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
                arrivalPercent = now, departurePercent = full.takeIf { !end }, chargeMinutes = if (end) 0.0 else minutes, minimumPercent = MINIMUM, ferries = listOfNotNull(sea),
            )
            battery += BatteryPoint(km[i] * 1000, now)
            if (!end) battery += BatteryPoint(km[i] * 1000 + 1, full).also { now = full }
            last = km[i]
        }
        return Plan(PlanStatus.OK, stops = stops, polyline = encodePolyline(road.map { it.latLon() }), battery = battery, profile = profile)
    }

    /** Wh for a part of the road from one height to another. */
    private fun climbWh(fromM: Double, toM: Double) = (toM - fromM).let { if (it > 0) it * 5 else it * 3 }

    private class Broken(message: String) : Exception(message)

    /** What came out of all drives. */
    private class Counts {
        var samples = 0
        var km = 0.0
        var charges = 0
        var seenCharges = 0
        var ended = 0
        var needed = 0
        var falseLow = 0
        var asked = 0
        var answered = 0
        val events = sortedMapOf<String, Int>()

        /** How many warnings came so many seconds after the car left a charger. */
        val afterCharger = sortedMapOf<Int, Int>()
    }

    /** What the test knows about a charger, from the car alone. */
    private enum class Truth {
        /** The car has not been there. */
        AHEAD,

        /** It was near or drives past, so a tracker may still aim at it or not. */
        EITHER,

        /** It stood there and was seen, or it is far behind. */
        DONE,
    }

    private inner class Drive(private val seed: Int, private val counts: Counts, private val trace: Boolean = false, private val few: Boolean = false,
        /** Nobody reads the battery of the car. It is typed at the start, and perhaps later. */
        private val silent: Boolean = false,
        /** Climbs and descents of 300 to 700 m, and a phone that often repeats its position on them. Only the battery and the charge stops count here. */
        private val hilly: Boolean = false,
    ) {
        private val land = Random(seed + 7_000_000)

        /** The dongle is not silent for ever, but often and long. */
        private val returns = silent && seed % 3 == 0

        /** Seconds without a new position: a tunnel, a garage, or a phone that sleeps. */
        private fun anyGap() = listOf(land.nextDouble(10.0, 90.0), land.nextDouble(60.0, 600.0), land.nextDouble(600.0, 5_000.0)).random(land)
        private val slopes = List(3) { Triple(land.nextDouble(1.0, 35.0), land.nextDouble(3.0, 8.0), land.nextDouble(-700.0, 700.0)) }
        private fun heightM(at: Spot2) = if (!hilly) 0.0 else 1_500 + slopes.sumOf { (from, km, climb) -> ((at.north - from) / km).coerceIn(0.0, 1.0) * climb }

        private val random = Random(seed)
        private val noiseless = Random(seed + 3_000_000)
        private val shape = random.nextInt(7).let { shape(if (silent && seed % 2 == 0) 8 else if (Random(seed + 2_000_000).nextInt(8) == 0) 7 else it, random) }

        /** The plan starts where the car is some seconds after the question. */
        private val lead = if (shape.name == "way back") noiseless.nextDouble(-0.3, 0.9).coerceAtLeast(0.0) else 0.0

        /** The user stays at the charger for hours, to shop, and charges for a part of that or not at all. */
        private val shopper = Random(-seed)
        private val stays = shopper.nextInt(4) == 0
        private val planned = listOf(30.0, 60.0, 90.0).random(Random(seed + 5_000_000))
        private val noise = Random(seed + 1_000_000)
        private var plan = plan(shape.road, shape.chargers, random.nextDouble(20.0, 45.0).let { if (hilly) it + 40 else max(it, 22.0) }, shape.ferry, stays, planned, ::heightM)
        private var tracker = TripTracker(plan).also(::follow)
        private var old = OldTracker(plan)

        /** Where the last part of the way ended for the tracker. */
        private var wayM = 0.0
        private var lost: String? = null

        /** Each part of the road is taken once, or has a name. So each one begins where the last one ended. */
        private fun follow(new: TripTracker) {
            wayM = 0.0
            new.onWay = { what, from, to, wh ->
                if (trace) println("RANDOM WAY %s from %.0f to %.0f takes %.0f Wh, car %.2f km %.1f%%".format(what, from, to, wh, kmDriven, percent))
                if (abs(from - wayM) > 0.01) lost = "$what from $from, and the last part ended at $wayM"
                // A gentle descent can give back all that the road takes.
                val free = what in listOf(TripTracker.Taken.SAME_PLACE, TripTracker.Taken.TOLD) || hilly && what == TripTracker.Taken.ROAD
                if (!free && wh == 0.0 && abs(to - from) > 1 && shape.ferry == null) lost = "$what from $from to $to takes $wh Wh"
                wayM = to
            }
        }

        /** Of all that the driver types and answers. */
        private fun tell(sample: LiveSample) {
            tracker.add(sample)
            old.add(sample)
        }
        private val factor = if (random.nextInt(3) == 0) 1.0 else random.nextDouble(0.7, 1.3)

        /** Sometimes the car has less than the plan thinks. */
        private var percent = plan.stops.first().departurePercent!! - if (random.nextInt(3) == 0) random.nextDouble(0.0, 14.0) else 0.0
        private val start = percent
        private var utc = 1e6
        private var here = shape.road.first().let { it.copy(north = it.north - lead) }
        private val log = mutableListOf<String>()

        // ---- What the tracker gets to see

        private var noGpsUntil = 0.0

        /** The phone repeats its last position while the car drives on, as in a tunnel. */
        private var frozenUntil = 0.0
        private var frozen = here
        private var noValuesUntil = 0.0
            set(value) {
                // Once it is silent, it stays silent.
                field = max(field, if (silent && !returns && value > 0) Double.MAX_VALUE else value)
            }
        private var speedTold = random.nextBoolean()

        /** The car tells its battery so many seconds late. */
        private val late = listOf(0, 0, 0, 20, 20, 60).random(noise)
        /** As the phone does it: the position in one sample, and what the dongle reads in another one, in a charge only each 30 or 60 seconds. */
        private val apart = noise.nextBoolean()
        private val dongleS = if (apart) listOf(5, 30, 60).random(noise) else 5
        private var charges = false

        /** The car has said "charging" or "parked", so it also says when that ends. */
        private var tellsFlags = false
        private var saysChargesUtc = -1e9
        /** The stop of the low warning while the car drove last. */
        private var lowOnTheWay: Int? = null
        private var nonsense = false
        private var spike = false
        private var speedKnownBefore = false
        private var givenBefore = 0.0
        private var inQueues = 0.0
        private var heatedUnseen = 0.0

        /** Back and forth on the road of the plan without a value. No tracker counts that. */
        private var kmBackUnseen = 0.0
        /** Without a position since the last value. */
        private var kmHidden = 0.0

        /** Back and forth while the phone told no new position. */
        private var kmBackHidden = 0.0

        /** A car that stands and tells no speed looks like a phone that repeats its position. */
        private var stoodLong = false
        private val cameNear = mutableSetOf<Int>()
        private var restarted = false

        /** It stood at the charger itself, and not in a queue beside the next one. */
        private val stoodThere = mutableSetOf<Int>()
        private var speedKnownNow = false
        private var goesBack = false
        private val net = Random(seed + 4_000_000)
        private val typing = Random(seed + 6_000_000)
        private var server = TripTracker(plan)
        private var serverPlan = plan
        private var syncAt = 0.0
        private val unsent = mutableListOf<LiveSample>()
        private val told = ArrayDeque<Double>()

        /** The car or the app repeats what it knew last, until it is read again. */
        private var oldValue: Double? = null

        /** "Parked" or "charging" while the car drives. Only with a speed can anybody know better. */
        private var lie = 0

        // ---- The truth about the road

        /** The next place of the road, and for a car that has passed the charger [behind] how it gets back to it. */
        private var next = 0
        private var behind: Int? = null
        private val truth = shape.chargers.indices.associateWithTo(mutableMapOf()) { Truth.AHEAD }
        private val charged = mutableMapOf<Int, Double>()

        /** For these a tracker may not know that the car charged, or may think of the charger beside it. */
        private val hidden = mutableSetOf<Int>()
        private val mixedUp = mutableSetOf<Int>()
        private val noPlace = mutableSetOf<Int>()
        private val seenThere = mutableSetOf<Int>()
        private val beyond = mutableSetOf<Int>()
        private val settledAllowed = mutableSetOf<Int>()
        private var stopOf = shape.chargers.indices.associateWith { it + 1 }

        // ---- What a tracker can have learned by now

        private var knownKm = 0.0
        private var kmWithoutValue = 0.0
        private var kmWithoutPlace = 0.0
        private var valueKnown = true
        private var stoodFor = 0
        private var stoodSeen = 0
        private var valuesInRow = 0

        /** The last true position, and whether this tracker has had one. */
        private var seenUtc = 0.0
        private var seenAt = here
        private var placeKnown = true

        /** The last time that a new warning may wait, and the same while the warning after it is still to come. */
        private var quietUtc = 0.0
        private var leftUtc: Double? = null
        private var missingS = 0
        private var rightInRow = 3
        private var chargedUtc = -1e9

        /** The car stands at a planned charge stop, has told nothing for 2 minutes, and the planned time and 10 minutes are not over. */
        private var silentStay = false
        private var plannedStay = false
        private var oldUtc = 0.0
        private var toldUtc = 0.0
        private val cameUtc = mutableMapOf<Int, Double>()
        private var goodValues = 0
        private var stoodAt = here
        private var kmDriven = 0.0
        private var needSince: Double? = null
        private var falseSince: Double? = null

        /** The tracker is new, or its positions were wrong until now. Then everything it says needs the same time as other news. */
        private var newsAt = 0.0
        private var freshAt = utc
        private var expected = Double.MAX_VALUE
        private var along = 0.0
        private var asks = false
        private var answered = mutableSetOf<Int>()
        private val leftWith = mutableMapOf<Int, Double>()
        private val leftAt = mutableMapOf<Int, Double>()

        private fun event(name: String) {
            log += "%.1f km %s".format(kmDriven, name)
            counts.events.merge(name.substringBefore(' '), 1, Int::plus)
        }

        private fun fail(rule: String): Nothing = throw Broken(
            "$rule | ${shape.name}, factor %.2f, late $late, start %.1f, now %.1f at %.2f/%.2f stood $stoodFor speed $speedTold | $log | truth $truth charged $charged | ${tracker.status().run { "$visits past $pastChargeStop asks ${tracker.unseenCharge} at $distanceM factor ${correction.driving} trust ${correction.trust} arrives ${stops.map { it.arrivalPercent }} expected $expectedPercent battery $batteryPercent off $offRoute ${notices.map { it.kind to it.stopIndex }}" }}"
                .format(factor, start, percent, here.north, here.east),
        )

        private fun sample(kmh: Double, charging: Boolean? = null, parked: Boolean = false) {
            told.addLast(oldValue ?: percent)
            while (told.size > late / 5 + 1) told.removeFirst()
            val gps = utc >= noGpsUntil
            val stuck = utc < frozenUntil
            val dongle = utc >= noValuesUntil
            // What it charged in a silence, or just before it, shows only with the first values after it. Nobody can tell when it was.
            if (dongle && utc - toldUtc > 120 && chargedUtc > toldUtc - 120) chargedUtc = utc
            if (dongle) toldUtc = utc
            val at = stopOf.keys.firstOrNull { kmh == 0.0 && here.to(charger(it)) < 0.01 }
            val speedKnown = speedTold && (gps || !apart)
            // The tracker can know a bit earlier that it is there. An old position without a speed that jumps looks like driving on.
            if (utc < frozenUntil + 10) oldUtc = utc
            plannedStay = at != null && gps && utc - cameUtc.getOrPut(at) { utc } <= planned * 60 && (speedKnown || oldUtc < cameUtc.getValue(at))
            val near = stopOf.keys.firstOrNull { kmh == 0.0 && here.to(charger(it)) < 0.215 }
            silentStay = near != null && utc - toldUtc > 120 && utc - (if (gps) cameUtc.getOrPut(near) { utc } else utc) <= 120 + (planned + 10) * 60
            val value = dongle && (!charges || utc.toInt() % dongleS == 0)
            val place = (if (stuck) frozen else here).latLon()
            fun shake() = random.nextDouble(-10.0, 10.0) / 111_195
            // A dashboard swings between two numbers, and now and then a dongle talks nonsense.
            // The reader drops a value that jumps, so a second one in a row does not come through.
            nonsense = noise.nextInt(250) == 0 && !nonsense
            val shown = if (nonsense) noise.nextInt(101).toDouble() else (told.first() + noise.nextDouble(-0.45, 0.45)).roundToInt().toDouble().coerceIn(0.0, 100.0)
            val lies = lie > 0 && speedKnown && speedKnownBefore && kmh > 10
            speedKnownBefore = speedKnown && kmh > 10
            speedKnownNow = speedKnown
            if (lie > 0) lie--
            // A phone that stands says a wrong speed now and then, but not twice in a row.
            spike = !spike && kmh == 0.0 && (utc - saysChargesUtc <= 60 || stoodSeen >= 135) && noise.nextInt(60) == 0 && utc > frozenUntil + 10
            val position = LiveSample(utc, lat = (place.lat + shake()).takeIf { gps }, lon = (place.lon + shake()).takeIf { gps }, speed = (if (spike) noise.nextDouble(8.0, 15.0) else kmh).takeIf { speedKnown })
            if ((charging == true || parked) && (value || !apart)) tellsFlags = true
            fun flag(on: Boolean) = if (on) 1 else if (tellsFlags) 0 else null
            val car = LiveSample(utc, shown.takeIf { value }, isCharging = flag(lies && lie % 2 == 0 || charging == true), isParked = flag(parked || lies))
            if (kmh > 0) saysChargesUtc = -1e9
            fun send(sample: LiveSample) {
                tell(sample)
                unsent += sample
                // A warning that moves on to another stop is a new one.
                val low = tracker.status().notices.firstOrNull { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }?.stopIndex
                if (low != null && low != lowOnTheWay && silentStay && min(stoodSeen, stoodFor) >= 135 && plannedStay) fail("PLANNED: a new low warning in a planned charge without values")
                // More than 500 m away from an old position, and without a speed, it looks like driving off until the next value.
                if (low != null && low != lowOnTheWay && utc - saysChargesUtc <= 60 && (speedKnown || utc - oldUtc > 60)) fail("MIDDLE: a new low warning while the car says that it charges")
                if (kmh > 0) lowOnTheWay = low
            }
            if (apart) {
                val first = noise.nextBoolean()
                if (first) send(position.copy(utc = utc - 2))
                if (value) send(car)
                if (!first) send(position)
            } else send(car.copy(lat = position.lat, lon = position.lon, speed = position.speed))
            // Nobody plugs in two seconds after driving.
            if (charging == true && (value || !apart) && stoodFor > 5) saysChargesUtc = utc
            counts.samples++
            if (trace && counts.samples % 4 == 0) tracker.status().run {
                println("RANDOM T %.0f s, car %.2f km %.1f%% %.0f km/h, ${"%.3f".format(charger(0).to(here))} km from the charger, told ${"%.3f".format(charger(0).to(if (stuck) frozen else here))}, gps $gps stuck $stuck value ${shown.takeIf { value }} | at %.0f battery %.1f live $batteryLive factor %.2f $visits past $pastChargeStop off $offRoute ${stops.map { (it.arrivalPercent * 10).toInt() / 10.0 }} ${notices.map { it.kind }} ${tracker.unseenCharge}".format(utc - 1e6, kmDriven, percent, kmh, distanceM, batteryPercent, correction.driving))
            }
            // While it charges, a higher value is no surprise, so two of them are enough.
            goodValues = if (charging == true && value && !nonsense) goodValues + 1 else if (charging == true && dongle && !value) goodValues else 0
            tracker.status().batteryPercent.let { if (value && goodValues >= 2 && it < min(givenBefore, told.first()) - 7) fail("LATE: it charges with %.1f, and the tracker says $it".format(told.first())) }
            if (value) givenBefore = told.first()
            val seen = gps && !stuck
            if (seen) kmWithoutPlace = 0.0
            valuesInRow = if (value) valuesInRow + 1 else if (dongle) valuesInRow else 0
            if (value) { kmWithoutValue = 0.0; kmHidden = 0.0; heatedUnseen = 0.0; if (gps) kmBackUnseen = 0.0 }
            // After a silence the tracker believes the first value. When that one is nonsense, it takes three right ones.
            if (value) rightInRow = if (nonsense) 0 else rightInRow + 1
            if (rightInRow < 3) needSince = needSince?.plus(5)
            // One value alone can be nonsense, so a surprise needs three.
            if (valuesInRow >= 3) valueKnown = true
            // Without a speed a few metres look like standing. An old position of the same place is as good as a new one.
            val placed = gps && (!stuck || frozen.to(here) < 0.15)
            if (kmh > 0 && (speedTold || here.to(stoodAt) > 0.12) || !placed) stoodSeen = 0
            if (stoodSeen == 0) stoodAt = here
            if (placed) stoodSeen += 5
            for ((n, state) in truth) {
                if (state == Truth.DONE) continue
                val away = here.to(charger(n))
                // Two minutes within 200 m, or five within 1 km, is a stop there, with the last seconds before it. A repeated position without a speed looks the same.
                val stands = stoodSeen >= 95 && away < 0.22 || stoodSeen >= 275 && away < 1.05 || parked && seen && away < 1.05 || charging == true && away < 1.05
                if (charging == true && value && seen && away < 0.2) seenThere += n
                // With a speed of zero the car stands also while the phone repeats an old position.
                if (seen && speedKnown && stoodFor >= 95 && away < 0.22) {
                    settledAllowed += n
                    truth[n] = Truth.EITHER
                }
                val looks = stuck && (!speedTold || stoodFor >= 95) && frozen.to(charger(n)) < 1.05
                if (stands || looks || !gps && away < 1.05) settledAllowed += n
                if (seen && min(stoodSeen, stoodFor) >= 130 && away < 0.22) seenThere += n
                if (stands || looks || away < 0.05 || !gps && away < 1.05) truth[n] = Truth.EITHER
                if (n in beyond && behindIsOver(n) && seen) truth[n] = Truth.DONE
            }
            check(seen, value, kmh)
            sync()
        }

        /** What the server does with the samples of the phone: they come late and many at once, and it takes over what the phone knows. */
        private fun sync() {
            // Half of the drives, because it takes as long as the phone.
            if (seed % 2 == 0) return unsent.clear()
            if (utc < syncAt) return
            syncAt = utc + if (net.nextInt(8) == 0) net.nextInt(60, 400) else net.nextInt(5, 40)
            if (serverPlan !== plan || net.nextInt(400) == 0) {
                server = TripTracker(plan, known = if (serverPlan === plan) null else emptyMap())
                serverPlan = plan
            }
            val known = tracker.status().visits
            try {
                unsent.forEach(server::add)
                server.take(known)
                server.status()
            } catch (e: RuntimeException) {
                fail("SERVER: ${e::class.simpleName} at ${e.stackTrace.firstOrNull()}")
            }
            unsent.clear()
            if (server.status().visits != known) fail("SERVER: it knows ${server.status().visits}, and the phone $known")
        }

        private fun charger(n: Int) = shape.road[shape.chargers[n]]

        /** The road out has left the road in, and the car is more than 2 km away. Three positions later everybody knows. */
        private fun behindIsOver(n: Int) = here.to(charger(n)) > 2.4 && next > shape.forks[n]!!.second

        // ---- The checks

        private fun check(seen: Boolean, value: Boolean, kmh: Double) {
            val status = tracker.status()
            if (!seen) newsAt = utc
            lost?.let { fail("WAY: $it") }
            if (status.offRoute && utc - newsAt > GRACE_S) fail("OFF: the car is on the road of its plan")
            // No charge without a charge, and one charge is one stop.
            for ((n, stop) in stopOf) {
                val state = status.visits[stop] ?: continue
                if (state == StopVisit.CHARGED && n !in charged && n !in mixedUp) fail("RULE B/C: stop $stop is charged")
                if (state == StopVisit.SKIPPED && n !in beyond) fail("RULE D: stop $stop is skipped, and the car is not past it")
                if (state != StopVisit.OPEN && n !in beyond && n !in settledAllowed && n !in charged) fail("RULE E: stop $stop is $state, and the car was not there")
            }
            if (kmDriven < lead && status.distanceM > 300) fail("BEGIN: the car is before the start, and the tracker puts it at ${status.distanceM}")
            if (tracker.unseenCharge != null && !asks) question()
            asks = tracker.unseenCharge != null
            // What it learns lies between the plan and the real car.
            val learned = status.correction.driving
            // Typed values are whole numbers. The heating of a queue between two of them is unseen, and a part of it counts as driving.
            val wrong = LEARN_WRONG + late / 60 * 0.05 + if (silent) 0.1 else 0.0
            // An empty car does not drive on, and only this one does.
            if (percent > 0 && !(silent && inQueues > 0) && (learned < min(1.0, factor) - wrong || learned > max(1.0, factor) + wrong)) fail("LEARN: the car uses %.2f, and the tracker says %.2f".format(factor, learned))
            if (charged.isEmpty() && mixedUp.isEmpty() && status.distanceM >= along - 1 && status.expectedPercent > expected + 0.2) fail("RULE A: the expected battery rises from $expected without a charge")
            expected = status.expectedPercent
            along = status.distanceM
            // The battery is what the car really drove, and not what the plan has between two places. Off by the consumption that nobody knows.
            // One wrong value can be taken: near the right one, or at a charger after a silence, where a charge explains it. Three right ones repair it.
            if (silent && seen && valueKnown && placeKnown && rightInRow >= 3 && charged.isEmpty() && mixedUp.isEmpty() && utc - newsAt > GRACE_S) {
                // What the forecasts and warnings count with. The screen shows a typed value for two minutes as it is.
                val off = max(0.0, tracker.percentAt(status.distanceM)) - percent
                val unknown = 2.5 + kmWithoutValue * WH_PER_KM / 320 * (abs(factor - 1) + 0.1) + heatedUnseen
                // Too much strands people. Too little is right when nobody saw where the car was, because it can have driven the detour.
                // The tracker of version 0.9.1 with the same samples. Where the new one has more, the car must have it too.
                val more = tracker.percentAt(status.distanceM) - old.percentAt(old.distanceM)
                if (more > 1 && off > unknown - (if (hilly) 0.0 else 1.0) + kmBackHidden * 0.94 * if (hilly) 3 else 1) fail("OLD: %.1f points more than 0.9.1 had, and %.1f more than the car".format(more, off))
                if (off > unknown + kmBackHidden * WH_PER_KM / 320 * factor * if (hilly) 3 else 1) fail("ENERGY: the tracker has %.1f points more than the car".format(off))
                if (-off > unknown + kmBackUnseen * 0.94 + (if (hilly) 9.0 else 0.0) + if (kmHidden > 0 || stoodLong) 16.0 else 0.0) fail("ENERGY: the tracker has %.1f points less than the car".format(-off))
            }
            for ((n, stop) in stopOf) {
                val left = tracker.hasLeft(stop)
                if (here.to(charger(n)) < 0.25 || frozen.to(charger(n)) < 0.25) cameNear += n
                if (left && n !in cameNear && n !in beyond) fail("LEFT: the car was not at stop $stop")
                // A wrong speed comes alone, so it takes two.
                if (left && kmh == 0.0 && min(stoodSeen, stoodFor) >= 135 && speedKnownNow && here.to(charger(n)) < 0.01) fail("LEFT: the car stands at stop $stop")
                if (!left && n in stoodThere && n in beyond && !restarted && seen && here.to(charger(n)) in 0.25..5.0 && kmh > 10) fail("LEFT: the car has left stop $stop, and the tracker does not know it")
            }
            // Its truth is a flat road.
            if (!hilly) low(tracker.status(), seen, value, kmh)
        }

        /** Where the driver can want to go now: the next charger where he was not, and what comes after it when that is not sure. */
        private fun goals(standing: Boolean = false): List<Double> {
            val goals = mutableListOf<Double>()
            for (n in shape.chargers.indices) {
                if (truth[n] == Truth.DONE || n !in stopOf || standing && n in seenThere) continue
                goals += metresTo(shape.chargers[n], n)
                if (truth[n] == Truth.AHEAD) return goals
            }
            return goals + metresTo(shape.road.lastIndex, null)
        }

        /** Km of road that need energy, from here to a place of the road. */
        private fun metresTo(goal: Int, n: Int?): Double {
            fun sum(from: Int, to: Int) = (from until to).sumOf { if (shape.ferry != null && it in shape.ferry && it + 1 in shape.ferry) 0.0 else shape.road[it].to(shape.road[it + 1]) }
            if (n != null && next > goal) return shape.forks[n]!!.let { (into, out) -> (if (next == out) 0.0 else here.to(shape.road[out])) + sum(into, goal) }
            val atSea = shape.ferry != null && next == shape.ferry.last && here.north > shape.road[shape.ferry.first].north
            return (if (atSea) 0.0 else here.to(shape.road[next])) + sum(next, goal)
        }

        private fun low(status: LiveStatus, seen: Boolean, value: Boolean, kmh: Double) {
            val on = status.notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }
            if (status.onFerry || status.offRoute) return
            if (utc - freshAt < 10) { needSince = null; falseSince = null }
            val arrivals = goals().map { percent - it * WH_PER_KM * factor / 320 to it }
            // What an honest tracker cannot know: half a point of rounding, the values that are late, the road since the last value, and a
            // consumption that it has not learned yet. The design adds 0.05 points a km while it waits for a sure estimate.
            val sure = min(1.0, knownKm / 25)
            fun unsure(km: Double) = 1.5 + heatedUnseen + kmBackUnseen * 0.47 * factor + abs(told.first() - percent) + kmWithoutValue * 0.47 * 0.35 + km * 0.05 + (1 - sure) * km * WH_PER_KM * abs(factor - 1) / 320
            // Past the charger and without a position, nobody knows how far the way back is by now.
            var lost = if (truth.any { (n, state) -> state == Truth.EITHER && n in beyond }) kmWithoutPlace else 0.0
            // And where the road out is the road in, a tracker can think that the car is still on its way there.
            for ((n, state) in truth) if (state == Truth.EITHER && next > shape.chargers[n] || goesBack && state != Truth.DONE) lost = max(lost, metresTo(shape.chargers[n], n) - here.to(charger(n)))
            val need = arrivals.all { (arrives, km) -> arrives < MINIMUM - unsure(km) - lost }
            // Without a position nobody knows how far it is, and then the tracker is careful. A charge that nobody saw is not in its battery.
            val fine = valueKnown && arrivals.all { (arrives, km) -> arrives > MINIMUM + 5 + unsure(km) + kmWithoutPlace * 0.47 }
            // The only exception: the car stands at a charger now, and then a new warning waits.
            fun atCharger(place: Spot2) = truth.any { (n, state) -> place.to(charger(n)).let { state != Truth.AHEAD && it < 0.25 || state == Truth.EITHER && it < 1.05 } }
            if (seen) { seenUtc = utc; seenAt = here; placeKnown = true }
            // Without a speed, an old position looks the same, and so does no position for a minute.
            val noSpeed = !speedTold || apart
            val old = !speedTold && utc < frozenUntil && truth.keys.any { frozen.to(charger(it)) < 1.05 }
            val quiet = kmh == 0.0 && atCharger(here) || old || noSpeed && utc < noGpsUntil && utc - seenUtc <= 60 && atCharger(seenAt)
            // Everything else was known all the time, so after it there is less time for the warning.
            if (quiet) { quietUtc = utc; needSince = null }
            if (need && valueKnown && placeKnown && !quiet && (value || seen)) {
                counts.needed++
                val left = utc - quietUtc <= 5
                val since = needSince ?: (if (left) utc - GRACE_S + GRACE_AFTER_CHARGER_S else utc).also { needSince = it; leftUtc = if (left) quietUtc else null }
                if (on) leftUtc?.let {
                    counts.afterCharger.merge((utc - it).toInt(), 1, Int::plus)
                    if (few) println("RANDOM LEFT seed $seed: the warning comes %.0f s after the tracker may be quiet, at %.1f km".format(utc - it, kmDriven))
                    leftUtc = null
                }
                if (on) needSince = utc
                if (!on && utc - since > GRACE_S) fail("LOW: no warning, but it arrives with %s".format(arrivals.map { "%.1f".format(it.first) }) + " | %.0f s after it may be quiet, %.0f s after the last position, needed for %.0f s, apart $apart, battery told ${told.first()}".format(utc - quietUtc, utc - seenUtc, utc - since))
            } else needSince = null
            // The hard rule: wherever the car is, a true warning is never later than this, but for a charge that gives points. The charger
            // where it was seen is no goal any more, also while it still stands there.
            if (charges) chargedUtc = utc
            val hard = goals(standing = true).all { (percent - it * WH_PER_KM * factor / 320) < MINIMUM - unsure(it) - lost }
            // What nobody can know only stops the clock. After a charge there is one more limit, from its end and not on top.
            if (!hard || on) missingS = 0 else if (!silentStay && valueKnown && placeKnown && rightInRow >= 3 && (seen || value) && (speedTold || utc >= frozenUntil)) missingS += 5
            if (missingS > LATEST_S && utc - chargedUtc > 660 + late) fail("LATEST: a true low warning is missing for $missingS s")
            if (on && fine) {
                val since = falseSince ?: utc.also { falseSince = it }
                if (utc - since == GRACE_S + 5.0) {
                    counts.falseLow++
                    if (counts.falseLow <= 15) println("RANDOM LOW seed $seed arrives ${arrivals.map { "%.1f".format(it.first) }} | ${shape.name}, factor %.2f of %.2f, late $late, %.1f km | $log | ${status.visits} ${status.notices.map { it.kind to it.percent }} at ${status.distanceM} battery ${status.batteryPercent} of %.1f".format(factor, status.correction.driving, kmDriven, percent))
                }
            } else falseSince = null
        }

        /** The app asks whether it charged. Most drivers answer, and they tell the truth. */
        private fun question() {
            counts.asked++
            val n = stopOf.entries.first { it.value == tracker.unseenCharge }.key
            // Nobody answers this while it charges there.
            if (n in charged && n !in leftWith) return
            if (!answered.add(n)) fail("ASKS: twice about the same stop")
            if (noise.nextInt(4) == 0) return
            counts.answered++
            val real = charged[n]
            if (real == null) {
                event("answer no")
                tracker.answer(charged = false)
                old.answer(charged = false)
            } else {
                event("answer yes")
                val now = tracker.afterCharge(leftWith.getValue(n))
                val used = (kmDriven - leftAt.getValue(n)) * 0.47 * abs(factor - 1) + inQueues + heatedUnseen
                if (abs(now - percent) > 2.5 + used + kmWithoutValue * 0.47 * 0.4 + kmWithoutPlace * 0.7) fail("ASKS: after the answer it has $now")
                tracker.answer(charged = true)
                old.answer(charged = true)
                tell(LiveSample(utc, now, source = "manual"))
                valueKnown = true
            }
            if (tracker.unseenCharge != null) fail("ASKS: it still asks after the answer")
        }

        // ---- What the car does

        private fun drive(to: Spot2, kmh: Double, sea: Boolean = false) {
            stoodFor = 0
            val km = here.to(to)
            val count = max(1, (km / (kmh / 720)).toInt())
            val from = here
            for (i in 1..count) {
                val height = heightM(here)
                here = Spot2(from.east + (to.east - from.east) * i / count, from.north + (to.north - from.north) * i / count)
                utc += 5
                if (!sea) {
                    percent = (percent - km / count * WH_PER_KM * factor / 320 - climbWh(height, heightM(here)) / 320).let { if (hilly) min(it, 100.0) else it }.coerceAtLeast(0.0)
                    kmDriven += km / count
                    counts.km += km / count
                    val gps = utc >= noGpsUntil && utc >= frozenUntil
                    if (!gps) kmWithoutPlace += km / count
                    if (!gps) kmHidden += km / count
                    if (!gps && goesBack) kmBackHidden += km / count
                    if ((utc < noValuesUntil || !gps) && goesBack) kmBackUnseen += km / count
                    if (utc < noValuesUntil) kmWithoutValue += km / count else if (gps) knownKm += km / count
                }
                sample(if (sea) 0.0 else kmh)
            }
        }

        private fun stand(seconds: Int, pointsPerMinute: Double = 0.0, charging: Boolean? = null, parked: Boolean = false) {
            repeat(seconds / 5) {
                utc += 5
                stoodFor += 5
                if (stoodFor > 60) stoodLong = true
                percent = (percent + pointsPerMinute / 12).coerceIn(0.0, 97.0)
                heatedUnseen += max(0.0, -pointsPerMinute / 12)
                if (pointsPerMinute > 0 && utc < noValuesUntil) valueKnown = false
                sample(0.0, charging, parked)
            }
        }

        private fun noValues(seconds: Double) {
            noValuesUntil = utc + seconds
            event("noValues ${seconds.roundToInt()} s")
        }

        private fun restart(knows: Boolean) {
            event("restart knows=$knows")
            restarted = true
            val before = tracker
            tracker = TripTracker(plan, if (knows) before.correction else plan.correction, if (knows) before.status().visits else null).also(::follow)
            old = OldTracker(plan, if (knows) old.correction else plan.correction, if (knows) old.status().visits else null)
            // Without the states it cannot know about the charges so far.
            if (!knows) {
                hidden += charged.keys
                seenThere.clear()
                truth.keys.filter { truth[it] == Truth.DONE && !behindIsOver(it) }.forEach { truth[it] = Truth.EITHER }
                truth.keys.filter { truth[it] == Truth.EITHER || it in beyond }.forEach { settledAllowed += it }
                knownKm = 0.0
                // The phone comes back and tells the server what it knows.
                if (noise.nextInt(3) == 0) {
                    event("take")
                    tracker.take(before.status().visits)
                    old.take(before.status().visits)
                }
            }
            // It has only the guess of the plan until the car tells its battery.
            valueKnown = false
            valuesInRow = 0
            freshAt = utc
            lowOnTheWay = null
            speedKnownBefore = false
            newsAt = utc
            asks = false
            placeKnown = false
            answered.clear()
            expected = Double.MAX_VALUE
            along = 0.0
        }

        /** A new plan from here over the [rest] of the road, with the chargers that are left. */
        private fun replan(rest: List<Spot2>, chargers: Map<Int, Int>) {
            event("replan")
            missingS = 0
            seenThere.clear()
            plan = plan(listOf(here) + rest, chargers.values.map { it + 1 }, percent, null, stays, planned, ::heightM)
            tracker = TripTracker(plan, tracker.correction).also(::follow)
            old = OldTracker(plan, tracker.correction)
            stopOf = chargers.keys.withIndex().associate { (i, charger) -> charger to i + 1 }
            asks = false
            answered.clear()
            valueKnown = true
            freshAt = utc
            lowOnTheWay = null
            speedKnownBefore = false
            newsAt = utc
            expected = Double.MAX_VALUE
            along = 0.0
        }

        private fun something() {
            if (silent && land.nextInt(6) == 0) anyGap().let {
                if (land.nextBoolean()) { frozen = here; frozenUntil = utc + it; event("frozen for ${it.roundToInt()} s") } else { noGpsUntil = utc + it; event("noGps for ${it.roundToInt()} s") }
            }
            if (returns && land.nextInt(5) == 0) noValues(land.nextDouble(60.0, 3_000.0))
            // Where the road runs beside itself, nobody can tell the two sides after a time without a position.
            when (random.nextInt(18).let { if (hilly && land.nextInt(4) == 0) 5 else it }.let { if (shape.name == "way back" && next <= 3 && it in listOf(0, 3, 5)) 17 else it }) {
                0 -> random.nextDouble(20.0, 900.0).let { noGpsUntil = utc + it; event("noGps ${it.roundToInt()} s") }
                1 -> noValues(random.nextDouble(20.0, 1_200.0))
                2 -> { event("wait on the road"); stand(random.nextInt(10, 240)) }
                3 -> restart(knows = random.nextBoolean())
                4 -> { event("speedTold"); speedTold = !speedTold }
                5 -> { frozen = here; frozenUntil = utc + random.nextInt(60, 400); event("frozen GPS ${(frozenUntil - utc).toInt()} s") }
                6 -> { event("lying flags"); lie = random.nextInt(3, 60) }
                7 -> if (utc < noValuesUntil) { event("typed"); tell(LiveSample(utc, percent.roundToInt().toDouble(), source = "manual")); kmWithoutValue = 0.0; valueKnown = true }
            }
        }

        private fun toward(to: Spot2, km: Double) = here.let { a -> min(1.0, km / max(1e-9, a.to(to))).let { Spot2(a.east + (to.east - a.east) * it, a.north + (to.north - a.north) * it) } }

        /** On along the road to one of its places, with an event now and then. */
        private fun follow(to: Int) {
            for (i in next..to) {
                next = i
                val goal = shape.road[i]
                val sea = shape.ferry != null && i == shape.ferry.last
                val near = shape.chargers.any { goal.to(shape.road[it]) < 1.0 } && here.to(goal) < 1.5
                while (here.to(goal) > 1e-6) {
                    drive(toward(goal, if (near) 0.25 else 3.0), if (sea) 20.0 else if (near) 40.0 else 85.0, sea)
                    if (!sea && random.nextInt(if (near) 6 else 1) == 0) something()
                }
            }
            next = min(to + 1, shape.road.lastIndex)
        }

        private fun atCharger(n: Int) {
            settledAllowed += n
            truth[n] = Truth.EITHER
            // After a charge at the stop before it, only through this one, or a wait while the values of the first one arrive.
            val after = if (n - 1 in charged) noise.nextInt(4) else 3
            when (val need = if (after == 0) 2 else random.nextInt(10)) {
                0, 1 -> {
                    event("wait at the charger")
                    if (random.nextInt(4) == 0) noValues(random.nextDouble(100.0, 1_500.0))
                    stand(random.nextInt(30, 1_200), parked = random.nextInt(4) == 0 && !silent)
                }
                2 -> event("touch and go")
                in 3..9 if after == 1 -> {
                    event("wait at the charger after another one")
                    if (utc < noValuesUntil) noValuesUntil = utc + noise.nextInt(150, 400)
                    stand(noise.nextInt(500, 900))
                }
                else -> charge(n, need)
            }
            if (stays) {
                event("stay after it")
                if (shopper.nextInt(3) == 0) noValues(shopper.nextDouble(100.0, 9_000.0))
                stand(shopper.nextInt(1_200, 7_200))
            }
            if (min(stoodSeen, stoodFor) >= 130) stoodThere += n
            // It can ask again after each visit.
            answered -= n
            // Everybody saw that it was there, so from now on it wants to the next place.
            if (n in seenThere) truth[n] = Truth.DONE
            when (noise.nextInt(10)) {
                0 -> restart(knows = false)
                1, 2 -> random.nextDouble(100.0, 900.0).let { noGpsUntil = utc + it; event("noGps ${it.roundToInt()} s when it leaves") }
                3 -> if (utc < noValuesUntil) { noValuesUntil = utc + noise.nextInt(150, 600); event("noValues for a few minutes more") }
            }
            leftWith[n] = percent
            leftAt[n] = kmDriven
            typeAtCharger(n)
        }

        /** Without values some drivers type the battery before they leave. When it is much more than the app shows, it was a charge. */
        private fun typeAtCharger(n: Int) {
            if (utc < noValuesUntil && typing.nextInt(3) == 0 && n in seenThere && !mixedUp.contains(n)) {
                event("typed at the charger")
                val shown = tracker.status().batteryPercent
                tell(LiveSample(utc, percent.roundToInt().toDouble(), source = "manual"))
                kmWithoutValue = 0.0
                heatedUnseen = 0.0
                valueKnown = true
                val state = tracker.status().visits[stopOf[n]]
                if (n in charged && percent >= shown + 7 && state != StopVisit.CHARGED) fail("TYPED: %.0f%% after %.0f%% at the charger is $state".format(percent, shown))
                // Typed 5 points more than the app shows is a charge for the tracker, also when the app was that wrong.
                if (percent.roundToInt() >= shown + 4.5) mixedUp += n
            }
        }

        private fun charge(n: Int, need: Int) {
            val kind = random.nextInt(5).let { if (silent) 3 else it }
            // Without any value, as with most cars, and as long as the plan says.
            val asPlanned = kind == 3 && noise.nextBoolean()
            val some = if (kind == 2) random.nextInt(40, 90) else random.nextInt(if (need == 3) 3 else 12, 35)
            val minutes = if (asPlanned) planned.toInt() else some
            val rate = if (kind == 2) random.nextDouble(0.25, 0.5) else random.nextDouble(1.2, 2.5) * listOf(1, 1, 2, 3).random(noise)
            event("charge ${listOf("seen", "isCharging", "slow", "silent", "parked")[kind]} $minutes min")
            counts.charges++
            if (kind == 3) noValuesUntil = max(noValuesUntil, utc + minutes * 60 + random.nextInt(0, 900))
            val clean = utc >= noValuesUntil && utc >= noGpsUntil && utc >= frozenUntil
            val before = percent
            charged[n] = 0.0
            charges = true
            // Two chargers side by side, and the last position is an old one: nobody can tell which one it was.
            if (utc < noGpsUntil || utc < frozenUntil) noPlace += n
            if (utc < noGpsUntil || utc < frozenUntil) mixedUp += shape.chargers.indices.filter { it != n && charger(it).to(charger(n)) < 1.05 }
            // Reading starts in the middle of the charge. Before that there is nothing at all, or the value from before.
            val silent = if (kind == 1 && noise.nextBoolean()) noise.nextInt(minutes) * 60 else 0
            if (silent > 0) {
                event("late reading after ${silent / 60} min")
                if (noise.nextBoolean()) oldValue = percent else noValuesUntil = max(noValuesUntil, utc + silent)
                stand(silent, rate)
                oldValue = null
            }
            stand(minutes * 60 - silent, rate, true.takeIf { kind == 1 }, parked = kind == 4)
            charges = false
            val points = percent - before
            charged[n] = points
            if (utc < noValuesUntil) valueKnown = false
            // It takes two minutes to see that the car stands, and then 5 points and the delay of the values.
            val shows = points - rate * (2.5 + (late + if (dongleS > 5) 3 * dongleS else 0) / 60.0) >= 7
            if (!clean || kind != 1 && !shows) hidden += n
            val state = tracker.status().visits[stopOf[n]]
            if (state == StopVisit.CHARGED) counts.seenCharges++ else if (n !in hidden) fail("RULE B: a charge of %.0f points with values is $state".format(points))
        }

        fun run() {
            if (silent) {
                noValues(if (returns) land.nextDouble(60.0, 2_000.0) else 1.0)
                tell(here.latLon().let { LiveSample(utc, percent.roundToInt().toDouble(), lat = it.lat, lon = it.lon, source = "manual") }.also { unsent += it })
            }
            sample(0.0)
            if (lead > 0) drive(shape.road.first(), 85.0)
            next = 1
            for (n in shape.chargers.indices) {
                val (into, out) = shape.forks[n]!!
                follow(into)
                val new = random.nextInt(12) == 0
                if (new) replan(shape.road.drop(into + 1), (n..shape.chargers.lastIndex).associateWith { shape.chargers[it] - into - 1 })
                when (random.nextInt(8)) {
                    0 -> {
                        event("miss and back")
                        beyond += n
                        truth[n] = Truth.EITHER
                        next = out + 1
                        drive(toward(shape.road[out + 1], random.nextDouble(0.2, 1.8)), 70.0)
                        drive(shape.road[out], 50.0)
                        next = into + 1
                        truth[n] = Truth.EITHER
                    }
                    1 -> {
                        event("gone")
                        beyond += n
                        truth[n] = Truth.EITHER
                        next = out + 1
                        continue
                    }
                    // A new plan starts here, so before it there is no road of the plan.
                    2 -> if (!new) {
                        event("turn round")
                        val fork = here
                        next = into
                        goesBack = true
                        drive(toward(shape.road[into - 1], min(random.nextDouble(0.5, 3.0), fork.to(shape.road[into - 1]) * 0.9)), 60.0)
                        drive(fork, 60.0)
                        goesBack = false
                        next = into + 1
                    }
                }
                if (silent && n !in beyond && land.nextInt(4) == 0) {
                    // Everybody waits before the charger, and nobody has been there yet.
                    val km = here.to(shape.road[next])
                    if (km > 0.4) drive(toward(shape.road[next], km - 0.35), 40.0)
                    event("queue before the charger")
                    val before = percent
                    // Within a kilometre it counts as a visit, and a low warning waits for it.
                    settledAllowed += truth.keys.filter { here.to(charger(it)) < 1.05 }
                    stand(land.nextInt(300, 600), -0.1)
                    inQueues += before - percent
                    drive(toward(shape.road[next], 0.05), 30.0)
                }
                follow(shape.chargers[n])
                atCharger(n)
                beyond += n
                follow(out)
                // A queue on the road near the charger, with the heating on. Nobody charges there.
                if (noise.nextInt(5) == 0) {
                    val km = min(noise.nextDouble(0.1, 1.0), here.to(shape.road[next]) * 0.9)
                    drive(toward(shape.road[next], km), 40.0)
                    event("queue for a while")
                    val before = percent
                    stand(noise.nextInt(300, 2_400), -0.3)
                    inQueues += before - percent
                }
            }
            follow(shape.road.lastIndex)
            ended()
        }

        /** At the door. Nothing hides behind an event any more, except what a tracker never saw. */
        private fun ended() {
            counts.ended++
            val status = tracker.status()
            for ((n, stop) in stopOf) {
                val state = status.visits[stop]
                val fits = when {
                    state == StopVisit.OPEN -> utc - newsAt < GRACE_S || truth[n] != Truth.DONE
                    // With an old position all the time, it looks like driving past.
                    n in charged -> state == StopVisit.CHARGED || n in hidden && (state == StopVisit.UNSURE || n in noPlace)
                    else -> state != StopVisit.CHARGED || n in mixedUp
                }
                if (!fits) fail("STUCK: stop $stop is $state, charged ${charged[n]}, hidden ${n in hidden}")
            }
        }
    }

    @Test
    fun `no drive breaks a rule of the charge stops`() = drives(silent = false)

    /** As most cars: he charges less than planned, or drives past the charger, and only he knows it. */
    @Test
    fun `no drive without battery values breaks a rule either`() = drives(silent = true)

    @Test
    fun `no drive over hills with a phone that repeats its position has more battery than the car`() = drives(silent = true, hilly = true)

    private fun drives(silent: Boolean, hilly: Boolean = false) {
        val counts = Counts()
        val wanted = System.getProperty("drives") ?: if (silent) "1..150" else "1..300"
        val seeds = wanted.split(",").flatMap { part -> part.split("..").let { it.first().toInt()..it.last().toInt() } }
        val broken = mutableListOf<String>()
        for (seed in seeds) {
            try {
                Drive(seed, counts, trace = seeds.size == 1, few = seeds.size <= 30, silent = silent, hilly = hilly).run()
            } catch (e: Broken) {
                broken += "seed $seed${if (hilly) " hilly" else if (silent) " silent" else ""}: ${e.message}"
                println("RANDOM BROKEN ${broken.last()}")
            }
        }
        val falsePer1000 = counts.falseLow * 1000 / counts.km
        println("RANDOM drives $wanted${if (hilly) " hilly" else if (silent) " silent" else ""}, ${counts.samples} samples, ${counts.km.toInt()} km, ${counts.charges} charges, ${counts.seenCharges} of them seen, to the door ${counts.ended}, samples that need a warning ${counts.needed}, false low ${counts.falseLow} = %.2f per 1,000 km, asked ${counts.asked}, answered ${counts.answered}, seconds from a charger to the warning ${counts.afterCharger}, events ${counts.events}, broken ${broken.size}".format(falsePer1000))
        broken.groupingBy { it.substringAfter(": ").substringBefore(" |").replace(Regex("[-0-9.\\[\\], ]+"), " ") }.eachCount().forEach { println("RANDOM $it") }
        broken.take(25).forEach { println("RANDOM $it") }
        assertTrue(broken.isEmpty(), "${broken.size} of ${seeds.size} drives. ${broken.firstOrNull()}")
        assertTrue(falsePer1000 < MOST_FALSE || counts.falseLow <= 2, "${counts.falseLow} false warnings, %.2f per 1,000 km".format(falsePer1000))
    }
}
