package yabrp.server.structures

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLQueryComponent
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.chargers.Borders
import yabrp.server.dataserver.CountryFiles
import yabrp.server.dataserver.dataServer
import yabrp.server.osm.SharedFiles
import yabrp.shared.geo.LatLon
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Overpass and the data server are made up. */
class StructureLoadingTest {
    @TempDir
    lateinit var dir: Path

    private val boxes = mutableListOf<List<Double>>()
    private var fail: (List<Double>) -> Boolean = { false }
    private var busy = 0

    /** A map with one tunnel of 1.1 km in the west of Luxembourg, and the same one in Belgium. */
    private val overpass = HttpClient(MockEngine { request ->
        val query = request.body.toByteArray().decodeToString().decodeURLQueryComponent(plusIsSpace = true)
        val box = Regex("""bbox:([\d.,-]+)""").find(query)!!.groupValues[1].split(",").map { it.toDouble() }
        boxes += box
        if (busy-- > 0) return@MockEngine respondError(HttpStatusCode.GatewayTimeout)
        if (fail(box)) return@MockEngine respond("""{"elements":[],"remark":"runtime error: Query timed out"}""")
        val ways = listOf(6.05, 5.0).filter { it in box[1]..box[3] && 49.6 in box[0]..box[2] }.map {
            """{"type":"way","id":1,"geometry":[{"lat":49.6,"lon":$it},{"lat":49.61,"lon":$it}],"tags":{"highway":"trunk","tunnel":"yes","layer":"-1"}}"""
        }
        respond("""{"elements":[${ways.joinToString(",")}]}""")
    })

    private val road = listOf(LatLon(49.59, 6.05), LatLon(49.62, 6.05))

    @Test
    fun `the boxes cover a country, and only what is in it stays`() = runBlocking {
        val found = OverpassStructures(overpass, "http://overpass").structures("LU")
        assertEquals(6.05, found.single().line.first().lon)
        assertTrue(boxes.size in 1..4, "$boxes")
    }

    @Test
    fun `a box that is too much for the server is asked for in four parts`() = runBlocking {
        fail = { (south, _, north) -> north - south > 1.5 }
        assertEquals(1, OverpassStructures(overpass, "http://overpass", pause = {}).structures("LU").size)
        assertTrue(boxes.any { it[2] - it[0] == 1.0 })
    }

    @Test
    fun `a server that is busy is asked again later for the same box`() {
        val pauses = mutableListOf<Long>()
        val source = OverpassStructures(overpass, "http://overpass", pause = { pauses += it.inWholeSeconds })
        busy = 2
        assertEquals(1, runBlocking { source.structures("LU") }.size)
        assertEquals(1, boxes.take(3).distinct().size)
        assertTrue(boxes.all { it[2] - it[0] == 2.0 }, "$boxes")
        assertEquals(listOf(60L, 120L), pauses)

        busy = 100
        boxes.clear()
        assertFailsWith<IllegalStateException> { runBlocking { source.structures("LU") } }
        assertEquals(4, boxes.size)
    }

    @Test
    fun `after a failure it goes on where it stopped`() {
        val source = OverpassStructures(overpass, "http://overpass", pause = {})
        fail = { boxes.size > 1 }
        assertFailsWith<IllegalStateException> { runBlocking { source.structures("LU") } }
        val done = boxes.first()
        boxes.clear()
        fail = { false }

        assertEquals(1, runBlocking { source.structures("LU") }.size)
        assertTrue(done !in boxes, "$done in $boxes")
    }

    @Test
    fun `every country has boxes, and Norway not too many`() {
        assertTrue(Borders.boxes("NO", 2.0).size in 30..90, "${Borders.boxes("NO", 2.0).size}")
        assertTrue(Borders.boxes("LU", 2.0).any { it.south <= 49.6 && it.north >= 49.6 })
        assertEquals("NO", Borders.at(LatLon(60.79, 11.07)))
    }

    @Test
    fun `the roads of a yabrp server know their tunnels after the first load, also after a restart`() = runBlocking {
        val structures = RoadStructures(dir) { OverpassStructures(overpass, "http://overpass").structures(it).let { found -> writeStructures("LU", found) } }
        assertEquals(setOf("LU"), structures.along(road).missing)

        structures.load("LU")

        for (one in listOf(structures, RoadStructures(dir) { error("not again") })) {
            val found = one.along(road)
            assertEquals(emptySet(), found.missing)
            assertEquals(1112.0, found.stretches.single().run { toM - fromM }, 25.0)
        }
        assertEquals(emptySet(), structures.due(setOf("LU")))
        assertEquals(setOf("LU"), structures.due(setOf("LU"), Instant.now() + Duration.ofDays(31)))
    }

    @Test
    fun `a file with less than half of the old one is not taken`() = runBlocking {
        var count = 10
        val structures = RoadStructures(dir) { writeStructures("LU", List(count) { Structure(StructureKind.TUNNEL, listOf(LatLon(49.6, 6.0 + it / 100.0), LatLon(49.61, 6.0 + it / 100.0)), -1) }) }
        structures.load("LU")
        count = 4
        assertContains(assertFailsWith<IllegalStateException> { structures.load("LU") }.message!!, "only 4")
        assertEquals(1, structures.along(road.map { it.copy(lon = 6.09) }).stretches.size)
    }

    @Test
    fun `a data server hands them out, and a yabrp server takes them only once`() = testApplication {
        val served = RoadStructures(dir.resolve("server")) { writeStructures("LU", OverpassStructures(overpass, "http://overpass").structures("LU")) }
        served.load("LU")
        application { dataServer(CountryFiles(dir.resolve("chargers"), listOf("LU")), osm = mapOf("structures" to served)) }
        assertContains(client.get("/v1/structures.json").bodyAsText(), "ODbL")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/structures/NO.json.gz").status)

        val asked = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            asked += request.url.encodedPath
            val reply = client.get(request.url.encodedPath)
            if (reply.status == HttpStatusCode.OK) respond(reply.bodyAsBytes()) else respondError(reply.status)
        })
        val source = SharedFiles(http, "http://data", "structures")
        val mine = RoadStructures(dir.resolve("mine")) { source.file(it, bytes(it)) }
        repeat(2) { mine.load("LU") }

        assertEquals(1, mine.along(road).stretches.size)
        assertEquals(listOf("/v1/structures.json", "/v1/structures/LU.json.gz", "/v1/structures.json"), asked)
    }
}
