package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.files.FileEntry
import yabrp.server.files.FileList
import yabrp.server.files.sha256
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import java.io.IOException
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

class SharedImporterTest {
    @TempDir
    lateinit var dir: Path

    private val osm = sources.single { it.name == "osm" }
    private var file = file("osm:node/1")
    private var entry = entry(file)
    private var down = false
    private val asked = mutableListOf<String>()
    private val client = HttpClient(MockEngine { request ->
        asked += request.url.toString()
        if (down) throw IOException("connection refused")
        when (request.url.encodedPath) {
            "/v1/files.json" -> respond(Json.encodeToString(FileList(1, listOf(entry))))
            "/v1/chargers/NO.json.gz" -> respond(file)
            else -> respondError(HttpStatusCode.NotFound)
        }
    })
    private val env = mapOf("YABRP_DATA_URL" to "https://data.example/", "YABRP_CHARGER_COUNTRIES" to "NO")
    private val store by lazy { ChargerStore(Database(dir.resolve("test.db")).apply { migrate() }) }

    @Test
    fun `a new server gets its chargers without a key`() {
        import()

        assertEquals(listOf("osm:node/1"), stored())
        assertEquals(listOf("https://data.example/v1/files.json", "https://data.example/v1/chargers/NO.json.gz"), asked)
    }

    @Test
    fun `an unchanged file is not asked for again`() {
        import()
        asked.clear()

        import()

        assertEquals(listOf("https://data.example/v1/files.json"), asked)
        assertEquals(listOf("osm:node/1"), stored())
    }

    @Test
    fun `a new file replaces the old chargers`() {
        import()
        publish(file("osm:node/2"))

        import()

        assertEquals(listOf("osm:node/2"), stored())
    }

    @Test
    fun `the age is that of the data on the server, also when the file did not change`() {
        import()
        assertEquals(Instant.parse("2026-12-26T00:00:00Z"), runBlocking { store.summary() }.second)

        entry = entry.copy(asOf = "2026-12-27T00:00:00Z")
        import()

        assertEquals(Instant.parse("2026-12-27T00:00:00Z"), runBlocking { store.summary() }.second)
    }

    @Test
    fun `a broken file in the cache is fetched again`() {
        import()
        dir.resolve("charger-cache/shared-NO.json.gz").writeText("broken")

        import()

        assertEquals(listOf("osm:node/1"), stored())
    }

    @Test
    fun `the old chargers stay when anything is wrong, and the next good file works`() {
        import()
        val good = file("osm:node/2")
        fun refused(message: String, change: () -> Unit) {
            publish(good)
            down = false
            change()
            assertContains(assertFailsWith<IllegalStateException> { import() }.message!!, message)
            assertEquals(listOf("osm:node/1"), stored())
        }

        refused("did not answer") { down = true }
        refused("size") { file = good.copyOf(good.size / 2) }
        refused("size") { file = good + 0 }
        refused("checksum") { file = good.copyOf().also { it[30] = (it[30] + 1).toByte() } }
        refused("checksum") { entry = entry.copy(sha256 = "0".repeat(64)) }
        refused("too large") { entry = entry.copy(size = Int.MAX_VALUE) }
        refused("entries") { entry = entry.copy(count = 5) }
        refused("time") { entry = entry.copy(asOf = "yesterday") }
        refused("time") { entry = entry.copy(asOf = "2999-01-01T00:00:00Z") }
        refused("format") { publish(ByteArray(100)) }

        down = false
        publish(good)
        import()
        assertEquals(listOf("osm:node/2"), stored())
    }

    @Test
    fun `a country that the server does not have is named with those it has`() {
        val message = assertFailsWith<IllegalStateException> { runBlocking { importCountry("GR", env, client, dir, store) } }.message!!

        assertContains(message, "no chargers for GR")
        assertContains(message, "NO")
    }

    @Test
    fun `the refresh asks once a day, and after a failure every hour`() {
        val waits = mutableListOf<Duration>()

        assertFailsWith<CancellationException> {
            runBlocking {
                refreshChargers(env, dir, store, client) {
                    waits += it
                    down = waits.size == 1
                    if (waits.size == 3) throw CancellationException("enough")
                }
            }
        }

        assertEquals(listOf(true, true, true), listOf(waits[0] in 24.hours..25.hours, waits[1] in 1.hours..2.hours, waits[2] in 24.hours..25.hours))
        assertEquals(listOf("osm:node/1"), stored())
    }

    @Test
    fun `without countries there is no refresh`() {
        assertFailsWith<CancellationException> {
            runBlocking { refreshChargers(env - "YABRP_CHARGER_COUNTRIES", dir, store, client) { throw CancellationException("enough") } }
        }

        assertEquals(listOf(), asked)
    }

    @Test
    fun `a country that a trip has loaded is refreshed too, but not again at every start`() {
        import()
        asked.clear()
        var waits = 0

        assertFailsWith<CancellationException> {
            runBlocking {
                refreshChargers(env - "YABRP_CHARGER_COUNTRIES", dir, store, client) {
                    assertEquals(waits > 0, asked.isNotEmpty())
                    if (++waits == 2) throw CancellationException("enough")
                }
            }
        }
    }

    private fun publish(bytes: ByteArray) {
        file = bytes
        entry = entry(bytes)
    }

    private fun entry(bytes: ByteArray) = FileEntry(
        "chargers", "NO", "osm", osm.licence, osm.licenceUrl, osm.credit, "changed", "2026-12-26T00:00:00Z", 1, bytes.size, sha256(bytes),
    )

    private fun file(id: String) = writeCountryFile(
        "NO", osm, listOf(Charger(id, "Test", LatLon(60.5, 10.5), null, listOf(Connector(Plug.CCS2, 150.0, 2)), "osm", osm.credit, null)),
    )

    private fun import() = runBlocking { importCountry("NO", env, client, dir, store) }

    private fun stored() = runBlocking { store.near(listOf(LatLon(60.5, 10.5)), 1_000.0) }.map { it.id }
}
