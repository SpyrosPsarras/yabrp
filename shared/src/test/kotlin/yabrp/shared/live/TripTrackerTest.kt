package yabrp.shared.live

import yabrp.shared.plan.EnergyProfile
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import yabrp.shared.api.LiveSample
import yabrp.shared.api.NoticeKind
import yabrp.shared.plan.Correction
import yabrp.shared.plan.Plan
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TripTrackerTest {
    private val steps = mutableListOf<LiveStep>()

    private fun car(plan: Plan = plan(), correction: Correction = plan.correction) =
        TestCar(TripTracker(plan, correction, onStep = steps::add), plan.profile!!, plan.stops.first().departurePercent!!).apply { tracker.add(sample()) }

    private val TestCar.status get() = tracker.status()
    private val TestCar.driving get() = status.correction.driving
    private val TestCar.next get() = status.stops.first()

    @Test
    fun `a trip as planned changes nothing`() {
        val car = car()
        car.drive(98.0) {
            near(1.0, car.driving, 0.05, "at ${car.km} km")
            assertEquals(emptyList(), car.status.notices)
        }
        near(car.status.expectedPercent, car.percent, 0.3)
        near(car.next.plannedPercent, car.next.arrivalPercent, 1.0)
        assertFalse(car.status.replan)
    }

    @Test
    fun `it learns that the car needs more, and applies it to the road ahead`() {
        val car = car()
        car.drive(50.0, driving = 1.2)
        near(1.2, car.driving, 0.05)
        // 100 km at 90 + 1.2 x 130 Wh are 55%, not 46.9%.
        near(90 - 100 * (20 + 1.2 * 130) / 320, car.next.arrivalPercent, 1.5)
        near(80 - 80 * (20 + 1.2 * 130) / 320, car.status.stops[1].arrivalPercent, 2.5)
    }

    @Test
    fun `the first hundred metres change nothing, and the trust grows with the road`() {
        val car = car()
        car.drive(1.9, driving = 1.5)
        assertEquals(1.0, car.driving)
        assertEquals(0.0, car.status.correction.trust)
        car.drive(10.0, driving = 1.2)
        val early = car.status.correction
        car.drive(50.0, driving = 1.2)
        assertTrue(early.driving in 1.0..1.2, "$early")
        assertTrue(car.status.correction.trust > early.trust + 0.2)
    }

    @Test
    fun `a climb first or a descent first is not bad driving`() {
        val up: (Double) -> Double = { km -> minOf(km, 30.0) * 30 - (km - 30).coerceIn(0.0, 30.0) * 30 }
        for (height in listOf(up, { km: Double -> 900 - up(km) })) {
            val car = car(plan(heightM = height))
            car.drive(98.0) { near(1.0, car.driving, 0.07, "at ${car.km} km") }
            assertTrue(steps.none { it.kind == StepKind.WARNING }, "$steps")
        }
    }

    @Test
    fun `heating while standing is not bad driving`() {
        val car = car()
        car.drive(40.0)
        val before = car.driving
        car.stand(minutes = 60.0, kw = 3.0)
        assertEquals(before, car.driving)
        near(car.percent, car.status.batteryPercent, 0.5)
        near(car.percent - 60 * 150 / 320.0, car.next.arrivalPercent, 1.5)
        car.drive(80.0)
        near(1.0, car.driving, 0.05)
    }

    @Test
    fun `charging teaches nothing, and the next leg starts with what is really in the battery`() {
        val car = car()
        car.drive(100.0)
        val before = car.driving
        car.stand(minutes = 6.0, kw = -30.0, isCharging = 1)
        assertEquals(before, car.driving)
        // Nobody knows with how much it leaves, so it counts what is there now. And that is no warning at the charger.
        near(car.percent - 80 * 150 / 320.0, car.status.stops.last().arrivalPercent, 1.5)
        assertEquals(emptyList(), car.status.notices)
        // It leaves too early.
        val left = car.percent
        car.drive(103.0)
        near(left - 80 * 150 / 320.0, car.status.stops.single().arrivalPercent, 1.5)
        assertEquals(listOf(NoticeKind.LOW_ARRIVAL), car.status.notices.map { it.kind })
    }

    @Test
    fun `without any battery value it follows the plan`() {
        val car = car()
        car.shows = { null }
        car.drive(50.0)
        near(car.percent, car.status.batteryPercent, 1.0)
        near(90 - 100 * 150 / 320.0, car.status.stops.first().arrivalPercent, 1.0)
        car.stand(minutes = 6.0, kw = 0.0)
        near(car.percent, car.status.batteryPercent, 1.0, "after a long red light")
        car.drive(90.0)
        near(car.percent, car.status.batteryPercent, 1.0)
        assertEquals(emptyList(), car.status.notices)
        assertFalse(car.status.batteryLive)
    }

    /** The driver reads the dashboard and types it. */
    private fun TestCar.type(value: Double = Math.round(percent).toDouble()) = tracker.add(LiveSample(utc, value, source = "manual"))

    @Test
    fun `typed values teach the consumption, also at a stop and without any dongle`() {
        for (stops in listOf(false, true)) {
            val car = car()
            car.shows = { null }
            var i = 0
            for (km in listOf(20.0, 40.0, 60.0)) {
                car.drive(km, driving = 1.3)
                if (stops) car.stand(minutes = 4.0, kw = 0.0)
                car.type()
                near(car.percent, car.status.batteryPercent, 0.6, "typed ${i++}")
                assertTrue(car.status.batteryLive)
            }
            near(1.3, car.driving, 0.12, "stops $stops")
            val arrival = car.percent - 40 * (1.3 * 130 + 20) / 320
            near(arrival, car.status.stops.first().arrivalPercent, 2.5, "stops $stops")
            car.drive(80.0, driving = 1.3)
            assertFalse(car.status.batteryLive)
            near(car.percent, car.status.batteryPercent, 1.5, "stops $stops")
        }
    }

    @Test
    fun `a typed value far from the estimate counts at once and teaches nothing`() {
        val car = car()
        car.shows = { null }
        car.drive(5.0)
        car.type(60.0)
        near(60.0, car.status.batteryPercent, 0.01)
        near(1.0, car.driving, 0.001)
        car.drive(25.0)
        near(60 - 20 * 150 / 320.0, car.status.batteryPercent, 0.5)
    }

    /** From km 40 to km 60 the road is a ferry. The car is off on board, and the ship leaves the drawn line. */
    private fun sail(car: TestCar, eastKm: Double, minutes: Int) {
        repeat(minutes * 12) {
            car.km = 40 + 20.0 * it / (minutes * 12)
            car.utc += 5
            car.tracker.add(car.sample(eastKm = eastKm * sin(it * 3.14 / (minutes * 12))).copy(soc = null, isCharging = null))
        }
        car.km = 60.0
    }

    @Test
    fun `on a ferry the battery stays, nothing warns, and the drive goes on after the port`() {
        for (dongle in listOf(true, false)) {
            val car = car(ferryPlan())
            if (!dongle) car.shows = { null }
            car.drive(40.0)
            val before = car.status.batteryPercent
            // The queue is longer than planned.
            car.shows = { null }
            car.stand(minutes = 50.0, kw = 0.0)
            sail(car, eastKm = 6.0, minutes = 60)
            assertFalse(car.status.offRoute)
            near(before, car.status.batteryPercent, 1.0, "dongle $dongle")
            assertEquals(emptyList(), car.status.notices)
            val driving = car.driving
            if (dongle) car.shows = { it }
            car.drive(75.0)
            near(car.percent, car.status.batteryPercent, 1.0, "dongle $dongle")
            near(driving, car.driving, 0.05, "the wait is not bad driving")
            assertEquals(emptyList(), car.status.notices)
        }
    }

    @Test
    fun `below deck there is no GPS, and the car comes back at the other port`() {
        val car = car(ferryPlan())
        car.drive(40.0)
        val before = car.status.batteryPercent
        car.km = 60.0
        car.utc += 3 * 3600
        car.shows = { null }
        car.drive(61.0)
        near(before, car.status.batteryPercent, 1.5)
        near(61_000.0, car.status.distanceM, 700.0)
    }

    @Test
    fun `a car that drives away from the port is off the route`() {
        val car = car(ferryPlan())
        car.drive(40.0)
        repeat(20) {
            car.utc += 60
            car.tracker.add(car.sample(eastKm = 2.0 * it))
        }
        assertTrue(car.status.offRoute)
    }

    @Test
    fun `waiting at a charger without a battery value is no charge`() {
        val car = car()
        car.drive(99.9)
        val before = car.status.batteryPercent
        car.shows = { null }
        // 20 minutes behind another car.
        car.stand(minutes = 20.0, kw = 0.0)
        assertTrue(car.status.batteryPercent <= before + 0.1, "$before -> ${car.status.batteryPercent}")
        assertNull(car.tracker.unseenCharge, "it is still there")
        car.drive(105.0)
        assertEquals(1, car.tracker.unseenCharge)
        // 43% are not enough for the next 75 km with the minimum of 15%.
        assertTrue(car.status.stops.first().arrivalPercent < 15, "${car.status}")
        assertEquals(NoticeKind.LOW_ARRIVAL, car.status.notices.single().kind)
        // The driver answers 5 km later: it was a charge to 80%.
        near(80 - 5 * 150 / 320.0, car.tracker.afterCharge(80.0), 0.3)
        car.tracker.add(car.sample().copy(utc = car.utc + 1, soc = car.tracker.afterCharge(80.0), source = "manual"))
        assertNull(car.tracker.unseenCharge)
        near(80 - 5 * 150 / 320.0, car.status.batteryPercent, 0.3)
        assertEquals(emptyList(), car.status.notices)
    }

    @Test
    fun `after a charge that the car was silent about, its next value counts at once`() {
        val car = car()
        car.drive(100.0)
        car.shows = { null }
        car.stand(minutes = 30.0, kw = -30.0)
        assertFalse(car.status.batteryLive)
        car.percent = 74.0
        val driving = car.driving
        car.shows = { it }
        car.drive(101.0)
        near(car.percent, car.status.batteryPercent, 0.5)
        assertEquals(driving, car.driving)
        assertNull(car.tracker.unseenCharge)
    }

    @Test
    fun `one wrong battery value does not count, three in a row do`() {
        val car = car()
        car.drive(30.0)
        val before = car.status
        for (wrong in listOf(0.0, 100.0, 71.0 - 20)) {
            car.utc += 5
            car.tracker.add(car.sample().copy(soc = wrong))
            near(before.batteryPercent, car.status.batteryPercent, 1.0)
            assertEquals(before.correction, car.status.correction)
            car.drive(car.km + 0.2)
        }
        assertEquals(3, steps.count { it.kind == StepKind.REJECTED })
        car.percent -= 20
        car.drive(car.km + 0.5)
        near(car.percent, car.status.batteryPercent, 1.0)
        near(1.0, car.driving, 0.05)
    }

    @Test
    fun `impossible and old samples are dropped`() {
        val car = car()
        car.drive(5.0)
        assertFalse(car.tracker.add(LiveSample(car.utc - 60, 50.0)))
        assertFalse(car.tracker.add(LiveSample(car.utc + 5, soc = -6.0)))
        assertFalse(car.tracker.add(LiveSample(car.utc + 5, lat = 99.0, lon = 10.0)))
        assertFalse(car.tracker.add(LiveSample(car.utc + 5)))
        assertFalse(car.tracker.add(LiveSample(null, 80.0)))
        near(car.percent, car.status.batteryPercent, 1.0)
    }

    @Test
    fun `a gap in the data while driving still teaches`() {
        val car = car()
        car.drive(20.0, driving = 1.2)
        car.drive(80.0, driving = 1.2, silent = true)
        car.drive(84.0, driving = 1.2)
        near(1.2, car.driving, 0.05)
        near(car.percent, car.status.batteryPercent, 1.0)
    }

    @Test
    fun `a gap with a charge or a long stop in it does not`() {
        for (kw in listOf(-12.0, 4.0)) {
            val car = car()
            car.drive(40.0)
            car.drive(45.0, silent = true)
            car.stand(30.0, kw, silent = true)
            car.drive(50.0, silent = true)
            car.drive(60.0)
            near(1.0, car.driving, 0.05, "$kw kW")
            near(car.percent, car.status.batteryPercent, 1.0)
        }
    }

    @Test
    fun `faster driving is seen as speed, not as a bad car`() {
        val car = car()
        car.drive(60.0, kmh = 105.0)
        near(1.0, car.driving, 0.06)
        near(105 / PLAN_KMH, car.status.correction.speed, 0.03)
        val real = 90 - 100 * (50 + 80 * (105 / PLAN_KMH) * (105 / PLAN_KMH) + 20 * PLAN_KMH / 105) / 320
        near(real, car.next.arrivalPercent, 1.5)
    }

    @Test
    fun `leaving town faster than planned is not the speed of the whole trip`() {
        // 15% planned at the charger, and 17% at a constant 85 km/h.
        val car = car(plan(start = 61.0, townKm = 8))
        car.drive(98.0, kmh = 85.0) {
            assertTrue(car.next.arrivalPercent > 12, "at ${car.km} km: ${car.next.arrivalPercent}, ${car.status.correction}")
            assertEquals(emptyList(), car.status.notices, "at ${car.km} km")
        }
    }

    @Test
    fun `a slow start in a queue does not promise a slow trip`() {
        val car = car()
        car.drive(6.0, kmh = 50.0)
        assertTrue(car.status.correction.speed > 0.93, "${car.status.correction}")
        near(90 - 6 * (50 + 80 * 0.31 + 36) / 320 - 94 * 150 / 320.0, car.next.arrivalPercent, 2.0)
    }

    @Test
    fun `early evidence moves the arrival little, whichever part it comes from`() {
        for ((driving, kmh) in listOf(1.3 to PLAN_KMH, 1.0 to 110.0)) {
            val car = car()
            car.drive(6.0, driving = driving, kmh = kmh)
            val planned = car.next.plannedPercent
            assertTrue(planned - car.next.arrivalPercent < 5, "$driving $kmh: ${car.next}")
        }
    }

    @Test
    fun `a smaller battery than the profile says is learned as a thirsty car`() {
        val car = car(plan(start = 80.0))
        // Every Wh costs 1 / 0.88 of the planned points.
        val real = 80 - 100 * 150 / 320.0 / 0.88
        car.drive(50.0, driving = 1 / 0.88, heatKw = 1.8 / 0.88)
        near(real, car.next.arrivalPercent, 2.0)
    }

    /** The ship leaves the straight line by [offKm] and tells its place, with a battery that stands still. */
    private fun TestCar.sail(toKm: Double, offKm: Double, fixes: Boolean = true) {
        val from = km
        while (km < toKm) {
            km = minOf(toKm, km + 20.0 * 5 / 3600)
            utc += 5
            val part = (km - from) / (toKm - from)
            if (fixes) tracker.add(sample(eastKm = offKm * sin(part * Math.PI)))
        }
    }

    @Test
    fun `on a ferry nothing is learned and nothing is warned, also when the ship makes a bend`() {
        val car = car(ferryPlan())
        car.drive(40.0)
        car.stand(30.0, 0.0)
        val before = car.status
        for (offKm in listOf(0.5, 8.0)) {
            val trip = car(ferryPlan())
            trip.drive(40.0)
            trip.stand(30.0, 0.0)
            val correction = trip.status.correction
            trip.sail(59.9, offKm)
            assertEquals(correction, trip.status.correction, "$offKm")
            assertTrue(trip.status.onFerry, "${trip.status}")
            assertFalse(trip.status.offRoute)
            assertEquals(emptyList(), trip.status.notices)
            near(trip.percent, trip.status.batteryPercent, 0.6)
            trip.drive(98.0)
            assertFalse(trip.status.onFerry)
            near(1.0, trip.driving, 0.06, "$offKm")
            assertEquals(emptyList(), trip.status.notices)
            near(trip.percent, trip.status.batteryPercent, 1.0)
        }
        assertFalse(before.onFerry)
    }

    @Test
    fun `a ferry without any position or battery value is no lost battery`() {
        val car = car(ferryPlan())
        car.drive(40.0, driving = 1.2)
        val before = car.driving
        car.sail(60.0, 0.0, fixes = false)
        car.drive(63.0, driving = 1.2)
        near(before, car.driving, 0.05)
        near(car.percent, car.status.batteryPercent, 1.0)
        car.drive(98.0, driving = 1.2)
        near(1.2, car.driving, 0.06)
        assertFalse(car.status.offRoute)
    }

    @Test
    fun `who drives away from the port instead is off the route`() {
        val car = car(ferryPlan())
        car.drive(40.0)
        repeat(200) {
            car.utc += 5
            car.percent -= 0.05
            car.tracker.add(car.sample(eastKm = 0.1 * it))
        }
        assertTrue(car.status.offRoute && car.status.replan)
    }

    @Test
    fun `a plan that starts at the arrival port waits for the car on board`() {
        val plan = plan().copy(startsOnShip = true)
        val car = car(plan)
        val tracker = TripTracker(plan, onStep = steps::add)
        for (i in 0..100) tracker.add(car.sample(eastKm = 30.0 - i * 0.3).copy(utc = car.utc + i * 60))
        assertFalse(tracker.status().offRoute)
        assertTrue(steps.none { it.kind == StepKind.WARNING }, "$steps")
        val lost = TripTracker(plan)
        for (i in 0..100) lost.add(car.sample(eastKm = 30.0 + i).copy(utc = car.utc + i * 60, soc = 90.0 - i / 5))
        assertTrue(lost.status().offRoute)
    }

    @Test
    fun `a start beside the road is off the route, also when the battery stays the same`() {
        for (typed in listOf(false, true)) {
            val car = car()
            val tracker = TripTracker(plan())
            for (i in 0..20) tracker.add(car.sample(eastKm = 2.0).copy(utc = car.utc + i * 30, soc = 90.0.takeIf { !typed || i == 0 }, source = "manual".takeIf { typed }))
            assertTrue(tracker.status().offRoute, "typed $typed")
        }
    }

    @Test
    fun `a traffic jam does not promise slow driving for the whole trip`() {
        val car = car()
        car.drive(20.0)
        car.drive(26.0, kmh = 15.0)
        assertTrue(car.status.correction.speed > 0.95)
        near(1.0, car.driving, 0.06)
    }

    @Test
    fun `the correction stays inside its limits`() {
        val hungry = car(plan(chargerKm = 90))
        hungry.drive(80.0, driving = 3.0) { assertTrue(hungry.driving <= 1.6) }
        assertEquals(1.6, hungry.driving)
        val thrifty = car()
        thrifty.drive(60.0, driving = 0.3) { assertTrue(thrifty.driving >= 0.7) }
        assertEquals(0.7, thrifty.driving)
    }

    @Test
    fun `off the route is more than 1 km away, twice`() {
        val car = car()
        car.drive(20.0)
        fun go(eastKm: Double) {
            car.utc += 5
            car.tracker.add(car.sample(eastKm = eastKm))
        }
        go(0.9); go(0.9)
        assertFalse(car.status.offRoute)
        go(3.0); go(0.0)
        assertFalse(car.status.offRoute)
        go(1.2); go(1.3)
        assertTrue(car.status.offRoute && car.status.replan)
        assertEquals(listOf(NoticeKind.OFF_ROUTE), car.status.notices.map { it.kind })
        assertEquals(emptyList(), car.status.stops)
        assertNull(car.status.why)
        go(0.8)
        assertTrue(car.status.offRoute)
        go(0.1)
        assertFalse(car.status.offRoute)
        assertEquals(listOf(NoticeKind.OFF_ROUTE), car.tracker.takeEnded().map { it.kind })
        assertEquals(emptyList(), car.tracker.takeEnded())
    }

    @Test
    fun `a low arrival warns once and ends once`() {
        // 15.6% planned at the charger.
        val car = car(plan(start = 62.5))
        car.drive(98.0, driving = 1.12)
        assertEquals(1, steps.count { it.kind == StepKind.WARNING }, "$steps")
        assertEquals(0, steps.count { it.kind == StepKind.ENDED })
        val notice = car.status.notices.single()
        assertEquals(1, notice.stopIndex)
        assertEquals(10.0, notice.minimumPercent)
        assertTrue(car.status.replan)
        assertTrue("CHARGER 100" in notice.text && "%" in notice.text, notice.text)
    }

    @Test
    fun `a warning does not flap when the arrival swings around the limit`() {
        val car = car(plan(start = 61.5))
        var i = 0
        car.shows = { it.toInt() + 0.4 * sin(i++ / 40.0) }
        car.drive(98.0, driving = 1.04)
        assertTrue(steps.count { it.kind == StepKind.WARNING } <= 1, "$steps")
    }

    @Test
    fun `a plan that arrives just above the minimum does not warn by itself`() {
        // 10.6% planned, and the minimum plus 3 points is 13%.
        val car = car(plan(start = 57.5))
        car.drive(98.0)
        assertEquals(0, steps.count { it.kind == StepKind.WARNING }, "$steps")
    }

    @Test
    fun `it warns for a battery that gets too low on a climb before the stop`() {
        // 20% planned on the top at km 60, then a steep descent brings it to 26%.
        val top: (Double) -> Double = { km -> if (km < 40) 0.0 else if (km < 60) (km - 40) * 60 else (70 - km).coerceIn(0.0, 10.0) * 120 }
        val car = car(plan(chargerKm = 70, start = 66.7, heightM = top))
        car.drive(35.0, driving = 1.6)
        val notice = assertNotNull(car.status.notices.find { it.kind == NoticeKind.LOW_ON_THE_WAY }, "${car.status}")
        assertTrue(car.next.lowestPercent < 10 && car.next.arrivalPercent > 10, "${car.next}")
        assertEquals(10.0, notice.minimumPercent)
    }

    @Test
    fun `it warns in time when the top of a climb is only a point below the minimum`() {
        val top: (Double) -> Double = { km -> if (km < 40) 0.0 else if (km < 60) (km - 40) * 60 else (70 - km).coerceIn(0.0, 10.0) * 120 }
        // The first plan has 20% on the top and the car uses 45% more. The second one has 11% there, and 10% more is too much.
        for ((start, driving) in listOf(66.7 to 1.45, 57.7 to 1.1)) {
            val car = car(plan(chargerKm = 70, start = start, heightM = top))
            car.drive(50.0, driving = driving)
            assertNotNull(car.status.notices.find { it.kind == NoticeKind.LOW_ON_THE_WAY }, "$start% at the start: ${car.status}")
            car.drive(60.0, driving = driving)
            assertTrue(car.percent in 8.0..9.5, "${car.percent}")
        }
    }

    @Test
    fun `what a full battery cannot take is gone`() {
        // 1,500 m down in 10 km give 3 kWh more than the road needs, and then 64 km take 9.6 kWh.
        val down: (Double) -> Double = { km -> (10 - km).coerceAtLeast(0.0) * 150 }
        val car = car(plan(chargerKm = 80, start = 98.0, heightM = down))
        near(70.0, car.tracker.percentAt(74_000.0), 0.5, "ahead")
        car.shows = { null }
        car.drive(74.0)
        near(70.0, car.status.batteryPercent, 0.5, "without a value on the way")
    }

    @Test
    fun `road without positions does not make a thirsty car look thrifty`() {
        val car = car()
        car.drive(10.0, driving = 1.3)
        // 10 km with battery values only.
        repeat(80) {
            car.utc += 5
            car.km += 0.125
            car.percent -= 0.125 * (20 + 1.3 * 130) / 320
            car.tracker.add(car.sample().copy(lat = null, lon = null))
        }
        car.drive(35.0, driving = 1.3)
        assertTrue(car.driving > 1.1, "${car.driving}")
    }

    @Test
    fun `a smaller notice never hides a more serious one`() {
        val top: (Double) -> Double = { km -> if (km < 40) 0.0 else if (km < 60) (km - 40) * 60 else (70 - km).coerceIn(0.0, 10.0) * 120 }
        // At every place where the way goes below the minimum, the notice is about the way, however the arrival looks.
        for (driving in listOf(1.45, 1.5, 1.6, 1.8)) {
            val car = car(plan(chargerKm = 70, start = 66.7, heightM = top))
            var seen = 0
            car.drive(59.0, driving = driving) {
                val low = car.status.notices.filter { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }
                if (low.isNotEmpty() && car.next.lowestPercent < 9.5) {
                    seen++
                    assertEquals(NoticeKind.LOW_ON_THE_WAY, low.single().kind, "$driving at ${car.km} km: ${car.status}")
                }
            }
            assertTrue(seen > 0, "$driving")
        }
        // Good news about a charger does not replace a low battery, and leaving the road does not end one.
        val car = car(plan(start = 70.0))
        car.drive(60.0, driving = 1.5)
        assertEquals(NoticeKind.LOW_ARRIVAL, car.status.notices.first().kind)
        repeat(5) { car.tracker.add(car.sample(eastKm = 5.0).copy(utc = car.utc + it)) }
        assertTrue(car.status.offRoute)
        assertEquals(setOf(NoticeKind.LOW_ARRIVAL, NoticeKind.OFF_ROUTE), car.status.notices.map { it.kind }.toSet())
    }

    @Test
    fun `a battery that shows late on a climb does not look like a thrifty car`() {
        val top: (Double) -> Double = { km -> if (km < 40) 0.0 else if (km < 60) (km - 40) * 60 else 1200.0 }
        for (power in listOf(false, true)) {
            val car = car(plan(chargerKm = 70, start = 80.0, heightM = top))
            val seen = ArrayDeque<Double>()
            var before = car.percent
            // 15 seconds late, in steps of 0.1.
            car.drive(58.0, silent = true) {
                seen += car.percent
                val kw = (before - car.percent) / 100 * BATTERY_WH / 1000 / 5 * 3600
                before = car.percent
                val late = if (seen.size > 3) seen.removeFirst() else seen.first()
                car.tracker.add(car.sample().copy(soc = (late * 10).roundToInt() / 10.0, power = kw.takeIf { power }))
            }
            near(1.0, car.driving, 0.02, "power $power")
        }
    }

    @Test
    fun `much more battery than planned is good news, and says when a charger can go`() {
        val car = car(plan(chargerKm = 40, endKm = 100, start = 50.0))
        car.drive(5.0)
        assertEquals(emptyList(), car.status.notices)
        car.stand(20.0, -30.0, isCharging = 1)
        car.drive(10.0)
        val notice = car.status.notices.single()
        assertEquals(NoticeKind.SURPLUS, notice.kind)
        assertTrue(notice.canSkip)
        assertFalse(car.status.replan)
    }

    @Test
    fun `the parts of the change add up`() {
        val car = car()
        car.drive(50.0, driving = 1.2, kmh = 100.0)
        car.tracker.use(profile(180, airWh = 90.0))
        val why = car.status.why!!
        near(car.next.arrivalPercent - car.next.plannedPercent, why.untilNow + why.weather + why.speed + why.driving, 1e-6)
        assertTrue(why.untilNow < -2 && why.speed < -1 && why.weather < 0, "$why")
    }

    @Test
    fun `wind that was learned does not count again when the forecast finds it`() {
        val car = car()
        car.drive(40.0, driving = 1.0 + 30 / 130.0)
        val before = car.next.arrivalPercent
        car.tracker.use(profile(180, airWh = 110.0))
        near(1.0, car.driving, 0.05)
        near(before, car.next.arrivalPercent, 1.5)
    }

    @Test
    fun `new weather before anything was learned changes only the road ahead`() {
        val car = car()
        car.drive(1.0)
        car.tracker.use(profile(180, airWh = 110.0))
        near(1.0, car.driving, 0.01)
        near(90 - 100 * 180 / 320.0, car.next.arrivalPercent, 1.0)
    }

    @Test
    fun `the way back over the same road is not the way out`() {
        val there = plan(chargerKm = 40, endKm = 80)
        val line = List(81) { at(if (it <= 40) it.toDouble() else 80.0 - it) }
        val tracker = TripTracker(there.copy(polyline = yabrp.shared.geo.encodePolyline(line)))
        var stood = 0
        for (i in 0..700) {
            val along = i * 0.1
            // Without a stop at the charger it could also have turned round before it.
            if (i == 400) repeat(60) { stood += 5; tracker.add(LiveSample(1e6 + i * 4 + stood, lat = at(40.0).lat, lon = at(40.0).lon)) }
            val spot = at(if (along <= 40) along else 80 - along)
            tracker.add(LiveSample(1e6 + i * 4 + stood, lat = spot.lat, lon = spot.lon))
            if (abs(along - 40) > 1) near(along * 1000, tracker.status().distanceM, 50.0)
        }
    }

    @Test
    fun `without battery values it goes on with an estimate and says how old the last one is`() {
        val car = car()
        car.drive(30.0, driving = 1.2)
        car.shows = { null }
        car.drive(60.0, driving = 1.2)
        assertFalse(car.status.batteryLive)
        near(1200.0, car.status.batteryAgeS!!.toDouble(), 10.0)
        near(car.percent, car.status.batteryPercent, 1.5)
    }

    @Test
    fun `a new plan goes on with what the trip taught`() {
        val car = car(correction = Correction(driving = 1.2, speed = 1.1, trust = 0.9))
        near(1.2, car.driving, 1e-9)
        car.drive(30.0, driving = 1.2, kmh = 99.0) { near(1.2, car.driving, 0.05) }
    }

    /** A road can end with a step of some centimetres, and then the server gives the pieces 600 m and 0 m. */
    @Test
    fun `a piece of the road without metres is no loop without an end`() {
        fun pieces(vararg metres: Int) = metres.toList().let { m -> m.map { 20 }.let { EnergyProfile(BATTERY_WH, 10.0, m, m, it, it, it, m.map { 0 }, m.map { 5 }, m.map { 0 } + 0) } }
        for (metres in listOf(intArrayOf(600, 0), intArrayOf(0, 600), intArrayOf(600, 0, 0, 500))) assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            var sum = 0.0
            EnergyRoad(pieces(*metres)).walk(0.0, metres.sum().toDouble()) { sum += it.metres }
            assertEquals(metres.sum().toDouble(), sum, 1e-6)
        }
    }
}
