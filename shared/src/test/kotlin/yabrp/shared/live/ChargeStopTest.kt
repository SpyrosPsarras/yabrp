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
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The first charge stop of the first real drive, on a made-up road. The road passes the charger, turns 350 m later and comes back to it.
 * The way out is the same road, and then it goes on to the north.
 */
class ChargeStopTest {
    private class P(val east: Double, val north: Double)

    private val wayIn = listOf(P(0.0, 0.0), P(0.0, 20.0), P(0.0, 20.35), P(0.06, 20.35), P(0.06, 20.0))
    private val wayOut = listOf(P(0.06, 20.0), P(0.06, 20.35), P(0.0, 20.35), P(0.0, 20.6), P(0.0, 60.0))

    private fun P.latLon() = at(north, east)
    private fun List<P>.km() = zipWithNext { a, b -> hypot(b.east - a.east, b.north - a.north) }.sum()

    /** 0.47 points for each km. It arrives with about 18% and leaves with 70%. */
    private val use = 150 / 320.0
    private val plan = run {
        val (first, second) = wayIn.km() to wayOut.km()
        val pieces = ((first + second) * 10).roundToInt()
        val profile = EnergyProfile(
            BATTERY_WH, 10.0, List(pieces) { 100 }, List(pieces) { 100 }, List(pieces) { 4 }, List(pieces) { 8 }, List(pieces) { 5 }, List(pieces) { 0 }, List(pieces) { 2 }, List(pieces + 1) { 0 },
        )
        val arrive = 28.0 - first * use
        fun stop(kind: StopKind, name: String, place: LatLon, km: Double) = PlanStop(kind, name, place.lat, place.lon, km * 1000, km / 90 * 60)
        Plan(
            PlanStatus.OK,
            stops = listOf(
                stop(StopKind.ORIGIN, "Start", at(0.0), 0.0).copy(departurePercent = 28.0),
                stop(StopKind.CHARGER, "Charger", at(20.0, 0.04), first).copy(arrivalPercent = arrive, departurePercent = 70.0, chargeMinutes = 25.0, minimumPercent = 10.0),
                stop(StopKind.DESTINATION, "End", at(60.0), second).copy(arrivalPercent = 70 - second * use, minimumPercent = 10.0),
            ),
            polyline = encodePolyline((wayIn + wayOut.drop(1)).map { it.latLon() }),
            battery = listOf(BatteryPoint(0.0, 28.0), BatteryPoint(first * 1000, arrive), BatteryPoint(first * 1000 + 1, 70.0), BatteryPoint((first + second) * 1000, 70 - second * use)),
            profile = profile,
        )
    }
    private val steps = mutableListOf<LiveStep>()
    private val tracker = TripTracker(plan, onStep = steps::add)
    private var utc = 1_000.0
    private var percent = 28.0
    private var dongle = true
    private val status get() = tracker.status()
    private var here = P(0.0, 0.0)

    private fun sample() = here.latLon().let { tracker.add(LiveSample(utc, percent.roundToInt().toDouble().takeIf { dongle }, lat = it.lat, lon = it.lon)) }

    private fun drive(vararg to: P, kmh: Double = 60.0, each: () -> Unit = {}) {
        for (next in to) {
            val (from, km) = here to hypot(next.east - here.east, next.north - here.north)
            val count = (km / (kmh / 3600 * 5)).toInt() + 1
            for (i in 1..count) {
                here = P(from.east + (next.east - from.east) * i / count, from.north + (next.north - from.north) * i / count)
                utc += 5
                percent -= km / count * use
                sample()
                each()
            }
        }
    }

    private fun stand(minutes: Int) = repeat(minutes * 12) { utc += 5; sample() }

    private fun quiet() {
        assertEquals(emptyList(), status.notices, "${here.north} $status")
        assertFalse(status.offRoute, "$status")
        assertEquals(1, status.stops.first().index)
        assertTrue(status.expectedPercent < 29, "it expects a charge that did not happen at ${here.north}: $status")
    }

