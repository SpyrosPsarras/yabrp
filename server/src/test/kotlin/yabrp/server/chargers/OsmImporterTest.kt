package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.setLastModifiedTime
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** The replies are made up, in the format of Overpass and the tags of the OpenStreetMap wiki. */
class OsmImporterTest {
    @TempDir
    lateinit var dir: Path

    private var reply = overpass(node(1, """"socket:type2":"2","socket:type2:output":"22 kW""""))
    private var status = HttpStatusCode.OK
    private val engine = MockEngine { respond(reply, status) }
    private val importer by lazy { OsmImporter(HttpClient(engine), "https://overpass.example/api", dir.resolve("cache")) }

    @Test
    fun `a node becomes a charger with credit`() {
        reply = overpass(
            node(
                7,
                """"name":"Test North","brand":"Test brand","operator":"Test operator",
                "socket:type2_combo":"4","socket:type2_combo:output":"150 kW",
                "socket:chademo":"1","socket:chademo:output":"62.5 kW"""",
            ),
        )

        assertEquals(
            listOf(
                Charger(
                    id = "osm:node/7",
                    name = "Test North",
                    position = LatLon(60.5, 10.5),
                    network = "Test brand",
                    connectors = listOf(Connector(Plug.CCS2, 150.0, 4), Connector(Plug.CHADEMO, 62.5, 1)),
                    source = "osm",
                    attribution = "© OpenStreetMap contributors, ODbL 1.0, https://www.openstreetmap.org/copyright",
                    updated = null,
                ),
            ),
            import(),
        )
    }

    @Test
    fun `without a name a short description says where to look`() {
        fun name(tags: String): String {
            reply = overpass(node(1, """$tags,"socket:type2":"1","socket:type2:output":"22 kW""""))
            dir.resolve("cache").toFile().deleteRecursively()
            return import().single().name
        }
        assertEquals("Recharge McDonald's Exampletown", name(""""brand":"Recharge","description":"Recharge McDonald's Exampletown""""))
        assertEquals("InCharge", name(""""description":"InCharge""""))
        assertEquals("Real name", name(""""name":"Real name","description":"Something""""))
        // These say nothing about the place.
        for (no in listOf("22 kW", "Maxeffekt 22kW/uttag", "8x 22kWh, Clever", "Type-2 car charger", "See https://example.org", "First line\\nsecond line", "Long ".repeat(13))) {
            assertEquals("Test brand", name(""""brand":"Test brand","description":"$no""""), no)
        }
    }

    @Test
    fun `the date of the last edit comes along, and the names of the mappers never reach the disk`() {
        val element = """
            {
              "type": "node",
              "id": 5,
              "lat": 60.5,
              "lon": 10.5,
              "timestamp": "2024-02-01T16:31:20Z",
              "version": 4,
              "changeset": 1,
              "user": "some, \"mapper",
              "uid": 77,
              "tags": {
                "amenity": "charging_station",
                "socket:type2": "1",
                "socket:type2:output": "22 kW",
                "user": "kept"
              }
            }
        """.trimIndent()
        reply = "{\n  \"elements\": [\n\n$element\n\n  ]\n}\n"

        repeat(2) { assertEquals(java.time.Instant.parse("2024-02-01T16:31:20Z"), import().single().updated) }

        val kept = dir.resolve("cache").toFile().walk().filter { it.isFile }.single().readText()
        assertFalse("mapper" in kept || "77" in kept, kept)
        assertTrue("kept" in kept)
    }

    @Test
    fun `a fast plug without a power stays, marked as unknown`() {
        assertEquals(listOf(Connector(Plug.CCS2, 50.0, 4, powerKnown = false), Connector(Plug.CHADEMO, 50.0, 2, powerKnown = false)), connectors(""""socket:type2_combo":"4","socket:chademo":"2""""))
        assertEquals(emptyList(), connectors(""""socket:type2_combo":"no""""))
    }

    @Test
    fun `the power of the station counts for CCS, and a list can have commas`() {
        assertEquals(listOf(Connector(Plug.CCS2, 150.0, 2), Connector(Plug.CHADEMO, 50.0, 1, powerKnown = false)), connectors(""""socket:type2_combo":"2","socket:chademo":"1","charging_station:output":"150 kW""""))
        assertEquals(listOf(300.0, 400.0), connectors(""""socket:type2_combo":"4","socket:type2_combo:output":"300 kW, 400 kW"""").map { it.powerKw })
        assertEquals(listOf(62.5), connectors(""""socket:chademo":"1","socket:chademo:output":"62,5 kW"""").map { it.powerKw })
    }

    @Test
    fun `an area sits at its center and is named after its operator`() {
        reply = overpass(
            """{"type":"way","id":8,"center":{"lat":61.5,"lon":11.5},"nodes":[1,2],"tags":{"amenity":"charging_station",
            "operator":"Test operator","socket:type2":"1","socket:type2:output":"11 kW"}}""",
        )

        val charger = import().single()

        assertEquals("osm:way/8", charger.id)
        assertEquals(LatLon(61.5, 11.5), charger.position)
        assertEquals("Test operator", charger.name)
    }

    @Test
    fun `plug types follow the wiki`() {
        assertEquals(Plug.TYPE2, plug("type2"))
        assertEquals(Plug.TYPE2, plug("type2_cable"))
        assertEquals(Plug.CCS2, plug("type2_combo"))
        assertEquals(Plug.CCS2, plug("tesla_supercharger_ccs"))
        assertEquals(Plug.CHADEMO, plug("chademo"))
        assertEquals(Plug.OTHER, plug("tesla_supercharger"))
        assertEquals(Plug.OTHER, plug("type1_combo"))
    }

    @Test
    fun `power is read as people write it`() {
        assertEquals(22.0, power("22kW"))
        assertEquals(3.6, power("3,6 kW"))
        assertEquals(50.0, power("50Kw"))
        assertEquals(350.0, power("350"))
        assertEquals(11.0, power("11000 W"))
    }

    @Test
    fun `a power that says nothing is unknown`() {
        assertEquals(null, power("yes"))
        assertEquals(null, power("0 kW"))
        assertEquals(null, power("350000"))
        assertEquals(null, power("50-150 kW"))
    }

    @Test
    fun `lists of counts and powers belong together`() {
        assertEquals(
            listOf(Connector(Plug.CCS2, 400.0, 4), Connector(Plug.CCS2, 300.0, 12)),
            connectors(""""socket:type2_combo":"4;12","socket:type2_combo:output":"400;300""""),
        )
    }

    @Test
    fun `a count that is not a number is unknown`() {
        assertEquals(
            listOf(Connector(Plug.TYPE2, 22.0, null)),
            connectors(""""socket:type2":"yes","socket:type2:output":"22 kW""""),
        )
    }

    @Test
    fun `a slow plug without a power is left out and the station stays`() {
        assertEquals(listOf(), connectors(""""socket:type2":"2""""))
    }

    @Test
    fun `a socket that is not there is left out`() {
        assertEquals(listOf(), connectors(""""socket:type2":"no","socket:type2:output":"22 kW""""))
    }

    @Test
    fun `stations that the public or cars cannot use are left out`() {
        val socket = """"socket:type2":"2","socket:type2:output":"22 kW""""
        reply = overpass(
            node(1, """"access":"private",$socket"""),
            node(2, """"access":"employees",$socket"""),
            node(3, """"motorcar":"no",$socket"""),
            node(4, """"access":"customers",$socket"""),
            node(5, """"access":"yes",$socket"""),
        )

        assertEquals(listOf("osm:node/4", "osm:node/5"), import().map { it.id })
    }

    @Test
    fun `the request asks for one country`() {
        import()

        val query = (engine.requestHistory.single().body as FormDataContent).formData["data"]!!
        assertContains(query, """area["ISO3166-1"="NO"][admin_level=2]""")
        assertContains(query, "nwr[amenity=charging_station]")
    }

    @Test
    fun `a second import on the same day uses the file`() {
        val first = import()

        assertEquals(first, import())
        assertEquals(1, engine.requestHistory.size)
    }

    @Test
    fun `a file older than a day is fetched again`() {
        import()
        dir.resolve("cache").listDirectoryEntries().single()
            .setLastModifiedTime(FileTime.from(Instant.now() - Duration.ofHours(25)))

        import()

        assertEquals(2, engine.requestHistory.size)
    }

    @Test
    fun `a query that Overpass gave up on is a failure, also with status 200`() {
        val good = reply
        reply = """{"elements":[${node(1, """"socket:type2":"2","socket:type2:output":"22 kW"""")}],
            "remark":"runtime error: Query timed out in \"query\" at line 3 after 180 seconds."}"""
        assertFailsWith<IllegalStateException> { import() }

        reply = good
        assertEquals(1, import().size) // The bad reply is not in the cache.
    }

    @Test
    fun `an empty reply is not kept in the cache`() {
        val good = reply
        reply = overpass()
        assertFailsWith<IllegalStateException> { import() }

        reply = good
        assertEquals(1, import().size)
    }

    @Test
    fun `a busy server is a failure`() {
        status = HttpStatusCode.InternalServerError

        assertFailsWith<IllegalStateException> { import() }
    }

    @Test
    fun `the age is that of the map, also when the reply comes from the disk`() = runBlocking {
        val reply = """{"osm3s":{"timestamp_osm_base":"2026-12-26T21:21:21Z"},"elements":[{"type":"node","id":1,"lat":60.5,"lon":10.5,"tags":{"amenity":"charging_station"}}]}"""
        val folder = java.nio.file.Files.createTempDirectory("osm")
        repeat(2) { round ->
            val client = HttpClient(MockEngine { if (round == 0) respond(reply) else error("not again") })
            val importer = OsmImporter(client, "http://overpass", folder).also { it.chargers("NO") }
            assertEquals(java.time.Instant.parse("2026-12-26T21:21:21Z"), importer.asOf)
        }
        folder.toFile().deleteRecursively()
        Unit
    }

    private fun import() = runBlocking { importer.chargers("NO") }

    private fun connectors(tags: String): List<Connector> {
        reply = overpass(node(1, tags))
        dir.resolve("cache").toFile().deleteRecursively()
        return import().single().connectors
    }

    private fun plug(name: String) = connectors(""""socket:$name":"1","socket:$name:output":"50 kW"""").single().plug

    private fun power(text: String) =
        connectors(""""socket:type2":"1","socket:type2:output":"$text"""").singleOrNull()?.powerKw

    private fun node(id: Int, tags: String) =
        """{"type":"node","id":$id,"lat":60.5,"lon":10.5,"tags":{"amenity":"charging_station",$tags}}"""

    private fun overpass(vararg elements: String) =
        """{"version":0.6,"osm3s":{"copyright":"ODbL"},"elements":[${elements.joinToString()}]}"""
}
