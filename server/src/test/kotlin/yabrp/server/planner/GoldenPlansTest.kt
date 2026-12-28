package yabrp.server.planner

import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanStop
import yabrp.shared.plan.Preferences
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Made-up trips with the e-Golf. Any change in their plans fails until a person accepts it:
 * run the test with YABRP_GOLDEN_UPDATE=1, read the diff and commit it.
 */
class GoldenPlansTest {
    private val hills = FakeElevations { 150 + 120 * sin(it.km / 9) + 60 * sin(it.km / 2.3) }
    private val pass = FakeElevations { maxOf(0.0, 1100 * (1 - abs(it.km - 70) / 35)) }
    private val winter = FakeWeather(Weather(-10.0, 6.0, 20.0, 0.0))

    /** The real way off the road is a bit longer than the straight line. */
    private val routes = FakeRoutes(traffic = 1.1) { _, a, b -> abs(a.km - b.km) + 1.3 * (abs(a.eastKm) + abs(b.eastKm)) }

    private val network = Random(5).let { random ->
        FakeChargers(*Array(60) {
            charger(
                "C$it", km = it * 9 + random.nextDouble(8.0), kw = listOf(22.0, 50.0, 50.0, 150.0).random(random),
                eastKm = random.nextDouble(-3.0, 3.0), network = listOf("North", "South").random(random),
            )
        })
    }

    private fun trip(vararg stops: yabrp.shared.plan.Stop, start: Double = 90.0, elevations: ElevationSource = hills, weather: WeatherSource = FakeWeather(), preferences: Preferences = Preferences()) =
        plan(*stops, start = start, chargers = network, routes = routes, elevations = elevations, weather = weather, preferences = preferences, vehicle = eGolf())

    private val trips = mapOf(
        "short, no charger" to { trip(stop(0.0, "Start"), stop(80.0, "End")) },
        "one charge" to { trip(stop(0.0, "Start"), stop(200.0, "End")) },
        "500 km" to { trip(stop(0.0, "Start"), stop(500.0, "End")) },
        "500 km, fewest stops" to { trip(stop(0.0, "Start"), stop(500.0, "End"), preferences = Preferences(chargeStops = ChargeStops.FEWEST)) },
        "winter with head wind" to { trip(stop(0.0, "Start"), stop(200.0, "End"), weather = winter) },
        "mountain pass" to { trip(stop(0.0, "Start"), stop(160.0, "End"), elevations = pass) },
        "two stops on the way" to { trip(stop(0.0, "Start"), stop(90.0, "Lunch"), stop(210.0, "Beach"), stop(260.0, "End")) },
        "there and back" to { trip(stop(0.0, "Start"), stop(120.0, "Turn"), stop(0.0, "End")) },
        "slow and one network" to { trip(stop(0.0, "Start"), stop(250.0, "End"), preferences = Preferences(maxSpeedKmh = 80.0, avoidedNetworks = setOf("South"))) },
        "out of reach" to { trip(stop(0.0, "Start"), stop(200.0, "End"), start = 12.0) },
    )

    @Test
    fun `the plans are the accepted ones`() {
        val text = trips.entries.joinToString("\n") { (name, plan) -> "# $name\n${describe(plan())}" }
        val file = Path.of("src/test/resources/golden/plans.txt")
        if (System.getenv("YABRP_GOLDEN_UPDATE") == "1") {
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        assertEquals(Files.readString(file), text)
    }

    private fun describe(plan: Plan) = buildString {
        val totals = plan.totals!!
        appendLine("${plan.status} ${plan.reason.orEmpty()}".trim())
        appendLine("%.1f km, drive %.1f min, charge %.1f min, total %.1f min".format(Locale.ROOT, totals.distanceM / 1000, totals.driveMinutes, totals.chargeMinutes, totals.totalMinutes))
        plan.stops.forEach { appendLine(line(it)) }
        plan.alternatives.forEach { appendLine("or ${it.stops.joinToString(" > ") { s -> s.name }}, %.1f min".format(Locale.ROOT, it.totals.totalMinutes)) }
    }

    private fun line(stop: PlanStop) = "  %s: %.1f km, %.1f min, %s -> %s, charge %.1f min%s".format(
        Locale.ROOT, stop.name, stop.distanceM / 1000, stop.driveMinutes, percent(stop.arrivalPercent), percent(stop.departurePercent),
        stop.chargeMinutes, if (stop.validStep) "" else ", FAILS",
    )

    private fun percent(value: Double?) = value?.let { "%.1f%%".format(Locale.ROOT, it) } ?: "-"
}
