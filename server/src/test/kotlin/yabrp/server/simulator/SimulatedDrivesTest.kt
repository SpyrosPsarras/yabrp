package yabrp.server.simulator

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import yabrp.server.chargers.ChargerStore
import yabrp.server.db.Database
import yabrp.server.google.externalSources
import yabrp.server.planner.FakeChargers
import yabrp.server.planner.FakeElevations
import yabrp.server.planner.FakeRoutes
import yabrp.server.planner.Weather
import yabrp.server.planner.charger
import yabrp.server.planner.stop
import yabrp.server.structures.KnownTunnels
import yabrp.server.structures.RoadStructures
import yabrp.shared.geo.LatLon
import yabrp.shared.plan.Stop
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

private const val SEEDS = 4
private const val MINIMUM = 30.0

/** The real tunnels and bridges on the roads of the simulated drives. Without the file the car would drive over the mountains. */
internal fun tunnels(data: Path) = data.resolve("tunnels.txt").readLines().map { line -> line.split(" ").let { LatLon(it[0].toDouble(), it[1].toDouble()) } }

/** Before this much road the correction is careful on purpose. */
private const val LEARNED_KM = 45.0
private const val GAP = "up to 40 minutes without data, 20% more"

/**
 * Does the correction help? A car with its own physics drives plans with the disturbances of real trips.
 * Each drive runs with several seeds for the sensors. The tables print to the test output.
 */
class SimulatedDrivesTest {
    private val headWind = Weather(5.0, 9.0, 0.0, 0.0)

    private val drives = listOf(
        Drive("as planned"),
        Drive("as planned, 0.4 point steps", batteryStep = 0.4),
        Drive("20% more all the way", Habits(thirst = 1.2)),
        Drive("head wind, never in the forecast", real = headWind),
        Drive("head wind, in the next forecast", real = headWind, forecastLearns = true),
        Drive("15 °C colder, more heating", Habits(extraHeatKw = 1.5), real = Weather(-10.0, 0.0, 0.0, 0.0)),
        Drive("15% faster", Habits(speed = 1.15)),
        Drive("fast in town and at the start", Habits(drives = { _, plan -> max(plan, 75.0) })),
        Drive("one constant speed, 80 km/h", Habits(drives = { _, _ -> 80.0 })),
        Drive("slow start in a queue", Habits(drives = { km, plan -> if (km < 6) plan * 0.35 else plan })),
        Drive("6 km at 60% of the speed", Habits(drives = { km, plan -> if (km < 6) plan * 0.6 else plan })),
        Drive("battery 12% smaller", Habits(battery = 0.88)),
        Drive("battery 12% smaller, charged as long as planned", Habits(battery = 0.88), leg = 2, chargeByTime = true),
        Drive(GAP, Habits(thirst = 1.2), gapAt = 0.1),
        Drive("charged 15 points more", leg = 2, extraCharge = 15.0),
        Drive("left the route, 20% more", Habits(thirst = 1.2), leaveAt = 0.4),
    )
    private val calmNames = setOf("as planned", "as planned, 0.4 point steps", "charged 15 points more")

    private val mildNames = setOf("fast in town and at the start", "slow start in a queue", "6 km at 60% of the speed")

    @BeforeTest
    fun quiet() = Locale.setDefault(Locale.ROOT)

    /** A made-up road, 110 km/h, with a charger every 10 km. */
    private fun world(height: (Double) -> Double): World {
        val km = yabrp.server.planner.at(1.0).lat - 60
        return World(FakeRoutes(), FakeElevations { height((it.lat - 60) / km) }, FakeChargers(*Array(40) { charger("C$it", it * 10 + 5.0, 50.0) }))
    }

    private fun simulator(height: (Double) -> Double) = Simulator(world(height), Trip(stop(0.0, "Start"), stop(230.0, "End"), 95.0))

    private class Errors(val name: String, val runs: List<Outcome>) {
        fun mean(share: Double, guess: (Guess) -> Double) = runs.map { it.error(share, guess) }.average()

        fun worst(share: Double, guess: (Guess) -> Double) = runs.maxOf { it.error(share, guess) }

        /** A warning is wrong when the car arrives above the minimum after all. */
        val wrong get() = runs.filter { it.lowest >= MINIMUM }.sumOf { it.warnings.size }

        fun warnings(): String {
            val first = runs.filter { it.lowest < MINIMUM }.map { run -> run.warnings.firstOrNull()?.let { "%.0f".format(it.kmBefore - run.lowestKm) } ?: (if (run.lowest < MINIMUM - 1) "MISSED at %.1f" else "none, only %.1f").format(run.lowest) }
            return "| $name | " + "%.1f to %.1f | ".format(runs.minOf { it.lowest }, runs.maxOf { it.lowest }) + first.joinToString().ifEmpty { "no danger" } + " | $wrong |"
        }

