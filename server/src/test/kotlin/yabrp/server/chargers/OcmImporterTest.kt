package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** Made-up sites in the format of the Open Charge Map API 3.1 description. */
class OcmImporterTest {
    private var sites = listOf(site(5))
    private val engine = MockEngine { request ->
        val after = request.url.parameters["greaterthanid"]!!.toInt()
        // Two per page, whatever the client asks for: the server has a limit that it does not document.
        val page = sites.filter { Regex(""""ID":(\d+)""").find(it)!!.groupValues[1].toInt() > after }.take(2)
        respond("[${page.joinToString()}]")
    }
    private val importer = OcmImporter(HttpClient(engine), "test-key")

    @Test
    fun `a site becomes a charger with the credit of its data provider`() {
        assertEquals(
            listOf(
                Charger(
                    id = "ocm:5",
                    name = "Test site",
                    position = LatLon(59.5, 10.5),
                    network = "Test operator",
                    connectors = listOf(Connector(Plug.CCS2, 50.0, 2)),
                    source = "ocm",
                    attribution = "Open Charge Map, Test provider, CC BY 4.0",
                    updated = Instant.parse("2026-01-02T03:04:00Z"),
                ),
            ),
            import(),
        )
    }

    @Test
    fun `all pages are read`() {
        sites = (1..5).map { site(it) }

        assertEquals((1..5).map { "ocm:$it" }, import().map { it.id })
    }

    @Test
    fun `plug types follow the reference data`() {
        sites = listOf(site(1, connections = listOf(25, 1036, 33, 2, 27, 32).joinToString { connection(it) }))

        assertEquals(
            listOf(Plug.TYPE2, Plug.TYPE2, Plug.CCS2, Plug.CHADEMO, Plug.OTHER, Plug.OTHER),
            import().single().connectors.map { it.plug },
        )
    }

    @Test
    fun `a connection without a power or out of order is left out`() {
        val broken = """{"ID":2,"ConnectionTypeID":33,"PowerKW":50,"StatusType":{"IsOperational":false,"ID":100}}"""
        sites = listOf(site(1, connections = """{"ID":1,"ConnectionTypeID":33},$broken"""))

        assertEquals(listOf(), import().single().connectors)
    }

    @Test
    fun `closed and private sites are left out`() {
        sites = listOf(site(1, operational = false), site(2, usage = 2), site(3, usage = 4))

        assertEquals(listOf("ocm:3"), import().map { it.id })
    }

    @Test
    fun `the key is in the header and never in the address`() {
        import()

        val request = engine.requestHistory.first()
        assertEquals("test-key", request.headers["X-API-Key"])
        assertEquals("NO", request.url.parameters["countrycode"])
        assertFalse("test-key" in request.url.toString())
    }

    @Test
    fun `a reply that is not a list is a failure`() {
        val refused = OcmImporter(HttpClient(MockEngine { respond("""{"error":"no"}""") }), "test-key")

        assertFailsWith<IllegalArgumentException> { runBlocking { refused.chargers("NO") } }
    }

    private fun import() = runBlocking { importer.chargers("NO") }

    private fun connection(type: Int) =
        """{"ID":1,"ConnectionTypeID":$type,"StatusType":{"IsOperational":true,"ID":50},"PowerKW":50,"Quantity":2}"""

    private fun site(id: Int, operational: Boolean = true, usage: Int = 4, connections: String = connection(33)) =
        """{"ID":$id,"DataProvider":{"Title":"Test provider","License":"CC BY 4.0","ID":1},
        "OperatorInfo":{"Title":"Test operator","ID":2},"UsageTypeID":$usage,
        "StatusType":{"IsOperational":$operational,"ID":50},
        "AddressInfo":{"ID":3,"Title":"Test site","Latitude":59.5,"Longitude":10.5},
        "Connections":[$connections],"DateLastStatusUpdate":"2026-01-02T03:04:00Z"}"""
}
