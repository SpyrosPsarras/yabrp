package yabrp.shared.car

import yabrp.shared.api.LiveSample
import yabrp.shared.live.TestCar
import yabrp.shared.live.TripTracker
import yabrp.shared.live.near
import yabrp.shared.live.plan
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What stays after a drive. The plan of the tests was made with 190 Wh/km and 32 kWh. */
class LearningTest {
    private val car = CarFacts(referenceWhPerKm = 190.0, usableKwh = 32.0, grossKwh = 35.8)

    /** A drive of [km], with a car that needs [driving] times the energy and has [size] times the battery. */
    private fun lesson(km: Double, driving: Double = 1.0, size: Double = 1.0, power: Boolean = false, heatKw: Double = 1.8): Lesson {
        val plan = plan()
        val tracker = TripTracker(plan)
        val real = TestCar(tracker, plan.profile!!)
        tracker.add(real.sample())
        var before = real.percent
        var energy = 0.0
        real.drive(km, driving = driving / size, heatKw = heatKw / size, silent = true) {
            energy = (before - real.percent) / 100 * 32.0 * size
            before = real.percent
            tracker.add(real.sample().copy(power = if (power) energy / 5 * 3600 else null))
        }
        return tracker.lesson()
    }

    private fun CarSettings.after(vararg lessons: Lesson, at: Long = 1_000) = lessons.fold(this) { now, it -> now.learn(it, car, 190.0, 32.0, at) }

    @Test
    fun `a drive as planned changes nothing`() {
        val after = CarSettings().after(lesson(95.0))
        near(190.0, after.values().referenceWhPerKm!!, 4.0)
    }

    @Test
    fun `it moves slowly, at most 5 percent a drive, and gets there`() {
        val lesson = lesson(95.0, driving = 1.2)
        var now = CarSettings()
        var last = 190.0
        val way = List(10) {
            now = now.after(lesson)
            val next = now.values().referenceWhPerKm!!
            assertTrue(next / last <= 1.0501 && next >= last - 0.01, "$last -> $next")
            next.also { last = it }
        }
        assertTrue(way[1] < 212, "$way")
        near(228.0, way.last(), 7.0, "$way")
        assertEquals(10, now.learned!!.drives)
        near(950.0, now.learned!!.km, 30.0)
    }

    @Test
    fun `it stays inside its limits`() {
        var now = CarSettings()
        repeat(40) { now = now.after(lesson(60.0, driving = 1.55)) }
        assertTrue(now.values().referenceWhPerKm!! <= 190 * 1.5 + 0.01)
    }

    @Test
    fun `a short drive teaches nothing`() {
        assertNull(CarSettings().after(lesson(15.0, driving = 1.5)).learned)
    }

    @Test
    fun `heating is not driving, and a cold drive counts less`() {
        val warm = CarSettings().after(lesson(95.0, driving = 1.1)).learned!!
        val cold = CarSettings().after(lesson(95.0, driving = 1.1).run { copy(heatWh = heatWh * 4, usedWh = usedWh + heatWh * 3) }).learned!!
        assertTrue(cold.referenceWhPerKm < warm.referenceWhPerKm - 0.5 && cold.spread > warm.spread, "$warm $cold")
        near(190.0, CarSettings().after(lesson(95.0, heatKw = 1.8)).values().referenceWhPerKm!!, 4.0)
    }

    @Test
    fun `one drive with a head wind nobody knew does little, and the next ones repair it`() {
        val windy = CarSettings().after(lesson(95.0), lesson(95.0), lesson(95.0), lesson(95.0, driving = 1.4))
        val worst = windy.values().referenceWhPerKm!!
        assertTrue(worst < 200, "$worst")
        near(190.0, windy.after(lesson(95.0), lesson(95.0), lesson(95.0)).values().referenceWhPerKm!!, 5.0)
    }

    @Test
    fun `without power a small battery looks like a thirsty car, with power they are told apart`() {
        val blind = List(12) { lesson(95.0, size = 0.88) }.toTypedArray().let { CarSettings().after(*it) }
        assertNull(blind.learned!!.usableKwh)
        near(190 / 0.88, blind.values().referenceWhPerKm!!, 8.0)

        val seen = List(12) { lesson(95.0, size = 0.88, power = true) }.toTypedArray().let { CarSettings().after(*it) }
        near(32 * 0.88, seen.values().usableKwh!!, 0.7)
        near(190.0, seen.values().referenceWhPerKm!!, 5.0)
    }