        override fun toString() = "| $name | " + listOf(0.25, 0.5, 0.75, 0.95).joinToString(" | ") { share ->
            "%.1f / %.1f / %.1f".format(mean(share) { it.corrected }, mean(share) { it.plain }, mean(share) { it.naive })
        } + " | %.1f |".format(listOf(0.25, 0.5, 0.75).maxOf { share -> worst(share) { it.corrected } })
    }

    private fun run(title: String, simulator: Simulator, drives: List<Drive>): Map<String, Errors> = runBlocking {
        val all = drives.map { drive -> Errors(drive.name, List(SEEDS) { simulator.run(drive, seed = it + 1) }) }
        println("\n## $title\nArrival %, corrected (battery now minus the plan, naive ratio)")
        println("| Drive | start | 25% | 50% | 75% | 95% | real | factor | notices |\n|---|---|---|---|---|---|---|---|---|")
        all.forEach { println(it.runs.first().row(it.name)) }
        println("\nMean error in points over $SEEDS drives: corrected / battery now minus the plan / naive ratio")
        println("| Drive | 25% | 50% | 75% | 95% | worst corrected |\n|---|---|---|---|---|---|")
        all.forEach { println(it) }
        println("\nWarnings over $SEEDS drives. The minimum is 30%")
        println("| Drive | real lowest | first warning, km before the lowest place. A miss of up to 1 point below the minimum is accepted | wrong warnings |\n|---|---|---|---|")
        all.forEach { println(it.warnings()) }
        all.associateBy { it.name }
    }

    private fun judge(results: Map<String, Errors>, calm: Set<String>) {
        for ((name, errors) in results) {
            assertWarnings(errors)
            if (name in calm) {
                assertCalm(errors)
            } else if (name in mildNames) {
                assertNoHarm(errors)
            } else {
                if (name == GAP) {
                    // The gap covers most of the leg. After it the car must be understood, from two looks at the battery.
                    assertTrue(errors.mean(0.95) { it.corrected } <= 1.5, "$name: $errors")
                    assertTrue(errors.runs.all { it.guesses.last().factor in 1.1..1.3 }, "$name: ${errors.runs.map { it.guesses.last().factor }}")
                    continue
                }
                // Within 2 points is as good as whole battery points allow.
                for (share in listOf(0.5, 0.75).filter { it * errors.runs.first().legKm >= LEARNED_KM }) {
                    assertTrue(errors.mean(share) { it.corrected } <= max(2.0, errors.mean(share) { it.plain } * 0.6), "$name helps too little: $errors")
                }
                assertTrue(errors.mean(0.75) { it.corrected } <= 2.5, "$name: $errors")
            }
        }
    }

    /** Little worse than without a correction, which is right by chance here. */
    private fun assertNoHarm(errors: Errors) {
        for ((share, more) in listOf(0.25 to 2.0, 0.5 to 1.0, 0.75 to 1.0)) {
            // Whole and late battery points allow no better, however lucky the plain guess was. Early on a climb the delay alone makes 3.
            assertTrue(errors.mean(share) { it.corrected } <= max(if (share == 0.25) 3.0 else 2.0, errors.mean(share) { it.plain } + more), "does harm: $errors")
        }
    }

    private fun assertCalm(errors: Errors) {
        assertNoHarm(errors)
        assertTrue(errors.runs.all { run -> run.factors.all { it in 0.9..1.1 } }, "$errors ${errors.runs.map { it.factors.min() to it.factors.max() }}")
    }

    /** Design 11.4 warns from 3 points above the minimum. A point below it is within the error of the battery %. */
    private fun assertWarnings(errors: Errors) = errors.runs.forEach { run ->
        // At the charger it can say that the planned charge is too little for this car. It ends soon after a longer charge.
        val aboutTheCharge = run.warnings.filter { it.kmBefore > run.legKm - 1 && it.kmOn < 5 }
        if (run.lowest >= MINIMUM + 3) assertTrue((run.warnings - aboutTheCharge.toSet()).isEmpty(), "warns without a reason: ${errors.warnings()}")
        if (run.lowest < MINIMUM - 1) assertTrue(run.warnings.any { it.kmBefore - run.lowestKm >= 10 }, "warns too late: ${errors.warnings()}")
    }

    @Test
    fun `made-up hills`() = judge(run("Made-up hills", simulator { 200 + 120 * sin(it / 9) + 50 * sin(it / 2.3) }, drives), calmNames)