    @Test
    fun `past the entrance, round, back and a charge without a value`() {
        drive(P(0.0, 20.35), each = ::quiet)
        assertEquals(1, status.chargeStop)
        // He misses the turn and drives on, which is the way out of the charger.
        drive(P(0.0, 21.4), each = ::quiet)
        assertTrue(status.pastChargeStop && status.passedChargeStop == null, "$status")
        assertEquals(1_400.0, status.chargeStopM!!, 20.0)
        assertEquals(plan.stops[1].distanceM, status.openEndM)
        assertTrue(status.distanceM <= status.openEndM!!)
        drive(P(0.0, 20.35), P(0.06, 20.35), P(0.06, 20.0), kmh = 30.0) {
            quiet()
            assertTrue(status.expectedPercent > 17, "$status")
        }
        assertFalse(status.pastChargeStop)
        dongle = false
        stand(25)
        assertNull(status.chargeStop, "it has been there")
        assertNull(status.openEndM)
        percent = 65.0
        drive(P(0.06, 20.35), P(0.0, 20.35), P(0.0, 22.0))
        assertEquals(1, tracker.unseenCharge)
        assertFalse(tracker.instead)
        assertEquals(2, status.stops.first().index)
        // Nobody knows about the charge yet, so it counts without it. With the answer it is right.
        assertTrue(status.batteryPercent < 20)
        near(percent, tracker.afterCharge(65.0), 0.5)
    }

    @Test
    fun `clearly gone is a passed charger, and its charge is not expected`() {
        drive(P(0.0, 21.9), kmh = 90.0, each = ::quiet)
        drive(P(0.0, 24.0), kmh = 90.0)
        assertEquals(1, status.passedChargeStop)
        assertNull(status.chargeStop)
        assertEquals(2, status.stops.first().index)
        assertTrue(status.expectedPercent < 20, "$status")
        // 17% are not enough for the 36 km that are left and the minimum of 10%.
        assertEquals(NoticeKind.LOW_ARRIVAL, status.notices.single().kind)
        near(percent - 36 * use, status.stops.first().run { arrivalPercent - missingPercent }, 2.5)
        assertEquals(1, steps.count { it.kind == StepKind.PASSED })
    }

    @Test
    fun `another charger near the planned one counts, and the question says so`() {
        drive(P(0.0, 20.6))
        dongle = false
        stand(20)
        assertNull(status.chargeStop)
        percent = 60.0
        drive(P(0.0, 23.0))
        assertEquals(1, tracker.unseenCharge)
        assertTrue(tracker.instead)
        assertEquals(emptyList(), status.notices.filter { it.kind == NoticeKind.OFF_ROUTE })
        dongle = true
        drive(P(0.0, 24.0))
        assertNull(tracker.unseenCharge)
        near(percent, status.batteryPercent, 1.0)
    }

    @Test
    fun `a charge that the dongle sees needs no stop at the charger itself`() {
        drive(P(0.0, 20.6))
        repeat(60) { utc += 5; percent += 0.5; sample() }
        assertNull(status.chargeStop)
        drive(P(0.0, 23.0))
        assertNull(status.passedChargeStop)
        assertEquals(2, status.stops.first().index)
    }

    @Test
    fun `a wait at a crossing beside the charger is no stop there`() {
        drive(P(0.0, 20.6))
        stand(3)
        assertEquals(1, status.chargeStop)
        drive(P(0.0, 20.35), P(0.06, 20.35), P(0.06, 20.05), each = ::quiet)
    }

    @Test
    fun `a phone that repeats its last position is no stand while the car drives`() {
        drive(P(0.0, 20.35), P(0.06, 20.35), P(0.06, 20.1))
        // In a tunnel, 100 m before the charger.
        val stuck = here.latLon()
        repeat(40) {
            utc += 5
            percent -= 0.03
            tracker.add(LiveSample(utc, percent.roundToInt().toDouble(), lat = stuck.lat, lon = stuck.lon, speed = 60.0))
        }
        assertEquals(1, status.chargeStop)
        // With the same positions and no speed it stands.
        repeat(40) { utc += 5; tracker.add(LiveSample(utc, percent.roundToInt().toDouble(), lat = stuck.lat, lon = stuck.lon, speed = 0.0)) }
        assertNull(status.chargeStop)
    }