    /** A drive without a dongle. The driver types what the dashboard shows. */
    private class Typed {
        private val plan = plan()
        val tracker = TripTracker(plan)
        val car = TestCar(tracker, plan.profile!!).apply { shows = { null } }

        init {
            tracker.add(car.sample())
            type()
        }

        fun type() = tracker.add(LiveSample(car.utc, Math.round(car.percent).toDouble(), source = "manual"))
    }

    @Test
    fun `a drive with only typed values teaches the car, also when the driver stops to type`() {
        for (stops in listOf(false, true)) {
            val drive = Typed()
            for (km in listOf(30.0, 60.0, 95.0)) {
                drive.car.drive(km, driving = 1.2)
                if (stops) drive.car.stand(5.0, 0.0)
                drive.type()
            }
            val lesson = drive.tracker.lesson()
            near(95_000.0, lesson.metres, 1_000.0, "stops $stops")
            near(1.2, lesson.factor, 0.04, "stops $stops")
            val after = CarSettings().after(lesson)
            assertEquals(1, after.learned!!.drives)
            assertTrue(after.values().referenceWhPerKm!! in 195.0..199.6, "${after.values()}")
        }
    }

    @Test
    fun `a typed value after a charge or after a long stop teaches nothing`() {
        // 30 minutes at the charger of the plan, or 2 hours somewhere before it.
        for ((km, minutes) in listOf(100.0 to 30.0, 50.0 to 120.0)) {
            val drive = Typed()
            drive.car.drive(km)
            drive.car.stand(minutes, if (km == 100.0) -4.0 else 1.0)
            drive.type()
            assertEquals(0.0, drive.tracker.lesson().metres, "$km km")
        }
    }

    @Test
    fun `charging, standing and a silent car teach nothing`() {
        val plan = plan()
        val tracker = TripTracker(plan)
        val real = TestCar(tracker, plan.profile!!)
        tracker.add(real.sample())
        real.drive(40.0)
        real.stand(60.0, 3.0)
        real.drive(100.0)
        real.stand(30.0, -30.0, isCharging = 1)
        real.drive(170.0)
        val lesson = tracker.lesson()
        assertTrue(lesson.metres in 150_000.0..170_000.0, "${lesson.metres}")
        near(1.0, lesson.factor, 0.03)
    }

    @Test
    fun `parts of a trip before and after a replan add up`() {
        val (a, b) = lesson(40.0, driving = 1.2) to lesson(90.0, driving = 1.2)
        near(1.2, (a + b).factor, 0.04)
        near(a.metres + b.metres, (a + b).metres, 0.1)
    }

    @Test
    fun `the user can take back the last drive, reset, and use his own number`() {
        val one = CarSettings().after(lesson(95.0, driving = 1.2))
        val two = one.after(lesson(95.0, driving = 1.2), at = 2_000)
        assertEquals(1_000, two.learned!!.sinceMs)
        assertEquals(one.values(), two.undo(3_000).values())
        assertNull(two.undo(3_000).undo(3_000).learned)
        assertEquals(CarValues(), two.forget(3_000).values())

        val manual = two.copy(automatic = false, referenceWhPerKm = 175.0)
        assertEquals(175.0, manual.values().referenceWhPerKm)
        assertEquals(manual, manual.after(lesson(95.0, driving = 1.2)), "a manual number stays")
        assertEquals(two.values().referenceWhPerKm, manual.copy(automatic = true).values().referenceWhPerKm)
    }

    @Test
    fun `a corrected battery size corrects what was learned with the wrong one`() {
        val blind = List(12) { lesson(95.0, size = 0.88) }.toTypedArray().let { CarSettings().after(*it) }
        val fixed = blind.battery(28.2, car, 5_000)
        assertEquals(28.2, fixed.values().usableKwh)
        near(190.0, fixed.values().referenceWhPerKm!!, 8.0)
    }

    @Test
    fun `values outside the limits are refused`() {
        assertNull(car.problem(CarValues()))
        assertNull(car.problem(CarValues(250.0, 28.0)))
        for (bad in listOf(CarValues(100.0), CarValues(400.0), CarValues(usableKwh = 10.0), CarValues(usableKwh = 40.0))) assertNotNull(car.problem(bad), "$bad")
    }

    @Test
    fun `the newer settings win`() {
        val (old, new) = CarSettings(changedMs = 1) to CarSettings(automatic = false, changedMs = 2)
        assertTrue(old.newer(new) == new && new.newer(old) == new)
        assertTrue(abs(CarSettings().changedMs) == 0L)
    }
}
