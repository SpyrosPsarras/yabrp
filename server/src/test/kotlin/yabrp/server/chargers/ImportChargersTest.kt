package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.LatLon
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class ImportChargersTest {
    @TempDir
    lateinit var dir: Path

    private var reply = station(1)
    private var status = HttpStatusCode.OK
    private val client = HttpClient(MockEngine { respond(reply, status) })
    private val store by lazy { ChargerStore(Database(dir.resolve("test.db")).apply { migrate() }) }
    private val osm = mapOf("YABRP_CHARGER_SOURCE" to "osm")

    @Test
    fun `NOBIL has Norway and Sweden, Open Charge Map has the rest`() {
        val keys = mapOf("YABRP_NOBIL_KEY" to "a", "YABRP_OCM_KEY" to "b")

        assertIs<NobilImporter>(importer("NO", keys))
        assertIs<NobilImporter>(importer("SE", keys))
        assertIs<OcmImporter>(importer("GR", keys))
        assertIs<OcmImporter>(importer("NO", keys - "YABRP_NOBIL_KEY"))
    }

    @Test
    fun `OpenStreetMap is used only when it is named`() {
        assertIs<OsmImporter>(importer("NO", osm + ("YABRP_NOBIL_KEY" to "a")))
        assertFailsWith<IllegalStateException> { importer("NO", mapOf("YABRP_OCM_KEY" to "")) }
        assertFailsWith<IllegalStateException> { importer("NO", mapOf("YABRP_CHARGER_SOURCE" to "typo", "YABRP_OCM_KEY" to "b")) }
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
