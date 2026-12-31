package yabrp.shared.live

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import yabrp.shared.api.LiveStatus
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.StopVisit
import yabrp.shared.geo.encodePolyline
import yabrp.shared.plan.Correction
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Single cases that a review found. [RandomDrivesTest] checks the rules behind them. */
class ChargeStopRulesTest {
    private fun TripTracker.low() = status().notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }
    private fun TripTracker.feed(utc: Double, km: Double?, soc: Double?, speed: Double? = null, charging: Int? = null, parked: Int? = null) {
        val place = km?.let { at(it) }
        add(LiveSample(utc, soc, lat = place?.lat, lon = place?.lon, speed = speed, isCharging = charging, isParked = parked))
    }

    @Test
    fun `a six percent warning waits at the charger and comes back when it leaves without a charge`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 15.0)
        t.add(c.sample())
        c.drive(20.0)
        assertTrue(t.low())
        c.stand(3.0, 0.0)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
        assertFalse(t.low(), "${t.status()}")
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        c.drive(21.0)
        assertTrue(t.low(), "${t.status()}")
    }

    /** The charger is 7 km beside the road, and the driver goes straight on. The way there and back is in the plan and not in the battery. */
    @Test
    fun `who skips a charger beside the road has not used the energy of the way to it`() {
        for (tells in listOf(true, false)) {
            val road = List(21) { at(it.toDouble()) }
            val line = road + (1..7).map { at(20.0, eastKm = it.toDouble()) } + (6 downTo 0).map { at(20.0, eastKm = it.toDouble()) } + (21..60).map { at(it.toDouble()) }
            val straight = plan(chargerKm = 27, endKm = 74, start = 60.0)
            val charger = at(20.0, eastKm = 7.0)
            val p = straight.copy(
                polyline = encodePolyline(line),
                stops = straight.stops.mapIndexed { i, stop -> if (i == 0) stop else (if (i == 1) charger else at(60.0)).let { stop.copy(lat = it.lat, lon = it.lon) } },
            )
            val t = TripTracker(p)
            val used = 150 / BATTERY_WH * 100
            t.feed(1_000.0, 0.0, 60.0, 90.0)
            for (i in 1..350) t.feed(1_000.0 + i * 4, i * 0.1, if (tells && i % 20 == 0) 60 - i * 0.1 * used else null, 90.0)
            assertEquals(StopVisit.SKIPPED, t.status().visits[1])
            near(35_000.0 + 14_000, t.status().distanceM, 300.0, "along")
            near(60 - 35 * used, t.status().batteryPercent, 1.5, "battery, the car tells it: $tells,")
        }
    }

    /** The first position of a new plan comes late. Nobody saw the car before it, so it can have been at the charger beside the road. */
    @Test
    fun `a new plan whose first position is behind the charger has cost the way to it`() {
        val line = List(6) { at(it.toDouble()) } + (1..7).map { at(5.0, eastKm = it.toDouble()) } + (6 downTo 0).map { at(5.0, eastKm = it.toDouble()) } + (6..40).map { at(it.toDouble()) }
        val straight = plan(chargerKm = 12, endKm = 54, start = 60.0)
        val charger = at(5.0, eastKm = 7.0)
        val p = straight.copy(
            polyline = encodePolyline(line),
            stops = straight.stops.mapIndexed { i, stop -> if (i == 0) stop else (if (i == 1) charger else at(40.0)).let { stop.copy(lat = it.lat, lon = it.lon) } },
        )
        val t = TripTracker(p)
        for (i in 0..5) t.feed(1_000.0 + i * 4, 6 + i * 0.1, null, 90.0)
        near(60 - 20.5 * 150 / BATTERY_WH * 100, t.percentAt(t.distanceM), 1.5, "battery")
    }

    /** The points of a straight road are far apart. */
    @Test
    fun `a new plan whose first position is on a long straight road begins there`() {
        val p = plan(chargerKm = 40, endKm = 90, start = 60.0).copy(polyline = encodePolyline(listOf(at(0.0), at(40.0), at(90.0))))
        val t = TripTracker(p)
        repeat(3) { t.feed(1_000.0 + it * 5, 8.0, null, 0.0) }
        near(8_000.0, t.distanceM, 100.0, "along")
        near(60 - 8 * 150 / BATTERY_WH * 100, t.percentAt(t.distanceM), 0.5, "battery")
    }

    @Test
    fun `a phone that repeats the port over the crossing and some of the road after it is not off the route`() {
        val t = TripTracker(ferryPlan(fromKm = 40, toKm = 60))
        var utc = 1_000.0
        fun go(km: Double) = t.feed(utc, km, null, 90.0).also { utc += 5 }
        for (i in 0..320) go(i * 0.125)
        repeat(900) { go(40.0) }
        repeat(3) { go(75.0 + it * 0.125) }
        assertFalse(t.isOffRoute)
        near(75_250.0, t.distanceM, 100.0, "along")
    }

    /** The charger is on a road that the car takes back, so after some minutes without a position it can be on either side of it. */
    @Test
    fun `a gap on a road that comes back teaches nothing about the car`() {
        val line = List(15) { at(it.toDouble()) } + (13 downTo 0).map { at(it.toDouble()) }
        val straight = plan(chargerKm = 14, endKm = 28, start = 40.0)
        val p = straight.copy(
            polyline = encodePolyline(line),
            stops = straight.stops.mapIndexed { i, stop -> if (i < 2) stop else at(0.0).let { stop.copy(lat = it.lat, lon = it.lon) } },
        )
        val t = TripTracker(p)
        val used = 150 / BATTERY_WH * 100
        for (i in 0..138) t.feed(1_000.0 + i * 4, (i * 0.1).takeIf { i !in 60..117 }, 40 - i * 0.1 * used, 90.0)
        near(1.0, t.status().correction.driving, 0.05, "driving")
    }

    /** In a tunnel a phone repeats its last position. Then it is suddenly far ahead, and the car has driven all of that. */
    @Test
    fun `the way behind a repeated position has cost its energy, also over a climb`() {
        for (climb in listOf(-50, 0, 50, 100)) for (speed in listOf(72.0, 0.0, null)) for (tells in listOf(null, "car", "typed")) {
            val p = plan(chargerKm = 40, endKm = 90, start = 60.0, heightM = { km -> 600 + (km.coerceIn(10.0, 16.0) - 10) * climb })
            val e = p.profile!!
            fun truth(km: Double) = 60 - (0 until (km * 2).toInt()).sumOf { e.airWh[it] + e.rollWh[it] + e.hillWh[it] + e.heatWh[it] } / BATTERY_WH * 100
            val t = TripTracker(p)
            var utc = 1_000.0
            fun go(km: Double, soc: Double? = null, kmh: Double? = 72.0) { at(km).let { t.add(LiveSample(utc, soc, lat = it.lat, lon = it.lon, speed = kmh, source = "manual".takeIf { tells == "typed" })) }; utc += 5 }
            go(0.0, 60.0.takeIf { tells != null })
            for (i in 1..100) go(i * 0.1, if (tells == "car" && i % 10 == 0) truth(i * 0.1) else null)
            repeat(60) { go(10.0, kmh = speed) }
            for (i in 0..239) {
                go(16.0 + i * 0.1)
                val (now, real) = t.status().batteryPercent to truth(16 + i * 0.1)
                assertTrue(now <= real + 1.5, "climb $climb, speed $speed, told by $tells, at ${16 + i * 0.1} km: $now, and the car has $real")
                if (climb >= 0) assertFalse(t.status().notices.any { it.kind == NoticeKind.SURPLUS }, "it cannot leave out the charger")
            }
        }
    }

    /** The driver types what the dashboard says while the phone still repeats the place before the descent. */
    @Test
    fun `a battery typed behind a repeated position counts for where the car is`() {
        for (climb in listOf(-100, 100)) {
            val p = plan(chargerKm = 40, endKm = 90, start = 60.0, heightM = { km -> 900 + (km.coerceIn(10.0, 16.0) - 10) * climb })
            val e = p.profile!!
            fun truth(km: Double) = 60 - (0 until (km * 2).toInt()).sumOf { e.airWh[it] + e.rollWh[it] + e.hillWh[it] + e.heatWh[it] } / BATTERY_WH * 100
            val t = TripTracker(p)
            var utc = 1_000.0
            fun go(km: Double, soc: Double? = null) { at(km).let { t.add(LiveSample(utc, soc, lat = it.lat, lon = it.lon, speed = 72.0, source = "manual")) }; utc += 5 }
            go(0.0, 60.0)
            for (i in 1..100) go(i * 0.1)
            for (i in 1..60) go(10.0, truth(16.0).takeIf { i == 58 })
            for (i in 0..30) go(16.5 + i * 0.1)
            near(truth(19.5), t.percentAt(t.distanceM), 1.5, "climb $climb")
        }
    }

    /** Forward, back and forward again: without values the battery must know all three. */
    @Test
    fun `who turns round and comes back has used the energy of all of it`() {
        for (backKm in listOf(0.8, 1.5, 4.0)) for (climb in listOf(0, 100)) {
            val p = plan(chargerKm = 40, endKm = 90, start = 80.0, heightM = { km -> (km.coerceIn(8.0, 14.0) - 8) * climb })
            val e = p.profile!!
            fun up(from: Double, to: Double) = (150 * (to - from) + 5 * climb * (to.coerceIn(8.0, 14.0) - from.coerceIn(8.0, 14.0))) / BATTERY_WH * 100
            fun down(from: Double, to: Double) = (150 * (from - to) - 3 * climb * (from.coerceIn(8.0, 14.0) - to.coerceIn(8.0, 14.0))) / BATTERY_WH * 100
            val t = TripTracker(p)
            var utc = 1_000.0
            fun go(km: Double, soc: Double? = null) { t.feed(utc, km, soc, 90.0); utc += 4 }
            go(0.0, 80.0)
            for (i in 1..120) go(i * 0.1)
            val turn = 12 - backKm
            for (i in 1..(backKm * 10).toInt()) go(12 - i * 0.1)
            near(80 - up(0.0, 12.0) - down(12.0, turn), t.percentAt(t.distanceM), 1.5, "back by $backKm km, climb $climb")
            for (i in 1..((16 - turn) * 10).toInt()) go(turn + i * 0.1)
            near(80 - up(0.0, 12.0) - down(12.0, turn) - up(turn, 16.0), t.percentAt(t.distanceM), 1.8, "and forward again, back by $backKm km, climb $climb")
        }
    }

    /** The plan began with another battery. What he types before he drives off is right. */
    @Test
    fun `a battery typed at the start counts as it is`() {
        val t = TripTracker(plan(chargerKm = 40, endKm = 90, start = 72.0))
        val here = at(0.0)
        t.add(LiveSample(1_000.0, 67.0, lat = here.lat, lon = here.lon, source = "manual"))
        assertEquals(67.0, t.percentAt(t.distanceM), 0.1)
    }

    /** The question about the way back is only for a trip that needs it. */
    @Test
    fun `a passed charger is forgotten when the trip works without it, or when the driver says so`() {
        fun past(start: Double) = TripTracker(plan(chargerKm = 20, endKm = 60, start = start)).also { t ->
            for (i in 0..230) t.feed(1_000.0 + i * 4, i * 0.1, start - i * 0.1 * 0.47, 90.0)
            assertEquals(StopVisit.SKIPPED, t.status().visits[1])
        }
        assertEquals(null, past(70.0).status().passedChargeStop)
        val t = past(35.0)
        assertEquals(1, t.status().passedChargeStop)
        t.forgetPassed()
        for (i in 230..300) {
            t.feed(1_000.0 + i * 4, i * 0.1, 35 - i * 0.1 * 0.47, 90.0)
            assertEquals(null, t.status().passedChargeStop)
        }
        // Back to the charger, past it, and on again.
        for (i in 0..100) t.feed(2_300.0 + i * 4, 30 - i * 0.1, 20.0, 90.0)
        for (i in 0..60) t.feed(2_800.0 + i * 4, 20 + i * 0.1, 15.0, 90.0)
        assertEquals(null, t.status().passedChargeStop)
        assertEquals(StopVisit.SKIPPED, t.status().visits[1])
    }

    /** Two hours at one place are no new position either. Everything he drove came after the value. */
    @Test
    fun `a battery typed after a long stop does not make the way after it cheap`() {
        val p = plan(chargerKm = 40, endKm = 90, start = 60.0)
        val t = TripTracker(p)
        t.feed(1_000.0, 0.0, 60.0, 90.0)
        for (i in 1..100) t.feed(1_000.0 + i * 4, i * 0.1, null, 90.0)
        for (i in 1..720) t.feed(1_400.0 + i * 10, 10.0, null, 0.0)
        t.add(LiveSample(8_610.0, 55.0, source = "manual"))
        // No position for the next 10 km.
        for (i in 0..5) t.feed(9_010.0 + i * 4, 20.0 + i * 0.1, null, 90.0)
        near(55 - 10.5 * 150 / BATTERY_WH * 100, t.percentAt(t.distanceM), 1.0)
    }

    /** The positions stop at the exit, and the next one is behind it on the same road. Nobody saw where the car was. */
    @Test
    fun `a detour that the car can have driven in the time without a new position has cost its energy`() {
        val line = List(21) { at(it.toDouble()) } + (1..7).map { at(20.0, eastKm = it.toDouble()) } + (6 downTo 0).map { at(20.0, eastKm = it.toDouble()) } + (21..60).map { at(it.toDouble()) }
        val straight = plan(chargerKm = 27, endKm = 74, start = 60.0)
        val p = straight.copy(
            polyline = encodePolyline(line),
            stops = straight.stops.mapIndexed { i, stop -> if (i == 0) stop else (if (i == 1) at(20.0, eastKm = 7.0) else at(60.0)).let { stop.copy(lat = it.lat, lon = it.lon) } },
        )
        for (again in listOf(20.05, 21.5)) for (silent in listOf(true, false)) {
            val t = TripTracker(p)
            var utc = 1_000.0
            t.feed(utc, 0.0, 60.0, 90.0)
            for (i in 1..200) t.feed(1_000.0.plus(i * 4).also { utc = it }, i * 0.1, null, 90.0)
            // 14 km at 90 km/h.
            repeat(112) { utc += 5; if (!silent) t.feed(utc, 20.0, null, 90.0) }
            for (i in 0..60) t.feed(utc + 5 + i * 4, again + i * 0.1, null, 90.0)
            val real = 60 - (again + 6 + 14) * 150 / BATTERY_WH * 100
            assertTrue(t.status().batteryPercent <= real + 1.5, "seen again at $again km, no position $silent: ${t.status().batteryPercent}, and the car has $real")
        }
    }

    @Test
    fun `who waits before the charger has not left it, and who was there has`() {
        fun drive(queueKm: Double?, atCharger: Boolean, toKm: Double): Boolean {
            val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0))
            var utc = 1_000.0
            fun go(km: Double, kmh: Double) { utc += 5; t.feed(utc, km, null, kmh) }
            for (i in 0..190) go(i * 0.1, 72.0)
            queueKm?.let { for (i in 0..120) go(it, 0.0) }
            if (atCharger) for (i in 0..120) go(20.0, 0.0)
            go(toKm - 0.05, 40.0)
            go(toKm, 40.0)
            return t.hasLeft(1)
        }
        for (queue in listOf(19.2, 19.6, 19.75)) assertFalse(drive(queue, atCharger = false, toKm = queue + 0.05), "a queue at $queue km")
        assertTrue(drive(19.2, atCharger = true, toKm = 20.1))
        assertTrue(drive(null, atCharger = true, toKm = 20.1))
        assertTrue(drive(null, atCharger = true, toKm = 20.5))
    }

    /** The new plan leaves the road at once, for a charger 7 km beside it, and the car is past that exit already. */
    @Test
    fun `a new plan that begins with a detour takes no energy for it from who drives past`() {
        val line = (0..7).map { at(0.0, eastKm = it.toDouble()) } + (6 downTo 0).map { at(0.0, eastKm = it.toDouble()) } + (1..46).map { at(it.toDouble()) }
        val straight = plan(chargerKm = 7, endKm = 60, start = 40.0)
        val p = straight.copy(
            polyline = encodePolyline(line),
            stops = straight.stops.mapIndexed { i, stop -> if (i == 0) stop else (if (i == 1) at(0.0, eastKm = 7.0) else at(46.0)).let { stop.copy(lat = it.lat, lon = it.lon) } },
        )
        val t = TripTracker(p)
        for (i in 1..200) t.feed(1_000.0 + i * 4, i * 0.1, null, 90.0)
        near(20_000.0 + 14_000, t.status().distanceM, 300.0, "along")
        near(40 - 20 * 150 / BATTERY_WH * 100, t.status().batteryPercent, 1.5, "battery")
    }

    @Test
    fun `slow cumulative charge is detected`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        c.stand(40.0, -6.0)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
    }

    @Test
    fun `restart with wrong factor does not invent charge`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0), Correction(1.6, 1.0, 0.9), known = null)
        repeat(10) { t.feed(1000.0 + it * 5, 30.0 + it * .1, 55.0, 90.0) }
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    @Test
    fun `no gps at ninety does not prove standing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 20.0, 18.0, 90.0)
        repeat(40) { t.feed(1005.0 + it * 5, null, 18.0, 90.0) }
        assertEquals(StopVisit.OPEN, t.status().visits[1])
    }

    @Test
    fun `warning must not vanish for final five hundred metres`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p, known = mapOf(1 to StopVisit.SKIPPED))
        t.feed(1000.0, 59.0, 0.2, 90.0)
        assertTrue(t.low(), "before last 500m ${t.status()}")
        t.feed(1024.0, 59.6, 0.1, 90.0)
        assertTrue(t.low(), "in last 500m ${t.status()}")
    }

    @Test
    fun `late values from one charge cannot resolve next nearby visit`() {
        val base = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val second = at(20.8)
        val p = base.copy(stops = listOf(base.stops[0], base.stops[1], base.stops[1].copy(name = "Second", lat = second.lat, lon = second.lon, distanceM = 800.0), base.stops[2].copy(distanceM = 39_200.0)))
        val t = TripTracker(p)
        t.feed(1000.0, 19.0, 20.0, 90.0)
        t.feed(1040.0, 20.0, 20.0, 0.0, charging = 1)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
        // Only charger 1 was used. The battery report catches up after departure.
        t.feed(1045.0, 20.125, 20.0, 90.0)
        t.feed(1050.0, 20.250, 20.0, 90.0)
        t.feed(1055.0, 20.375, 20.0, 90.0)
        t.feed(1060.0, 20.500, 24.0, 90.0)
        t.feed(1065.0, 20.625, 26.0, 90.0)
        t.feed(1070.0, 20.750, 26.0, 90.0)
        t.feed(1075.0, 20.875, 26.0, 90.0)
        t.feed(1080.0, 21.0, 26.0, 90.0)
        assertEquals(StopVisit.OPEN, t.status().visits[2], "${t.status()}")
    }

    @Test
    fun `too short charge with fresh gps warns as soon as car leaves`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        c.stand(15.0, -10.0)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
        assertFalse(t.low())
        c.drive(20.5)
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        assertTrue(t.low(), "left half a kilometre ago with a short charge ${t.status()}")
    }

    @Test
    fun `leaving charger at ninety without gps must start low warning`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        assertFalse(t.low())
        c.stand(3.0, 0.0)
        assertFalse(t.low(), "new warnings deliberately wait at charger")
        repeat(36) { t.feed(c.utc + 5.0 * (it + 1), null, 18.0 - it * 0.05, 90.0) }
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        assertTrue(t.low(), "moving at 90 for three minutes ${t.status()}")
    }

    @Test
    fun `leaving charger at ninety with frozen gps must start low warning`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        val c = TestCar(t, p.profile!!, 28.0)
        t.add(c.sample())
        c.drive(20.0)
        c.stand(3.0, 0.0)
        repeat(36) { t.feed(c.utc + 5.0 * (it + 1), 20.0, 18.0 - it * 0.05, 90.0) }
        assertTrue(t.low(), "moving at 90 for three minutes ${t.status()}")
    }

    @Test
    fun `restoring states must recompute warning`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0), known = null)
        t.feed(1000.0, 19.9, 18.0, 90.0)
        assertFalse(t.low())
        t.take(mapOf(1 to StopVisit.UNSURE))
        assertTrue(t.status().stops.last().arrivalPercent < 10)
        assertTrue(t.low(), "${t.status()}")
    }

    @Test
    fun `parked flag with high speed must not prove standing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 20.0, 18.0, speed = 90.0, parked = 1)
        assertEquals(StopVisit.OPEN, t.status().visits[1])
    }

    @Test
    fun `old status json without visits remains readable`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        val json = Json { ignoreUnknownKeys = true }
        val old = JsonObject(json.encodeToJsonElement(LiveStatus.serializer(), t.status()).jsonObject.filterKeys { it != "visits" })
        assertEquals(emptyMap(), json.decodeFromJsonElement(LiveStatus.serializer(), old).visits)
    }

    @Test
    fun `a no-charge answer is not asked again while continuing`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val t = TripTracker(p)
        t.feed(1000.0, 20.0, null)
        repeat(40) { t.feed(1005.0 + it * 5, 20.0, null) }
        t.feed(1210.0, 20.6, null)
        assertEquals(1, t.unseenCharge)
        t.answer(false)
        assertNull(t.unseenCharge)
        repeat(20) {
            t.feed(1215.0 + it * 5, 20.7 + it * .1, null, 60.0)
            assertNull(t.unseenCharge, "must ask once for this visit")
        }
    }

    @Test
    fun `the question stays while the car waits half a kilometre away`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        repeat(40) { t.feed(1000.0 + it * 5, 20.0, null) }
        t.feed(1205.0, 20.51, null)
        assertEquals(1, t.unseenCharge)
        t.feed(1210.0, 20.49, null)
        assertEquals(1, t.unseenCharge)
    }

    @Test
    fun `reading that starts late in a charge is believed at the second value`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 34.0))
        t.feed(1000.0, 20.0, 26.0, 0.0)
        t.feed(1010.0, 20.0, 62.0, 0.0, charging = 1)
        t.feed(1020.0, 20.0, 62.0, 0.0, charging = 1)
        assertEquals(62.0, t.status().batteryPercent, 0.1)
    }

    @Test
    fun `one wrong value during a charge is not believed`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 34.0))
        t.feed(1000.0, 19.9, 26.0, 60.0)
        t.feed(1010.0, 20.0, 26.0, 0.0, charging = 1)
        t.feed(1020.0, 20.0, 90.0, 0.0, charging = 1)
        t.feed(1030.0, 20.0, 26.0, 0.0, charging = 1)
        assertEquals(26.0, t.status().batteryPercent, 1.0)
    }

    @Test
    fun `old positions for ten kilometres teach nothing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0), known = mapOf(1 to StopVisit.SKIPPED))
        fun soc(km: Double) = 40.0 - km / 2
        repeat(200) { t.feed(1000.0 + it * 5, it * 0.125, soc(it * 0.125)) }
        val before = t.status().correction.driving
        // The phone repeats one position for 6 km, then it has none for 4 km.
        repeat(48) { t.feed(2000.0 + it * 5, 24.875, soc(24.875 + it * 0.125)) }
        repeat(32) { t.feed(2240.0 + it * 5, null, soc(30.875 + it * 0.125)) }
        repeat(8) { t.feed(2400.0 + it * 5, 34.875 + it * 0.125, soc(34.875 + it * 0.125)) }
        assertEquals(before, t.status().correction.driving, 0.03)
    }

    @Test
    fun `the first typed value of a tracker that starts on the way teaches nothing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0), known = mapOf(1 to StopVisit.SKIPPED))
        // The car left with 34 and not with the 40 of the plan.
        repeat(40) { t.feed(1000.0 + it * 5, 30.0 + it * 0.125, null, 90.0) }
        t.add(LiveSample(1200.0, 16.5, source = "manual"))
        assertEquals(1.0, t.status().correction.driving, 0.001)
    }

    @Test
    fun `a typed value without a position teaches nothing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0), known = mapOf(1 to StopVisit.SKIPPED))
        repeat(80) { t.feed(1000.0 + it * 5, it * 0.125, null, 90.0) }
        // 6 km later
        t.add(LiveSample(1635.0, 32.0, source = "manual"))
        assertEquals(1.0, t.status().correction.driving, 0.001)
    }

    @Test
    fun `question survives a five minute wait after leaving charger`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        repeat(40) { t.feed(1000.0 + it * 5, 20.0, null, 0.0) }
        t.feed(1205.0, 20.60, null, 0.0)
        assertEquals(1, t.unseenCharge)
        repeat(90) { t.feed(1210.0 + it * 5, 20.60, null, 0.0) }
        assertEquals(1, t.unseenCharge, "the unresolved question disappeared after a new stand")
    }

    @Test
    fun `new low warning starts during traffic wait eight hundred metres after charge`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0))
        t.feed(1000.0, 19.9, 32.0, 90.0)
        // Charge from 32 to 40 with the normal 30-second dongle interval.
        repeat(21) { t.feed(1005.0 + it * 30, 20.0, 32.0 + it * 0.4, 0.0) }
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
        repeat(7) { t.feed(1610.0 + it * 5, 20.1 + it * 0.1, 40.0, 72.0) }
        // A winter traffic queue with about 5.8 kW of heating, not another charger.
        repeat(360) { t.feed(1645.0 + it * 5, 20.8, 40.0 - it * 0.025, 0.0) }
        val waiting = t.status()
        val wasLow = t.low()
        t.feed(3445.0, 20.925, 31.0, 90.0)
        assertTrue(t.low(), "control: explicit movement should stop charger suppression")
        assertTrue(waiting.stops.last().arrivalPercent < 15.0)
        assertTrue(wasLow, "a traffic wait away from the actual charger must not suppress a new low warning")
    }

    @Test
    fun `high speed charging flag does not accept two high values`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 34.0))
        t.feed(1000.0, 20.0, 26.0, 0.0, charging = 1)
        repeat(5) { t.feed(1005.0 + it * 5, 20.0, 26.0, 0.0, charging = 1) }
        t.feed(1030.0, 20.125, 90.0, 90.0, charging = 1, parked = 1)
        t.feed(1035.0, 20.25, 90.0, 90.0, charging = 1, parked = 1)
        assertTrue(t.status().batteryPercent < 40.0, "two high values while driving were accepted ${t.status()}")
    }

    @Test
    fun `separate gps samples must not start warnings between charging values`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.9, 18.0, 90.0)
        t.feed(1005.0, 20.0, null, 0.0)
        t.feed(1006.0, null, 18.0, charging = 1)
        assertTrue(!t.low(), "a new warning waits at the charger")
        t.feed(1010.0, 20.0, null, 0.0)
        assertTrue(!t.low(), "GPS has no charging flag, not evidence charging stopped")
    }

    @Test
    fun `normal thirty second charging observations do not start a low warning`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.9, 18.0, 90.0)
        repeat(40) { t.feed(1005.0 + it * 30, 20.0, 18.0 + it * 0.2, 0.0, charging = 1) }
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
        assertTrue(!t.low(), "a new warning started while charging")
        t.feed(2210.0, 20.125, 25.8, 90.0)
        assertTrue(t.low(), "the too-short charge must warn on departure")
    }

    @Test
    fun `a charger reached after a queue on the way in is visited`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.4, 18.3, 60.0)
        repeat(70) { t.feed(1005.0 + it * 5, 19.5, 18.0, 0.0) }
        repeat(4) { t.feed(1360.0 + it * 5, 19.6 + it * 0.1, 18.0, 60.0) }
        repeat(20) { t.feed(1380.0 + it * 30, 20.0, 18.0 + it, 0.0) }
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
    }

    @Test
    fun `an old charging flag does not outlive the opposite value`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(990.0, 19.9, 18.0, 30.0)
        t.feed(1000.0, 20.0, 18.0, 0.0, charging = 1)
        t.feed(1010.0, null, 18.0, charging = 0)
        assertTrue(t.low())
    }

    @Test
    fun `a flag from a descent is no charge at the next stand`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.9, null, 40.0)
        t.feed(1002.0, null, 18.0, charging = 1)
        t.feed(1005.0, 20.0, null, 0.0)
        assertEquals(StopVisit.OPEN, t.status().visits[1])
    }

    @Test
    fun `a fast charge with a value each minute is followed`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 20.0, 18.0, 0.0, charging = 1)
        repeat(4) { t.feed(1060.0 + it * 60, null, 26.0 + it * 8, charging = 1) }
        // At most one value behind.
        assertTrue(t.status().batteryPercent >= 42.0)
    }

    @Test
    fun `the first value of a car counts at once when it charges`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0))
        t.feed(1000.0, 20.0, null, 0.0)
        t.feed(1002.0, null, 12.0, charging = 1)
        assertEquals(12.0, t.status().batteryPercent, 0.1)
    }

    @Test
    fun `some metres of GPS noise do not end a charge`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.9, 18.0, 30.0)
        t.feed(1010.0, 19.995, null, 0.0)
        t.feed(1012.0, null, 18.0, charging = 1)
        // More than 100 m from the place on the road, and 10 m from the charger.
        t.feed(1015.0, 20.005, null, 0.0)
        assertFalse(t.low())
    }

    /** From 20%, with a position each 5 seconds, a value each [everyS], and one speed of 12 km/h between two values. */
    private fun chargeWithSpike(everyS: Int, perMinute: Double) {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 30.0))
        t.feed(1000.0, 19.9, null, 40.0)
        for (s in 5..600 step 5) {
            t.feed(1000.0 + s, 20.0, null, if (s == 2 * everyS + 15) 12.0 else 0.0)
            if (s % everyS == 5) t.feed(1002.0 + s, null, 20.0 + s / 60 * perMinute, charging = 1)
            if (s > 5) assertFalse(t.low(), "after $s s ${t.status()}")
        }
    }

    @Test
    fun `one wrong speed does not end a DC charge`() = chargeWithSpike(30, 2.0)

    @Test
    fun `one wrong speed does not end an AC charge`() = chargeWithSpike(60, 0.35)

    @Test
    fun `a stuck charging flag ends with the second speed`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 20.0, 18.0, 0.0, charging = 1)
        assertFalse(t.low())
        t.feed(1005.0, 20.0, 18.0, 90.0, charging = 1)
        t.feed(1010.0, 20.0, 18.0, 90.0, charging = 1)
        assertTrue(t.low())
    }

    @Test
    fun `late values between two positions are no charge at the next stop`() {
        val base = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val second = at(20.8)
        val p = base.copy(stops = listOf(base.stops[0], base.stops[1], base.stops[1].copy(name = "Second", lat = second.lat, lon = second.lon, distanceM = 800.0), base.stops[2].copy(distanceM = 39_200.0)))
        val t = TripTracker(p)
        t.feed(1000.0, 19.0, 20.0, 90.0)
        t.feed(1040.0, 20.0, 20.0, 0.0, charging = 1)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
        t.feed(1045.0, 20.2, 20.0, 60.0)
        t.feed(1070.0, 20.75, null, 60.0)
        // The car drives through the second stop, and the dongle now tells the charge at the first one.
        repeat(4) { t.feed(1071.0 + it, null, 26.0) }
        assertEquals(StopVisit.OPEN, t.status().visits[2])
    }

    @Test
    fun `a restarted tracker near the start of the plan does not know that the car has not charged`() {
        val road = plan(chargerKm = 2, endKm = 24, start = 60.0)
        val end = at(-20.0)
        val p = road.copy(polyline = encodePolyline(listOf(at(0.0), at(2.0), end)), stops = road.stops.dropLast(1) + road.stops.last().copy(lat = end.lat, lon = end.lon))
        val t = TripTracker(p, known = null)
        // On the road out, past the start.
        repeat(30) { t.feed(1000.0 + it * 5, 0.3 - it * 0.125, null, 90.0) }
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    /** The phone repeats an old position 200 m away, and finds the right one in the middle of the charge. */
    @Test
    fun `a jump of the position alone does not end a charge`() {
        for (speed in listOf(null, 0.0)) {
            val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
            t.feed(1000.0, 19.8, 18.0, 30.0)
            t.feed(1010.0, 19.8, null, speed)
            t.feed(1012.0, null, 18.0, charging = 1)
            repeat(10) {
                t.feed(1015.0 + it * 5, 20.0, null, if (it == 4 && speed != null) 12.0 else speed)
                assertFalse(t.low(), "speed $speed, ${t.status()}")
            }
        }
    }

    @Test
    fun `a car that goes on from place to place does not charge`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 20.0, 18.0, 0.0)
        t.feed(1002.0, null, 18.0, charging = 1)
        repeat(6) { t.feed(1005.0 + it * 5, 20.12 + it * 0.12, null) }
        assertTrue(t.low())
    }

    @Test
    fun `a value typed after a long stand without values teaches nothing`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 60.0), known = mapOf(1 to StopVisit.SKIPPED))
        repeat(160) { t.feed(1000.0 + it * 5, it * 0.125, 60.0 - it * 0.0625, 90.0) }
        val before = t.status().correction.driving
        // Half an hour in a queue with the heating on, and nobody reads the battery.
        repeat(360) { t.feed(1800.0 + it * 5, 20.0, null, 0.0) }
        repeat(40) { t.feed(3600.0 + it * 5, 20.0 + it * 0.125, null, 90.0) }
        t.add(LiveSample(3801.0, 41.0, source = "manual"))
        assertEquals(before, t.status().correction.driving, 0.01)
        assertEquals(41.0, t.status().batteryPercent, 0.1)
    }

    @Test
    fun `GPS noise 100 m after the last place does not start the stand again`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.905, 18.0, 40.0)
        for (s in 5..150 step 5) t.feed(1000.0 + s, if (s == 90) 20.007 else 20.0, 18.0, 0.0)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    @Test
    fun `a queue 300 m after a charge is no charger`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0))
        t.feed(1000.0, 19.9, 32.0, 90.0)
        repeat(21) { t.feed(1005.0 + it * 30, 20.0, 32.0 + it * 0.4, 0.0) }
        repeat(6) { t.feed(1610.0 + it * 5, 20.05 + it * 0.05, 40.0, 36.0) }
        repeat(360) { t.feed(1640.0 + it * 5, 20.3, 40.0 - it * 0.025, 0.0) }
        assertTrue(t.low(), "${t.status()}")
    }

    @Test
    fun `a tracker past the charger takes over that the car goes on without it`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 60.0))
        repeat(12) { t.feed(1000.0 + it * 5, 19.0 + it * 0.125, 50.0, 90.0) }
        assertTrue(t.status().pastChargeStop, "${t.status()}")
        t.take(mapOf(1 to StopVisit.SKIPPED))
        val status = t.status()
        assertEquals(StopVisit.SKIPPED, status.visits[1])
        assertFalse(status.pastChargeStop)
    }

    /** Arrives with 18%, and the plan charges 30 minutes there. */
    private fun atPlannedCharge(): TripTracker {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        repeat(9) { t.feed(1000.0 + it * 5, 19.0 + it * 0.125, 18.5, 90.0) }
        assertFalse(t.low())
        return t
    }

    @Test
    fun `a planned charge without values stays quiet for its minutes and 10 more, and warns on departure`() {
        val t = atPlannedCharge()
        for (s in 5..2_395 step 5) {
            t.feed(1040.0 + s, 20.0, null, 0.0)
            assertFalse(t.low(), "after $s s")
        }
        t.feed(3440.0, 20.1, null, 60.0)
        t.feed(3445.0, 20.2, null, 60.0)
        assertTrue(t.low())
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    @Test
    fun `a planned charge without values does not stay quiet for ever`() {
        val t = atPlannedCharge()
        for (s in 5..2_700 step 5) t.feed(1040.0 + s, 20.0, null, 0.0)
        assertTrue(t.low())
    }

    @Test
    fun `values that do not rise end the quiet after 8 minutes`() {
        val t = atPlannedCharge()
        for (s in 5..700 step 5) t.feed(1040.0 + s, 20.0, 18.0, 0.0)
        assertTrue(t.low())
    }

    /** The phone sleeps while the car charges. */
    @Test
    fun `a planned charge stays quiet when positions come only now and then`() {
        val t = atPlannedCharge()
        for (s in 5..300 step 5) t.feed(1040.0 + s, 20.0, null, 0.0)
        for (s in 600..2_100 step 300) {
            t.feed(1040.0 + s, 20.0, null, 0.0)
            assertFalse(t.low(), "after $s s")
        }
    }

    @Test
    fun `parked-only updates must not preserve charging while driving away`() {
        for (parked in listOf<Int?>(null, 0)) {
            val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
            t.feed(1000.0, 20.0, 18.0, charging = 1)
            assertFalse(t.low())
            // 72 km/h, no speed field. Charging was reported once, parked=false is fresh.
            repeat(90) {
                val km = 20.0 + (it + 1) * 0.2
                t.feed(1010.0 + it * 10, km, 18.0 - (km - 20.0) * 0.46875, parked = parked)
            }
                assertTrue(t.low(), "after driving 18 km in 900 s, parked=$parked: ${t.status()}")
        }
    }

    @Test
    fun `restart must not buy a second quiet period for the same stop`() {
        val p = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val original = TripTracker(p)
        for (s in 0..470 step 5) original.feed(1000.0 + s, 20.0, 18.0, parked = 1)
        assertFalse(original.low())
        val restarted = TripTracker(p, original.correction, original.status().visits)
        for (s in 475..900 step 5) {
            original.feed(1000.0 + s, 20.0, 18.0, parked = 1)
            restarted.feed(1000.0 + s, 20.0, 18.0, parked = 1)
        }
        assertTrue(original.low(), "uninterrupted control")
        assertTrue(restarted.low(), "parked for 900 seconds without a charge, restarted once: ${restarted.status()}")
    }

    @Test
    fun `tiny new records must not count as another two point rise`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        for (s in 0..120 step 5) t.feed(1000.0 + s, 20.0, 18.0)
        for (s in 125..1800 step 5) {
            val value = 20.0 + (s / 300) * 0.1
            t.feed(1000.0 + s, 20.0, value)
        }
        assertTrue(t.low(), "last 2-point increase was over 1600 s ago; later rises total under 1 point: ${t.status()}")
    }

    @Test
    fun `two-point oscillation at one uninterrupted stop expires`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        for (s in 0..120 step 5) t.feed(1000.0 + s, 20.0, 18.0)
        for (s in 125..1800 step 5) t.feed(1000.0 + s, 20.0, if (s % 300 < 150) 18.0 else 20.0)
        assertTrue(t.low(), "a repeated old maximum must not restart the clock")
    }

    @Test
    fun `GPS noise 100 m after the last place does not end a planned charge without values and speeds`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        repeat(8) { t.feed(1000.0 + it * 5, 19.205 + it * 0.1, 18.4, null) }
        for (s in 5..1_800 step 5) {
            t.feed(1040.0 + s, if (s % 50 == 0) 20.011 else 20.0, null)
            if (s > 200) assertFalse(t.low(), "after $s s")
        }
    }

    @Test
    fun `silent minutes between values do not count, and give no new 8 minutes`() {
        val t = atPlannedCharge()
        for (s in 5..1_300 step 5) t.feed(1040.0 + s, 20.0, if (s in 301..900) null else 18.0, 0.0)
        assertTrue(t.low())
    }

    @Test
    fun `one value that is too low is no rise after it`() {
        val t = atPlannedCharge()
        for (s in 5..700 step 5) t.feed(1040.0 + s, 20.0, if (s == 500) 14.0 else 18.0, 0.0)
        assertTrue(t.low())
    }

    /** Seed 67367: the last place is 100 m before the charger, the phone tells no speed, and the charge is short. */
    @Test
    fun `a stop of three minutes is seen without speeds`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        repeat(8) { t.feed(1000.0 + it * 5, 19.205 + it * 0.1, 18.4, null) }
        for (s in 5..160 step 5) t.feed(1040.0 + s, if (s == 90) 20.01 else 20.0, 18.0, null)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    /** The car stands 5 minutes before it counts as "at another charger". They belong to the 10 minutes. */
    @Test
    fun `a stand beside the charger is quiet for 10 minutes from its beginning`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.4, 18.3, 60.0)
        for (s in 5..660 step 5) t.feed(1000.0 + s, 19.5, 18.2, 0.0)
        assertTrue(t.low())
    }

    @Test
    fun `a silent queue 300 m after a charge is no charger`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 40.0))
        t.feed(1000.0, 19.9, 20.0, 90.0)
        repeat(21) { t.feed(1005.0 + it * 30, 20.0, 20.0 + it * 0.4, 0.0) }
        repeat(6) { t.feed(1610.0 + it * 5, 20.05 + it * 0.05, 28.0, 36.0) }
        repeat(60) { t.feed(1640.0 + it * 5, 20.3, null, 0.0) }
        assertTrue(t.low(), "${t.status()}")
    }

    @Test
    fun `a jump of the position does not end a slow charge after its first 10 minutes`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        t.feed(1000.0, 19.8, 18.0, 30.0)
        for (s in 5..1_500 step 5) {
            t.feed(1000.0 + s, if (s < 1_300) 19.8 else 20.0, null)
            if (s % 60 == 5) t.feed(1002.0 + s, null, 18.0, charging = 1)
            if (s > 10) assertFalse(t.low(), "after $s s")
        }
    }

    /** Seed 61656. */
    @Test
    fun `a way round without positions is in the battery when the car is found again`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        for (i in 0..64) t.feed(1000.0 + i * 5, i * 0.125, 28.0 - i * 0.0625, 90.0)
        // 10 km in 400 s, and only 4 of them forward.
        for (i in 1..80) t.feed(1320.0 + i * 5, null, 24.0 - i * 0.0625)
        t.feed(1725.0, 12.0, 19.0, 90.0)
        for (i in 1..4) t.feed(1725.0 + i * 5, 12.0 + i * 0.125, 19.0 - i * 0.0625, 90.0)
        assertEquals(15.0, t.status().stops.first().arrivalPercent, 0.7)
    }

    /** Seed 77625. */
    @Test
    fun `a way back of less than a kilometre does not make the car look thirsty`() {
        val t = TripTracker(plan(chargerKm = 40, endKm = 60, start = 60.0))
        var utc = 1000.0
        var used = 0.0
        fun drive(from: Double, to: Double) = generateSequence(from) { it + if (to > from) 0.1 else -0.1 }.takeWhile { if (to > from) it <= to else it >= to }.forEach { t.feed(utc, it, 60.0 - used, 72.0); utc += 5; used += 0.047 }
        drive(0.0, 10.0)
        val before = t.status().correction.driving
        drive(9.9, 9.1)
        drive(9.2, 14.0)
        assertEquals(before, t.status().correction.driving, 0.05)
    }

    /** Seed 90591: to a charger and back on the same road, without values. */
    @Test
    fun `the way back on the same road takes from the battery too`() {
        val t = TripTracker(plan(chargerKm = 40, endKm = 60, start = 60.0))
        for (i in 0..80) t.feed(1000.0 + i * 5, i * 0.125, 60.0 - i * 0.0625, 90.0)
        for (i in 1..64) t.feed(1400.0 + i * 5, 10.0 - i * 0.125, null, 90.0)
        assertEquals(51.0, t.status().batteryPercent, 1.0)
    }

    /** Seed 90591: a new plan, then only values, and then only positions. */
    @Test
    fun `a value from the time before the first position counts`() {
        val t = TripTracker(plan(chargerKm = 40, endKm = 60, start = 60.0))
        // 10 km somewhere, and it is found 2 km after the start.
        for (i in 0..75) t.feed(1000.0 + i * 5, null, 60.0 - i * 0.0625)
        for (i in 0..10) t.feed(1385.0 + i * 5, 2.0 + i * 0.125, null, 90.0)
        assertEquals(37.5, t.status().stops.first().arrivalPercent, 1.0)
    }

    /** Seed 94085: two chargers 800 m apart, and no position on the way from one to the other. */
    @Test
    fun `the planned time of a charge begins when the car stands there`() {
        val base = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val second = at(20.8)
        val p = base.copy(stops = listOf(base.stops[0], base.stops[1], base.stops[1].copy(name = "Second", lat = second.lat, lon = second.lon, distanceM = 800.0), base.stops[2].copy(distanceM = 39_200.0)))
        val t = TripTracker(p)
        t.feed(1000.0, 19.9, 18.0, 60.0)
        for (s in 5..1_800 step 5) t.feed(1000.0 + s, 20.0, null, 0.0)
        // 200 seconds later it stands at the second one.
        for (s in 0..2_000 step 5) {
            t.feed(3000.0 + s, 20.8, null, 0.0)
            assertFalse(t.low(), "after $s s, ${t.status().visits}")
        }
    }

    /** Seed 117944. */
    @Test
    fun `four minutes on another road without positions do not make the car look thirsty`() {
        val t = TripTracker(plan(chargerKm = 40, endKm = 60, start = 60.0))
        for (i in 0..80) t.feed(1000.0 + i * 5, i * 0.125, 60.0 - i * 0.0625, 90.0)
        val before = t.status().correction.driving
        for (i in 1..48) t.feed(1400.0 + i * 5, null, 55.0 - i * 0.0625)
        for (i in 1..60) t.feed(1640.0 + i * 5, 10.8 + i * 0.125, 52.0 - i * 0.0625, 90.0)
        assertEquals(before, t.status().correction.driving, 0.04)
    }

    /** Seed 112029. Phones say a wrong speed now and then, also when the car tells nothing. */
    @Test
    fun `one wrong speed does not end a planned charge without values`() {
        val t = atPlannedCharge()
        for (s in 5..1_800 step 5) {
            t.feed(1040.0 + s, 20.0, null, if (s == 1_000) 12.0 else 0.0)
            assertFalse(t.low(), "after $s s")
        }
    }

    /** Seed 151435. Some cars say "charging" on a descent, and here it is the first sample on the way. */
    @Test
    fun `charging does not begin with a speed`() {
        val t = atPlannedCharge()
        for (s in 5..200 step 5) t.feed(1040.0 + s, 20.0, 18.0, 0.0)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
        t.feed(1245.0, 20.05, null, 40.0)
        t.feed(1246.0, null, 18.0, charging = 1)
        t.feed(1250.0, 20.1, 18.0, 40.0, charging = 1)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    /** Seed 152990: nothing at all from the phone for 10 minutes, in the middle of 20 without a position. */
    @Test
    fun `the way since the last value counts when the car is found again`() {
        val t = TripTracker(plan(chargerKm = 40, endKm = 60, start = 60.0))
        for (i in 0..120) t.feed(1000.0 + i * 5, null, 60.0 - i * 0.0625)
        // 15 km with values, and 15 km in silence.
        for (i in 0..10) t.feed(2200.0 + i * 5, 30.0 + i * 0.125, null, 90.0)
        assertEquals(41.0, t.status().stops.first().arrivalPercent, 1.5)
    }

    /** Seed 157010: the first word about charging comes right after a wrong speed of the standing phone. */
    @Test
    fun `charging begins also after one wrong speed`() {
        val t = atPlannedCharge()
        for (s in 5..1_200 step 5) {
            t.feed(1040.0 + s, 20.0, null, if (s == 600) 12.0 else 0.0)
            if (s >= 600 && s % 60 == 0) t.feed(1041.0 + s, null, 19.0, charging = 1)
            assertFalse(t.low(), "after $s s")
        }
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
    }

    /** The same when it is the only word for a minute. */
    @Test
    fun `the first charging flag counts at once at the place of the stand`() {
        val t = atPlannedCharge()
        for (s in 5..300 step 5) t.feed(1040.0 + s, 20.0, null, 0.0)
        t.feed(1345.0, 20.0, null, 12.0)
        t.feed(1346.0, null, 19.0, charging = 1)
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
    }

    /** Seed 179132: the phone told no speed on the way in, so its last place is 60 m before the charger, on the way out. */
    @Test
    fun `charging does not begin on the way out, also past the last place on the way in`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        repeat(8) { t.feed(1000.0 + it * 5, 19.24 + it * 0.1, 18.4, null) }
        for (s in 0..140 step 5) t.feed(1040.0 + s, 20.0, 18.0, 0.0)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
        t.feed(1183.0, 19.94, null, 40.0)
        t.feed(1184.0, null, 18.0, charging = 1)
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    /** Seed 178204. A queue before the charger is quiet like the charger, but it does not use up the time of the charge. */
    @Test
    fun `the planned time begins at the charger and not in the queue before it`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 34.0))
        t.feed(1000.0, 19.4, 24.3, 60.0)
        for (s in 5..1_800 step 5) t.feed(1000.0 + s, 19.5, null, 0.0)
        // No speed on the last metres, and nothing that looks like driving on without a charge.
        t.feed(2805.0, 20.0, null, 0.0)
        for (s in 5..2_000 step 5) {
            t.feed(2805.0 + s, 20.0, null, 0.0)
            assertFalse(t.low(), "after $s s")
        }
    }

    /** From four walks with the app: no value of the car at all, and the driver types the battery at the charger. */
    @Test
    fun `a typed value that is higher than the battery on arrival is a charge`() {
        for (early in listOf(false, true)) {
            val t = TripTracker(plan(chargerKm = 4, endKm = 24, start = 12.0))
            for (i in 0..32) {
                t.feed(1000.0 + i * 5, i * 0.125, null, 90.0)
                // Also when the driver has typed one on the way.
                if (early && i == 8) t.add(LiveSample(1040.0, 11.5, source = "manual"))
            }
            for (s in 5..180 step 5) t.feed(1160.0 + s, 4.0, null, 0.0)
            assertEquals(StopVisit.UNSURE, t.status().visits[1])
            assertEquals(10.0, t.status().batteryPercent, 0.6)
            val here = at(4.0)
            t.add(LiveSample(1343.0, 18.0, lat = here.lat, lon = here.lon, source = "manual"))
            assertEquals(StopVisit.CHARGED, t.status().visits[1], "early $early")
            for (i in 1..60) {
                t.feed(1345.0 + i * 5, 4.0 + i * 0.125, null, 90.0)
                assertNull(t.unseenCharge, "after ${i * 125} m")
            }
        }
    }

    @Test
    fun `one point more with each tap is a charge too`() {
        val t = atPlannedCharge()
        for (s in 5..180 step 5) t.feed(1040.0 + s, 20.0, null, 0.0)
        val now = t.status().batteryPercent
        for (i in 1..8) t.add(LiveSample(1220.0 + i, now + i, source = "manual"))
        assertEquals(StopVisit.CHARGED, t.status().visits[1])
    }

    @Test
    fun `a typed value at the charger as expected is no charge`() {
        val t = atPlannedCharge()
        for (s in 5..180 step 5) t.feed(1040.0 + s, 20.0, null, 0.0)
        t.add(LiveSample(1221.0, 20.0, source = "manual"))
        assertEquals(StopVisit.UNSURE, t.status().visits[1])
    }

    /** A walk with a simulated dongle: seconds, metres, km/h and battery. 1.7 km to the charger, planned 11.3% there, and the car needs ten times that. */
    private val shortWay =
            "0.0/0/0/12.0 3.1/4/0/12.0 5.2/6/0/12.0 8.9/54/47/12.0 10.0/69/49/11.8 14.0/125/48/11.6 17.0/166/48/11.5 21.4/227/54/11.3 24.0/263/54/11.1 " +
            "25.2/281/52/10.9 29.7/343/47/10.7 33.6/396/50/10.5 38.4/463/48/10.4 41.5/507/53/10.2 45.1/556/48/10.0 46.4/575/54/9.8 49.3/615/54/9.6 50.9/636/52/9.4 " +
            "55.1/695/53/9.3 56.2/710/49/9.1 57.4/727/52/8.9 59.8/760/54/8.7 62.3/795/52/8.5 66.8/857/48/8.4 70.0/901/54/8.2 73.1/945/49/8.0 75.2/973/52/7.8 " +
            "77.0/998/51/7.6 80.2/1043/50/7.4 81.7/1064/51/7.3 86.4/1128/49/7.1 88.7/1161/53/6.9 92.0/1207/48/6.7 93.1/1221/52/6.5 95.5/1254/50/6.3 97.5/1283/51/6.2 " +
            "101.5/1337/48/6.0 102.8/1356/54/6.0 107.4/1420/46/6.0 110.7/1465/52/6.0 113.3/1501/52/6.0 118.1/1568/51/6.0 120.7/1583/18/6.0 122.7/1594/17/6.0 124.1/1602/18/6.0 " +
            "128.5/1626/20/6.0 132.7/1649/23/6.0 137.0/1673/16/6.0 141.7/1699/17/6.0 145.7/1718/6/6.0 150.1/1719/0/6.0"

    @Test
    fun `a car that empties fast warns also on a way shorter than the first comparison`() {
        val t = TripTracker(plan(chargerKm = 2, endKm = 22, start = 12.24))
        var under = 0.0
        var warned = 0.0
        for (row in shortWay.split(" ")) {
            val (s, metres, kmh, soc) = row.split("/").map { it.toDouble() }
            t.feed(1000 + s, 0.28 + metres / 1000, null, kmh)
            t.add(LiveSample(1001 + s, soc, power = if (kmh > 5) 21.6 else 0.0, isCharging = 0))
            if (soc < 10 && under == 0.0) under = s
            if (t.low() && warned == 0.0) warned = s
            // The forecast never leaves the battery that the car tells.
            assertTrue(t.status().stops.first().arrivalPercent <= soc + 2.1, "after $s s: car $soc, ${t.status().stops.first().arrivalPercent}")
        }
        assertTrue(under > 0 && warned in under..under + 40, "below 10% after $under s, and warned after $warned s")
    }

    @Test
    fun `a car that needs 40 percent more warns early on 20 km`() {
        val start = 11.3 + 20 * 150 / 320.0
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = start))
        val warned = (0..160).first { i ->
            val km = i * 0.125
            t.feed(1000.0 + i * 5, km, null, 90.0)
            // In the steps of the real car.
            t.add(LiveSample(1001.0 + i * 5, Math.round((start - km * 150 / 320 * 1.4) / 0.44) * 0.44, power = 18.9))
            t.low()
        } * 0.125
        assertTrue(warned < 13, "warned after $warned km")
    }

    private fun TripTracker.lowStop() = status().notices.firstOrNull { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }?.stopIndex

    /**
     * From a walk with a simulated dongle: the warning for the charger went on as one for the stop after it. Each drive differs in the battery at
     * arrival, the noise of the positions, the place of the car park, and when the last value comes.
     */
    @Test
    fun `a car that stands at a charger gets no new low warning for what comes after it`() {
        var warnedBefore = 0
        for (seed in 1..400) {
            val random = Random(seed)
            val arrives = random.nextDouble(2.0, 15.0)
            val km = random.nextInt(2, 25)
            val planned = random.nextDouble(11.0, 16.0)
            val start = planned + km * 150 / 320.0
            val noise = random.nextDouble(0.0, 0.03)
            val park = random.nextDouble(-0.15, 0.15)
            val told = random.nextBoolean()
            // The last value before the arrival, or up to 6 minutes after it. The battery does not rise in this time.
            val lastValueS = random.nextInt(-120, 360)
            val t = TripTracker(plan(chargerKm = km, endKm = km + random.nextInt(8, 60), start = start))
            var utc = 1000.0
            fun step(at: Double, kmh: Double, soc: Double?) {
                utc += 5
                t.feed(utc, at + random.nextDouble(-noise, noise), null, kmh.takeIf { told })
                if (soc != null) t.add(LiveSample(utc + 1, soc, isCharging = 0))
            }
            val steps = km * 8
            for (i in 0..steps) step(km * i / steps.toDouble(), 90.0, (start + (arrives - start) * i / steps).takeIf { (i - steps) * 5 <= lastValueS })
            if (t.lowStop() == 1) warnedBefore++
            for (s in 5..600 step 5) {
                step(km + park, 0.0, arrives.takeIf { s <= lastValueS })
                val low = t.lowStop()
                // For the charger itself it may stay on, until the tracker knows that the car is there.
                if (low == 2) fail("seed $seed: arrived with $arrives, $s s at the charger, park $park, noise $noise, speed $told, last value at $lastValueS s: ${t.status().visits} ${t.status().notices}")
            }
            // It drives off without a charge. Then a true one comes at once.
            val rest = t.status().stops.last().arrivalPercent
            for (i in 1..8) step(km + 0.125 * i, 90.0, arrives - i * 0.06)
            if (rest < 5) assertEquals(2, t.lowStop(), "seed $seed: it left with $arrives and needs more")
        }
        assertTrue(warnedBefore > 100, "only $warnedBefore of the drives had a warning before the charger")
    }

    /** A slow charge that the car does not tell. The battery needs 15 minutes for a point. */
    @Test
    fun `the word of the driver that it charges counts until the car moves`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 28.0))
        for (i in 0..160) t.feed(1000.0 + i * 5, i * 0.125, 28.0 - i * 0.14, 90.0)
        for (s in 5..880 step 5) t.feed(1800.0 + s, 20.0, 5.6, 0.0)
        assertTrue(t.low(), "after 14 minutes without a charge")
        val here = at(20.0)
        t.add(LiveSample(2681.0, lat = here.lat, lon = here.lon, isCharging = 1, source = "manual"))
        for (s in 5..1_800 step 5) {
            t.feed(2681.0 + s, 20.0, 5.6 + s / 900, 0.0)
            assertFalse(t.low(), "$s s after the tap")
        }
        for (i in 1..8) t.feed(4490.0 + i * 5, 20.0 + i * 0.125, 7.5, 90.0)
        assertTrue(t.low(), "it left with too little")
    }

    /** The phone had no position for 7 minutes, or the app was closed, and then it is at the charger. It needs 2 minutes to know that the car stands. */
    @Test
    fun `a car found at a planned charger gets no low warning for the stop after it`() {
        for (restarted in listOf(false, true)) for (told in listOf(false, true)) for (beside in listOf(0.0, 0.12)) {
            val name = "restarted $restarted, speed $told, $beside km beside it"
            val p = plan(chargerKm = 20, endKm = 60, start = 24.0)
            var t = TripTracker(p)
            for (i in 0..136) t.feed(1000.0 + i * 5, i * 0.125, 24.0 - i * 0.12, 90.0)
            if (restarted) t = TripTracker(p, t.correction, null).also { new -> new.take(t.status().visits) }
            for (s in 0..500 step 5) {
                t.feed(2100.0 + s, 20.0 + beside + s % 10 / 1000.0, 5.0, 0.0.takeIf { told })
                assertNotEquals(2, t.lowStop(), "$name: $s s after it was found, ${t.status().visits}")
            }
            for (i in 1..8) t.feed(2600.0 + i * 5, 20.12 + i * 0.125, 5.0 - i * 0.06, 90.0)
            assertEquals(2, t.lowStop(), "$name: it left with too little")
        }
    }

    @Test
    fun `a car found on its way past the charger is warned as before`() {
        for (told in listOf(false, true)) {
            val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 24.0), known = null)
            for (i in 0..12) t.feed(2100.0 + i * 5, 20.02 + i * 0.125, 5.0, 90.0.takeIf { told })
            assertEquals(2, t.lowStop(), "speed $told: ${t.status().visits}")
        }
    }

    /** Seed 206646. The phone tells no speed, and the car leaves the charger without a charge. */
    @Test
    fun `a queue 300 m after the charger keeps the low warning, also without speeds`() {
        val t = TripTracker(plan(chargerKm = 20, endKm = 60, start = 24.0))
        for (i in 0..160) t.feed(1000.0 + i * 5, i * 0.125, 24.0 - i * 0.09, null)
        for (s in 5..200 step 5) t.feed(1800.0 + s, 20.0, 9.0, null)
        for (i in 1..5) t.feed(2000.0 + i * 5, 20.0 + i * 0.06, 9.0, null)
        for (s in 5..600 step 5) {
            t.feed(2025.0 + s, 20.3, 8.8, null)
            if (s > 20) assertEquals(2, t.lowStop(), "$s s in the queue, ${t.status().visits}")
        }
    }
}