    @Test
    fun `the driver can go on without it`() {
        drive(P(0.0, 20.35))
        tracker.goOn()
        assertNull(status.chargeStop)
        assertNull(status.passedChargeStop)
        assertEquals(2, status.stops.first().index)
        drive(P(0.0, 22.0))
        assertTrue(status.expectedPercent < 20 && !status.offRoute, "$status")
    }

    @Test
    fun `a tracker that starts behind a charger does not wait for it`() {
        val late = TripTracker(plan)
        for (i in 0..5) at(40.0 + i * 0.1).let { late.add(LiveSample(5_000.0 + i * 5, 55.0, lat = it.lat, lon = it.lon)) }
        assertNull(late.status().chargeStop)
        assertNull(late.status().passedChargeStop)
        near(41_100.0, late.status().distanceM, 500.0)
        assertEquals(yabrp.shared.api.StopVisit.UNSURE, late.status().visits[1])
        assertTrue(late.status().expectedPercent < 15, "nobody saw a charge: ${late.status()}")
    }

    @Test
    fun `a low battery stays a warning while the car looks for the charger`() {
        // The plan was made with 28%, but the real car has 15% at departure.
        percent = 15.0
        drive(P(0.0, 18.0))
        assertTrue(status.notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }, "The approach must already warn")
        drive(P(0.0, 20.35), P(0.0, 21.4))
        assertTrue(status.batteryPercent < 6.0)
        assertTrue(status.notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }, "The low battery did not improve, and the missed charger is now 1.4 km behind: $status")
    }

    @Test
    fun `who turns round on the way in has not passed the charger`() {
        drive(P(0.0, 20.35), P(0.06, 20.35), P(0.06, 20.0))
        // No wait, no charge. Return south on the approach road instead of going on north.
        drive(P(0.06, 20.35), P(0.0, 20.35), P(0.0, 18.5))
        assertEquals(1, status.chargeStop, "Only the way in has been driven, so this is not a passed charger: $status")
    }

    @Test
    fun `no position is no stop`() {
        drive(P(0.0, 20.6))
        repeat(80) { utc += 5; percent -= 0.03; tracker.add(LiveSample(utc, percent, speed = 90.0)) }
        assertEquals(1, status.chargeStop, "No position or stop evidence arrived, but the car consumed energy at 90 kmh: $status")
    }

    @Test
    fun `a gap over the stop is no charge`() {
        drive(P(0.0, 19.0))
        utc += 600
        here = P(0.0, 25.0)
        percent -= 6 * use
        sample()
        assertTrue(status.expectedPercent < 25.0, "No stop and no charge happened during the gap: $status")
    }

    @Test
    fun `a wait at the charger is no charge`() {
        drive(P(0.0, 20.35), P(0.06, 20.35), P(0.06, 20.0))
        dongle = false
        stand(10)
        drive(P(0.06, 20.35), P(0.0, 20.35), P(0.0, 23.0))
        assertTrue(status.expectedPercent < 25.0, "The car waited, but never charged: $status")
    }

    @Test
    fun `one charge is one stop`() {
        val base = plan(chargerKm = 20, endKm = 60, start = 28.0)
        val secondPlace = at(20.8)
        val nearbyStops = base.copy(stops = listOf(base.stops[0], base.stops[1], base.stops[1].copy(name = "Second charger", lat = secondPlace.lat, lon = secondPlace.lon, distanceM = 800.0), base.stops[2].copy(distanceM = 39_200.0)))
        val other = TripTracker(nearbyStops)
        val car = TestCar(other, nearbyStops.profile!!, 28.0)
        other.add(car.sample())
        car.drive(20.0)
        car.stand(0.25, kw = -10.0, isCharging = 1)
        assertEquals(2, other.status().chargeStop, "The car has not visited or stood at the second station 800 m ahead")
    }
}
