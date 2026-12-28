package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.FormDataContent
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

/** Made-up stations in the format of the NOBIL API documentation, version 3, revision 2026-08-16. */
class NobilImporterTest {
    private var reply = dump(station())
    private val engine = MockEngine { respond(reply) }
    private val importer = NobilImporter(HttpClient(engine), "test-key")

    @Test
    fun `a station becomes a charger with credit`() {
        reply = dump(
            station(connectors = """"1":${connector(39, 24, "150 kW DC")},"2":${connector(39, 24, "150 kW DC")},
                "3":${connector(32, 11, "22 kW - 400V 3-phase max 32A")}"""),
        )

        assertEquals(
            listOf(
                Charger(
                    id = "nobil:NOR_99999",
                    name = "Test station",
                    position = LatLon(59.5, 10.5),
                    network = "Test owner",
                    connectors = listOf(Connector(Plug.CCS2, 150.0, 2), Connector(Plug.TYPE2, 22.0, 1)),
                    source = "nobil",
                    attribution = "NOBIL by Enova, CC BY 4.0, https://nobil.no",
                    // 12:19:20 in Oslo, summer time.
                    updated = Instant.parse("2026-04-15T10:19:20Z"),
                ),
            ),
            import(),
        )
    }

    @Test
    fun `plug types follow the attribute list`() {
        assertEquals(Plug.CHADEMO, plug(30))
        assertEquals(Plug.TYPE2, plug(32))
        assertEquals(Plug.CCS2, plug(39))
        assertEquals(Plug.TYPE2, plug(50))
        assertEquals(Plug.TYPE2, plug(60))
        assertEquals(Plug.OTHER, plug(40))
        assertEquals(Plug.OTHER, plug(14))
    }

    @Test
    fun `power comes from the text or from the capacity number`() {
        assertEquals(62.5, power(38, "62,5 kW DC"))
        assertEquals(320.0, power(46, "320 KW DC"))
        // The example in the documentation has no kW in the text.
        assertEquals(3.6, power(7, "230V 1-phase max 16A"))
        assertEquals(50.0, power(13, "500VDC max 100A"))
        assertEquals(null, power(0, "Unspecified"))
    }

    @Test
    fun `the flat connector block of the documentation example is one kind of connector`() {
        reply = dump(station(connectors = connector(39, 13, "50 kW - 500VDC max 100A").removeSurrounding("{", "}")))

        assertEquals(listOf(Connector(Plug.CCS2, 50.0, null)), import().single().connectors)
    }

    @Test
    fun `a station without connectors has an empty list, as PHP writes it`() {
        reply = dump(station().replace(Regex(""""conn":\{.*\}\}\}"""), """"conn":[]}}"""))

        assertEquals(listOf(), import().single().connectors)
    }

    @Test
    fun `hydrogen and connectors for trucks, buses and boats are left out`() {
        reply = dump(
            station(connectors = """"1":${connector(70, 27, "700 bar")},"2":${connector(39, 25, "350 kW DC", vehicle = 10)},
                "3":${connector(39, 24, "150 kW DC", vehicle = 15)}"""),
        )

        assertEquals(listOf(Connector(Plug.CCS2, 150.0, 1)), import().single().connectors)
    }

    @Test
    fun `stations that are closed, not public or without a position are left out`() {
        reply = dump(
            station(id = "NOR_1", active = false),
            station(id = "NOR_2", availability = 3),
            station(id = "NOR_3", position = ""),
            station(id = "NOR_4", position = "(0,0)"),
            station(id = "NOR_5", availability = 2),
        )

        assertEquals(listOf("nobil:NOR_5"), import().map { it.id })
    }

    @Test
    fun `the key is in the form and never in the address`() {
        import()

        val request = engine.requestHistory.single()
        val form = (request.body as FormDataContent).formData
        assertFalse("test-key" in request.url.toString())
        assertEquals("https://nobil.no/api/server/datadump.php", request.url.toString())
        assertEquals(listOf("test-key", "NOR", "json", "false"), listOf("apikey", "countrycode", "format", "file").map { form[it] })
    }

    @Test
    fun `a reply without stations is a failure`() {
        reply = """{"error":"Invalid key"}"""

        assertFailsWith<IllegalStateException> { import() }
    }

    private fun import() = runBlocking { importer.chargers("NO") }

    private fun plug(id: Int): Plug {
        reply = dump(station(connectors = """"1":${connector(id, 24, "150 kW DC")}"""))
        return import().single().connectors.single().plug
    }

    private fun power(id: Int, text: String): Double? {
        reply = dump(station(connectors = """"1":${connector(39, id, text)}"""))
        return import().single().connectors.singleOrNull()?.powerKw
    }

    private fun attribute(id: Int, value: Int, text: String = "Test") =
        """"$id":{"attrtypeid":"$id","attrname":"Test","attrvalid":"$value","trans":"$text","attrval":""}"""

    private fun connector(plug: Int, capacity: Int, text: String, vehicle: Int = 1) =
        "{${attribute(4, plug)},${attribute(5, capacity, text)},${attribute(17, vehicle)}}"

    private fun station(
        id: String = "NOR_99999",
        active: Boolean = true,
        position: String = "(59.5,10.5)",
        availability: Int = 1,
        connectors: String = """"1":${connector(39, 24, "150 kW DC")}""",
    ) = """{"csmd":{"id":99999,"name":"Test station","Active":$active,"Street":"Test street","Land_code":"nor",
        "Owned_by":"Test owner","Number_charging_points":3,"Position":"$position","Updated":"2026-04-15 12:19:20",
        "Station_status":1,"International_id":"$id"},
        "attr":{"st":{${attribute(2, availability)}},"conn":{$connectors}}}"""

    private fun dump(vararg stations: String) =
        """{"Provider":"NOBIL.no","Rights":"Creative Commons 4.0 Unported License","apiver":"3",
        "chargerstations":[${stations.joinToString()}]}"""
}
