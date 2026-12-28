package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.LatLon
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ImportChargersTest {
    @TempDir
    lateinit var dir: Path

    private var reply = station(1)
    private var status = HttpStatusCode.OK
    private val client = HttpClient(MockEngine { respond(reply, status) })
    private val store by lazy { ChargerStore(Database(dir.resolve("test.db")).apply { migrate() }) }
    private val data = mapOf("YABRP_DATA_URL" to "https://data.example")
    private val osm = mapOf("YABRP_CHARGER_SOURCE" to "osm")

    @Test
    fun `without a key every country comes from the data server that is set, and until there is one from the open sources`() {
        assertIs<SharedImporter>(importer("NO", data))
        assertIs<SharedImporter>(importer("NO", data + mapOf("YABRP_NOBIL_KEY" to " ", "YABRP_OCM_KEY" to "")))
        assertIs<OsmImporter>(importer("NO", mapOf()))
        assertIs<BundesnetzagenturImporter>(importer("DE", mapOf()))
    }

    @Test
    fun `an own key is used for the countries of its source`() {
        val nobil = mapOf("YABRP_NOBIL_KEY" to "a")

        assertIs<NobilImporter>(importer("NO", nobil))
        assertIs<NobilImporter>(importer("SE", nobil + ("YABRP_OCM_KEY" to "b")))
        assertIs<OcmImporter>(importer("GR", nobil + ("YABRP_OCM_KEY" to "b")))
        assertIs<SharedImporter>(importer("GR", nobil + data))
        assertIs<OsmImporter>(importer("GR", nobil))
    }

    @Test
    fun `the setting names the source`() {
        val key = mapOf("YABRP_NOBIL_KEY" to "a")

        assertIs<SharedImporter>(importer("NO", key + data + ("YABRP_CHARGER_SOURCE" to "shared")))
        assertFailsWith<IllegalStateException> { importer("NO", key + ("YABRP_CHARGER_SOURCE" to "shared")) }
        assertIs<OsmImporter>(importer("NO", key + osm))
        assertIs<NobilImporter>(importer("NO", key + ("YABRP_CHARGER_SOURCE" to "own")))
        assertIs<BundesnetzagenturImporter>(importer("DE", key + ("YABRP_CHARGER_SOURCE" to "open")))
        assertFailsWith<IllegalStateException> { importer("GR", key + ("YABRP_CHARGER_SOURCE" to "own")) }
        assertFailsWith<IllegalStateException> { importer("NO", key + ("YABRP_CHARGER_SOURCE" to "typo")) }
    }

    @Test
    fun `an error never shows a key or the reply`() {
        val env = mapOf("YABRP_NOBIL_KEY" to "secret-key")

        assertEquals("bad header ***", reason(IllegalArgumentException("bad header secret-key"), env))
        val parse = assertFailsWith<Exception> { Json.parseToJsonElement("""{"Contact_info":"Kari 99887766" broken""") }
        assertFalse("Kari" in reason(parse, env))
    }

    @Test
    fun `an import stores the chargers and says how many`() {
        assertEquals("NO: 1 stations, 1 with a known plug and power", import("NO"))

        assertEquals(listOf("osm:node/1"), stored())
    }

    @Test
    fun `a failed or empty import keeps the old chargers`() {
        import("NO")

        dir.resolve("charger-cache").toFile().deleteRecursively()
        status = HttpStatusCode.InternalServerError
        assertFailsWith<IllegalStateException> { import("NO") }

        status = HttpStatusCode.OK
        reply = """{"elements":[]}"""
        assertFailsWith<IllegalStateException> { import("NO") }

        reply = station(2).dropLast(20)
        assertFailsWith<IllegalArgumentException> { import("NO") }

        assertEquals(listOf("osm:node/1"), stored())
    }

    @Test
    fun `a slow source does not hold up a country of another source`() = runBlocking {
        val open = mapOf("YABRP_CHARGER_SOURCE" to "open")
        val asked = CompletableDeferred<Unit>()
        val page = """<a href="https://data.bundesnetzagentur.de/Ladesaeulenregister_BNetzA_2026-12-08.csv">"""
        val list = """
            Ladeeinrichtungs-ID;Betreiber;Anzeigename (Karte);Status;Nennleistung Ladeeinrichtung [kW];Straße;Hausnummer;Ort;Breitengrad;Längengrad;Standortbezeichnung;Steckertypen1;Nennleistung Stecker1
            1;Test;Test;In Betrieb;22;Am Ring;1;Kassel;50,5;8,25;;AC Typ 2 Steckdose;22
        """.trimIndent()
        val client = HttpClient(MockEngine { request ->
            val url = request.url.toString()
            if ("bundesnetzagentur" !in url) { asked.complete(Unit); awaitCancellation() }
            respond(if (url.endsWith(".csv")) list else page)
        })
        val spain = launch { importCountry("ES", open, client, dir, store) }
        asked.await()

        assertEquals("DE: 1 stations, 1 with a known plug and power", withTimeout(5_000) { importCountry("DE", open, client, dir, store) })
        spain.cancel()
    }

    @Test
    fun `a country must be an ISO code`() {
        assertFailsWith<IllegalArgumentException> { import("../NO") }
        assertFailsWith<IllegalArgumentException> { import("Norway") }
    }

    private fun importer(country: String, env: Map<String, String>) = chargerImporter(country, env, client, dir)

    private fun import(country: String) = runBlocking { importCountry(country, osm, client, dir, store) }

    private fun stored() = runBlocking { store.near(listOf(LatLon(60.5, 10.5)), 1_000.0) }.map { it.id }

    private fun station(id: Int) = """{"elements":[{"type":"node","id":$id,"lat":60.5,"lon":10.5,
        "tags":{"amenity":"charging_station","socket:type2":"2","socket:type2:output":"22 kW"}}]}"""
}
