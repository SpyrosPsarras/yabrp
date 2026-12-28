package yabrp.server.simulator

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import yabrp.server.db.Database
import yabrp.server.google.externalSources
import yabrp.server.planner.FakeChargers
import yabrp.server.planner.LatLon
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.Weather
import yabrp.shared.plan.Stop
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.exists
import kotlin.math.max
import kotlin.test.Test

/**
 * Do the speed limits of each piece of road make the early predictions better or worse than one average speed for a step? On the
 * same legs, at the same km. A tool: it prints, and needs the data folder of [SimulatedDrivesTest].
 */
class SpeedComparisonTest {
    private val marks = listOf(10, 20, 30, 40, 50, 60, 80)
    private val headWind = Weather(5.0, 9.0, 0.0, 0.0)
    private val drives = listOf(
        Drive("as planned"), Drive("20% more", Habits(thirst = 1.2)), Drive("head wind", real = headWind), Drive("15 °C colder", Habits(extraHeatKw = 1.5), real = Weather(-10.0, 0.0, 0.0, 0.0)),
        Drive("15% faster", Habits(speed = 1.15)), Drive("constant 80 km/h", Habits(drives = { _, _ -> 80.0 })), Drive("fast in town", Habits(drives = { _, plan -> max(plan, 75.0) })),
        Drive("queue at the start", Habits(drives = { km, plan -> if (km < 6) plan * 0.35 else plan })), Drive("battery 12% smaller", Habits(battery = 0.88)),
    )

    @Test
    fun `old and new speeds at the same km`() = runBlocking {
        val data = Path.of("build/sim-data")
        assumeTrue(data.resolve("yabrp.db").exists() && System.getenv("YABRP_COMPARE") == "1", "Set YABRP_COMPARE=1, and see docs/development.md for $data")
        val sources = externalSources(Database(data.resolve("yabrp.db")), mapOf("YABRP_SOURCES" to "dev", "YABRP_DATA_DIR" to data.toString()))
        val average = object : RouteSource by sources.routes {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions) = sources.routes.route(waypoints, options)
                .run { copy(legs = legs.map { leg -> leg.copy(steps = leg.steps.map { it.copy(pace = null) }) }) }
        }
        val oslo = Stop(59.9133, 10.739, "Oslo")
        for ((name, end, from) in listOf(Triple("Oslo-Hamar", Stop(60.7945, 11.068, "Hamar"), 0.0), Triple("Oslo-Nes", Stop(60.4000, 9.6000, "Hallingdal"), 280.0), Triple("Oslo-Larvik", Stop(59.0533, 10.0352, "Larvik"), 200.0))) {
            for (drive in drives) {
                val wind = if (drive.real === headWind) drive.copy(real = headWind.copy(windFromDeg = from)) else drive
                for ((speeds, routes) in listOf("old" to average, "new" to sources.routes)) {
                    // One run tells how long the leg is, and then the marks are the same km.
                    val world = World(routes, sources.elevation, FakeChargers(), tunnels(data))
                    val trip = Trip(oslo, end, 100.0, minimum = 5.0)
                    val km = Simulator(world, trip).run(wind, 1).legKm
                    val shares = marks.map { it / km }.filter { it < 0.97 }
                    val runs = List(4) { Simulator(world, trip, shares).run(wind, it + 1) }
                    val errors = shares.map { share -> runs.map { run -> run.guesses.first { it.share == share }.corrected - run.real } }
                    println("COMPARE | $name ${km.toInt()} km | ${drive.name} | $speeds | real ${runs[0].real.toInt()} | " + errors.joinToString(" | ") { "%+.1f".format(Locale.ROOT, it.average()) })
                }
            }
        }
    }
}
