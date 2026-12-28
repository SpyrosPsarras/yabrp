package yabrp.server.structures

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import yabrp.server.chargers.importClient
import yabrp.server.devsources.OsrmRoutes
import yabrp.server.devsources.TerrainTiles
import yabrp.server.files.FileStore
import yabrp.server.planner.roadHeights
import yabrp.shared.geo.LatLon
import yabrp.shared.geo.distanceM
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeLines
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Compares yabrp's heights with surveyed ones on three Norwegian roads. It needs the internet and some minutes, so it runs only when
 * YABRP_SURVEY names a folder. Everything it downloads stays there, and the next run is fast. docs/development.md has the results.
 *
 * The surveyed heights: Statens vegvesen, Nasjonal vegdatabank (NVDB), Norwegian Licence for Open Government Data (NLOD),
 * https://www.nvdb.no/en/how-to-use-nvdb/terms-of-use-of-data-in-nvdb/. None of them is in the repository.
 */
@EnabledIfEnvironmentVariable(named = "YABRP_SURVEY", matches = ".+")
class SurveyedRoadsTest {
    private class Surveyed(val name: String, val from: LatLon, val to: LatLon, /** The longest tunnel on it in metres. */ val tunnelM: Double)

    private val roads = listOf(
        Surveyed("Voss to Bergen", LatLon(60.6290, 6.4140), LatLon(60.3913, 5.3221), 3_207.0),
        Surveyed("E6 Vinstra to Sjoa", LatLon(61.5965, 9.7510), LatLon(61.6800, 9.5600), 3_765.0),
        Surveyed("Lysebotn to Sirdal", LatLon(59.0555, 6.6480), LatLon(58.9830, 6.9480), 1_105.0),
    )

    @Test
    fun `the heights of three surveyed roads`() = runBlocking {
        val folder = Path.of(System.getenv("YABRP_SURVEY"))
        val http = importClient()
        val files = FileStore(folder, listOf(STRUCTURE_FILES))
        structureKeeper(System.getenv(), http, files).makeDue(setOf("NO"))
        val structures = RoadStructures(files)
        val osrm = OsrmRoutes(http, folder.resolve("roads"))
        val terrain = TerrainTiles(http, folder.resolve("terrain"))
        println("| Road | Surveyed | Terrain | roadHeights | Through tunnels and bridges | The same, beyond 5 m | Worst 5% of the heights off by, in the same order |")
        println("|---|---|---|---|---|---|---|")
        for (road in roads) {
            val line = osrm.route(listOf(road.from, road.to)).points
            val metres = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
            fun place(at: Double): LatLon {
                val i = metres.indexOfLast { it <= at }.coerceIn(0, line.size - 2)
                val part = ((at - metres[i]) / (metres[i + 1] - metres[i]).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
                return LatLon(line[i].lat + (line[i + 1].lat - line[i].lat) * part, line[i].lon + (line[i + 1].lon - line[i].lon) * part)
            }
            val at = List((metres.last() / 200).toInt()) { it * 200.0 } + metres.last()
            val stretches = structures.along(line, along = metres).stretches
            val ground = terrain.elevations(at.map(::place))
            val portals = stretches.map { terrain.elevations(listOf(place(it.fromM), place(it.toM))) }
            val straight = at.mapIndexed { i, m ->
                val k = stretches.indexOfFirst { m > it.fromM && m < it.toM }
                if (k < 0) ground[i] else portals[k][0] + (portals[k][1] - portals[k][0]) * (m - stretches[k].fromM) / (stretches[k].toM - stretches[k].fromM)
            }
            val survey = surveyed(http, folder.resolve("nvdb").resolve("${road.name}.txt"), at.map(::place))

            val known = at.indices.filter { survey[it] != null }
            val truth = known.map { survey[it]!! }
            val ways = listOf(ground, roadHeights(at, ground), straight, calm(straight)).map { heights -> known.map(heights::get) }
            fun worst(heights: List<Double>) = heights.zip(truth) { a, b -> abs(a - b) }.sorted().let { it[(it.size * 0.95).toInt()] }
            println("| ${road.name} | ${climb(truth)} | ${ways.joinToString(" | ") { "${climb(it)}" }} | ${ways.joinToString(", ") { "${worst(it).roundToInt()} m" }} |")

            assertTrue(known.size > at.size * 0.9, "${road.name}: only ${known.size} of ${at.size} places have a surveyed height")
            assertEquals(road.tunnelM, stretches.filter { it.kind == StructureKind.TUNNEL }.maxOf { it.toM - it.fromM }, 60.0, road.name)
            assertTrue(worst(ways[2]) < 35, "${road.name}: the heights with the real tunnels are off by ${worst(ways[2])} m")
        }
    }

    private fun climb(heights: List<Double>) = heights.zipWithNext { a, b -> maxOf(0.0, b - a) }.sum().roundToInt()

    /** Follows the heights only when they leave a band of 5 m, because the terrain beside a road in a mountainside is rough. */
    private fun calm(heights: List<Double>) = heights.drop(1).runningFold(heights.first()) { now, next -> now.coerceIn(next - 5, next + 5) }

    /** The height of the road surface at each place, null where the database has no road for cars within 25 m. */
    private suspend fun surveyed(http: HttpClient, file: Path, places: List<LatLon>): List<Double?> {
        if (!file.exists() || file.readLines().size != places.size) {
            val heights = places.map { place ->
                delay(100.milliseconds)
                val reply = http.get("https://nvdbapiles.atlas.vegvesen.no/vegnett/api/v4/posisjon?lat=${place.lat}&lon=${place.lon}&maks_avstand=25&maks_antall=5&srid=4326") {
                    header("X-Client", "yabrp")
                }
                if (reply.status.value == 404) return@map null
                check(reply.status.value == 200) { "NVDB answered with HTTP ${reply.status.value}" }
                Json.parseToJsonElement(reply.bodyAsText()).jsonArray.map { it.jsonObject }
                    .filter { it.getValue("vegsystemreferanse").jsonObject["strekning"]?.jsonObject?.get("trafikantgruppe")?.jsonPrimitive?.content == "K" }
                    .minByOrNull { it.getValue("avstand").jsonPrimitive.content.toDouble() }
                    // POINT Z (60.63 5.93 18.41)
                    ?.getValue("geometri")?.jsonObject?.getValue("wkt")?.jsonPrimitive?.content?.substringAfter('(')?.substringBefore(')')?.split(' ')?.getOrNull(2)?.toDouble()
            }
            file.parent.createDirectories()
            file.writeLines(heights.map { it?.toString() ?: "-" })
        }
        return file.readLines().map { it.toDoubleOrNull() }
    }
}
