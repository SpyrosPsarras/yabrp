package yabrp.server.simulator

import kotlinx.coroutines.runBlocking
import yabrp.server.google.ExternalSources
import yabrp.server.google.PlaceSearch
import yabrp.server.google.Place
import yabrp.server.planner.FakeChargers
import yabrp.server.planner.FakeElevations
import yabrp.server.planner.FakeRoutes
import yabrp.server.planner.FakeWeather
import yabrp.server.planner.Weather
import yabrp.server.planner.charger
import yabrp.server.planner.eGolf
import yabrp.server.planner.stop
import yabrp.server.plans.Plans
import yabrp.shared.car.CarSettings
import yabrp.shared.live.TripTracker
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.facts
import yabrp.shared.plan.with
import java.util.Locale
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What yabrp believes of a car after a winter of drives, with the physics and the sensors of the simulated car. */
class LearningDrivesTest {
    private val mild = Weather(12.0, 0.0, 0.0, 0.0)

    /** Km, the forecast, and the weather that it really was. */
    private class Day(val name: String, val km: Double, val forecast: Weather, val real: Weather = forecast)

    private val days = listOf(
        Day("mild, 110 km", 110.0, mild), Day("mild, 80 km", 80.0, mild), Day("head wind nobody forecast", 100.0, mild, Weather(12.0, 8.0, 0.0, 0.0)), Day("only 12 km", 12.0, mild, Weather(12.0, 9.0, 0.0, 0.0)),
        Day("-10 °C", 90.0, Weather(-10.0, 0.0, 0.0, 0.0)), Day("mild, 110 km", 110.0, mild), Day("tail wind nobody forecast", 100.0, mild, Weather(12.0, 8.0, 180.0, 0.0)),
        Day("mild, 90 km", 90.0, mild), Day("mild, 110 km", 110.0, mild), Day("mild, 110 km", 110.0, mild),
    )

    private suspend fun winter(name: String, habits: Habits, power: Boolean): List<CarSettings> {
        val profile = eGolf()
        val nowhere = object : PlaceSearch { override suspend fun search(text: String) = emptyList<Place>() }
        var settings = CarSettings()
        return days.mapIndexed { i, day ->
            val vehicle = profile.with(settings.values())
            val plans = Plans(ExternalSources(FakeRoutes(), FakeElevations { 200 + 120 * sin(it.lat * 12) }, FakeWeather(day.forecast), nowhere), "simulator", FakeChargers(*Array(20) { charger("C$it", it * 10 + 5.0, 50.0) }), 5.minutes)
            val plan = plans.create(PlanRequest(listOf(stop(0.0, "Start"), stop(day.km, "End")), 95.0, profile.id, car = settings.values()), vehicle).plan
            assertEquals(PlanStatus.OK, plan.status, plan.reason)
            val tracker = TripTracker(plan)
            val road = SimulatedRoad(plan) { places -> places.map { 200 + 120 * sin(it.lat * 12) } }
            val random = Random(i + 1)
            val car = SimulatedCar(habits, day.real, random, 95.0).apply { utc = 1_798_000_000.0 + i * 86_400 }
            val sensors = SimulatedSensors(random, step = if (power) 0.4 else 1.0, power = power)
            var at = 0.0
            while (at < road.stopsM[1] - 50) {
                at += car.drive(road.kmh(at), road.slope(at), road.heading(at))
                if (car.utc.toLong() % 5 == 0L) sensors.sample(car, road.place(at))?.let(tracker::add)
            }
            settings = settings.learn(tracker.lesson(), profile.facts, plan.referenceWhPerKm!!, plan.profile!!.batteryWh / 1000, i + 1L)
            val now = settings.values()
            println("LEARNING | %s | %s | arrival planned %.0f, real %.0f | %.0f Wh/km | %s".format(Locale.ROOT, name, day.name, plan.stops[1].arrivalPercent, car.percent, now.referenceWhPerKm ?: 190.0, now.usableKwh?.let { "%.1f kWh".format(Locale.ROOT, it) } ?: "-"))
            settings
        }
    }

    @Test
    fun `it finds the car behind the weather`() = runBlocking {
        val normal = winter("as the profile", Habits(), power = false).map { it.values().referenceWhPerKm ?: 190.0 }
        assertTrue(normal.all { it in 178.0..204.0 }, "$normal")

        val thirsty = winter("20% more", Habits(thirst = 1.2), power = false).map { it.values().referenceWhPerKm ?: 190.0 }
        // 20% on the motor are about 21% on air and rolling, because the hills need more too.
        assertTrue(thirsty.last() in 218.0..240.0 && thirsty.zipWithNext().all { (a, b) -> b / a in 0.949..1.051 }, "$thirsty")

        val blind = winter("battery 12% smaller", Habits(battery = 0.88), power = false).last()
        assertNull(blind.learned!!.usableKwh)
        assertTrue(blind.values().referenceWhPerKm!! in 205.0..232.0, "$blind")

        val seen = winter("battery 12% smaller, with dongle", Habits(battery = 0.88), power = true).last().values()
        assertTrue(seen.usableKwh!! in 27.4..29.2 && seen.referenceWhPerKm!! in 180.0..203.0, "$seen")
    }
}
