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
import yabrp.server.dataserver.dataServer
import yabrp.server.files.FileStore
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
        // A car ferry in two pieces, a boat for people, and the roads at both quays of the ferry.
        val ferry = if (box[1] > 6.1 || box[3] < 6.14 || 49.7 !in box[0]..box[2]) emptyList() else listOf(
            """{"type":"way","id":2,"geometry":[{"lat":49.7,"lon":6.10},{"lat":49.7,"lon":6.12}],"tags":{"route":"ferry","motor_vehicle":"yes","name":"A - B"}}""",
            """{"type":"way","id":3,"geometry":[{"lat":49.7,"lon":6.12},{"lat":49.7,"lon":6.14}],"tags":{"route":"ferry","ferry":"secondary"}}""",
            """{"type":"way","id":4,"geometry":[{"lat":49.7,"lon":6.12},{"lat":49.8,"lon":6.12}],"tags":{"route":"ferry","foot":"yes"}}""",
            """{"type":"node","id":5,"lat":49.7,"lon":6.10}""", """{"type":"node","id":6,"lat":49.7,"lon":6.14}""",
        )
        respond("""{"elements":[${(ways + ferry).joinToString(",")}]}""")
    })

    private suspend fun OverpassStructures.structures(country: String) = readStructures(make(country).bytes, country)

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

    private fun store(folder: String = "files") = FileStore(dir.resolve(folder), listOf(STRUCTURE_FILES))
    private val env = mapOf("YABRP_OVERPASS_URL" to "http://overpass")

    @Test
    fun `the roads of a yabrp server know their tunnels after the first load, also after a restart`() = runBlocking {
        val store = store()
        val keeper = overpassStructureKeeper(env, overpass, store)
        assertEquals(setOf("LU"), RoadStructures(store).along(road).missing)

        keeper.makeDue(setOf("LU"))

        for (one in listOf(store, store())) {
            val found = RoadStructures(one).along(road)
            assertEquals(emptySet(), found.missing)
            assertEquals(1112.0, found.stretches.single().run { toM - fromM }, 25.0)
        }
        assertEquals(emptyList(), keeper.due(setOf("LU")))
        assertEquals(listOf("LU"), keeper.due(setOf("LU"), Instant.now() + Duration.ofDays(31)))
    }

    @Test
    fun `a file with less than half of the old one is not taken, and a new one is seen at once`() = runBlocking {
        var count = 10
        val store = store()
        fun make() = store.publish(STRUCTURE_FILES, "LU", writeStructures("LU", List(count) { Structure(StructureKind.TUNNEL, listOf(LatLon(49.6, 6.0 + it / 100.0), LatLon(49.61, 6.0 + it / 100.0)), -1) }))
        val roads = RoadStructures(store)
        suspend fun at(lon: Double) = roads.along(road.map { it.copy(lon = lon) }).stretches.size
        make()
        count = 4
        assertContains(assertFailsWith<IllegalStateException> { make() }.message!!, "only 4")
        assertEquals(listOf(1, 0), listOf(at(6.09), at(6.10)))
        count = 11
        make()
        assertEquals(1, at(6.10))
    }

    @Test
    fun `the car ferries come with the tunnels`() = runBlocking {
        val store = store()
        overpassStructureKeeper(env, overpass, store).makeDue(setOf("LU"))
        val ferry = RoadStructures(store).ferriesNear(LatLon(49.701, 6.12)).single()
        assertEquals("A - B", ferry.name)
        assertEquals(setOf(LatLon(49.7, 6.10), LatLon(49.7, 6.14)), setOf(ferry.line.first(), ferry.line.last()))
        assertTrue(ferry.estimated)
    }

    @Test
    fun `a data server hands them out, and a yabrp server takes them only once`() = testApplication {
        val served = store("server")
        overpassStructureKeeper(env, overpass, served).makeDue(setOf("LU"))
        application { dataServer(served) }
        assertContains(client.get("/v1/files.json").bodyAsText(), "ODbL")
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/structures/NO.json.gz").status)

        val asked = mutableListOf<String>()
        val http = HttpClient(MockEngine { request ->
            asked += request.url.encodedPath
            val reply = client.get(request.url.encodedPath)
            if (reply.status == HttpStatusCode.OK) respond(reply.bodyAsBytes()) else respondError(reply.status)
        })
        val mine = store("mine")
        val keeper = structureKeeper(mapOf("YABRP_DATA_URL" to "http://data"), http, mine)
        keeper.makeDue(setOf("LU"))
        keeper.makeDue(setOf("LU"), Instant.now() + Duration.ofDays(31))

        assertEquals(1, RoadStructures(mine).along(road).stretches.size)
        assertEquals(listOf("/v1/files.json", "/v1/structures/LU.json.gz", "/v1/files.json"), asked)
    }
}