    @Test
    fun `a long climb and a long descent are no surprise`() {
        val up: (Double) -> Double = { km -> minOf(km, 60.0) * 15 - (km - 60).coerceIn(0.0, 60.0) * 15 }
        val asPlanned = Drive("as planned")
        val more = Drive("20% more all the way", Habits(thirst = 1.2))
        for ((title, height) in listOf("Climb of 900 m, then descent" to up, "Descent of 900 m, then climb" to { km -> 900 - up(km) })) {
            val results = run(title, simulator(height), listOf(asPlanned, more))
            results.values.forEach(::assertWarnings)
            assertCalm(results.getValue(asPlanned.name))
            // This motor wastes 20% on the climb too. After a descent nobody can know that, so here the correction only has to be better.
            val thirsty = results.getValue(more.name)
            for (share in listOf(0.25, 0.5, 0.75)) assertTrue(thirsty.mean(share) { it.corrected } < thirsty.mean(share) { it.plain }, "$thirsty")
        }
    }

    /** The plan arrives at its minimum here, so every point counts, and a calm drive must still be quiet. */
    @Test
    fun `long climbs with nothing to spare`() {
        fun climb(from: Double, to: Double): (Double) -> Double = { km -> (km - from).coerceIn(0.0, to - from) * 45 }
        val roads = listOf(
            "Climb of 900 m at the start" to climb(0.0, 20.0),
            "Climb of 900 m in the middle" to climb(20.0, 40.0),
            "Climb of 900 m just before the stop" to climb(40.0, 60.0),
            "Pass of 900 m, 10 km before the stop" to { km: Double -> climb(30.0, 50.0)(km) - (km - 50).coerceIn(0.0, 10.0) * 90 },
        )
        val little = listOf(1.03, 1.06, 1.09, 1.12, 1.16).map { Drive("${((it - 1) * 100).roundToInt()}% more", Habits(thirst = it)) }
        val all = (drives + little).filter { it.leg == 1 && it.leaveAt == null && !it.forecastLearns }
        val results = roads.flatMap { (title, height) ->
            // The lowest start that needs no charger, and some points more.
            fun simulator(start: Double) = Simulator(world(height), Trip(stop(0.0, "Start"), stop(60.0, "End"), start))
            val least = (50..95).first { start -> runBlocking { runCatching { simulator(start.toDouble()).stops() == 2 }.getOrDefault(false) } }.toDouble()
            listOf(0.0, 2.0, 4.0).filter { least + it <= 97 }.flatMap { more ->
                listOf(5, 15, 30).flatMap { late ->
                    val name = "$title, ${(least + more).toInt()}% at the start, battery $late s late"
                    run(name, simulator(least + more), all.map { it.copy(lateS = late) }).values.map { name to it }
                }
            }
        }
        val faults = results.flatMap { (road, errors) ->
            errors.runs.mapNotNull { run ->
                val low = run.lowest < MINIMUM - 1 && run.warnings.none { it.kmBefore - run.lowestKm >= 5 }
                // A plan that arrives 0.3 points above the minimum, with a battery that is only 5 seconds late, can get a warning too
                // many. The other choice was a missing one for a battery that is 30 seconds late.
                val atTheEdge = run.lowest < MINIMUM + 0.5 && "battery 5 s late" in road
                val calm = errors.name in calmNames && run.lowest >= MINIMUM && !atTheEdge && run.warnings.isNotEmpty() || run.lowest >= MINIMUM + 3 && run.warnings.isNotEmpty()
                if (low) "MISSED $road" else if (calm) "FALSE $road" else null
            }.distinct().map { "$it ${errors.warnings()}" }
        }
        faults.forEach { println("FAULT $it") }
        assertTrue(faults.isEmpty(), "${faults.size} faults, first: ${faults.firstOrNull()}")
    }

    /**
     * Real roads and hills. Needs a copy of the data folder of scripts/dev-server in server/build/sim-data. What is not in its
     * cache comes from the free servers, once. scripts/sim-tunnels.py loads the real tunnels.
     */
    @Test
    fun `Oslo to Trondheim and Oslo to Bergen`() {
        val data = Path.of("build/sim-data")
        assumeTrue(data.resolve("yabrp.db").exists(), "No data folder in $data")
        val database = Database(data.resolve("yabrp.db"))
        val sources = externalSources(database, mapOf("YABRP_SOURCES" to "dev", "YABRP_DATA_DIR" to data.toString()))
        val world = World(sources.routes, KnownTunnels(sources.elevation, RoadStructures(data.resolve("structures")) { error("Copy the structures folder of a server") }, 8.0), ChargerStore(database), tunnels(data))
        val oslo = Stop(59.9133, 10.739, "Oslo")
        // The wind blows against the direction of the trip.
        fun against(from: Double) = drives.map { if (it.real === headWind) it.copy(real = headWind.copy(windFromDeg = from)) else it }
        val north = run("Oslo to Trondheim", Simulator(world, Trip(oslo, Stop(63.4305, 10.3951, "Trondheim"), 90.0)), against(0.0))
        val west = run("Oslo to Bergen", Simulator(world, Trip(oslo, Stop(60.3913, 5.3221, "Bergen"), 90.0)), against(280.0))
        judge(north, calmNames)
        judge(west, calmNames)
    }
}
