package yabrp.server.google

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.LatLon
import yabrp.server.planner.SourceException
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExternalSourcesTest {
    @TempDir
    lateinit var dir: Path

    private val requests = CopyOnWriteArrayList<HttpRequestData>()
    private val trip = listOf(LatLon(59.9111, 10.7528), LatLon(63.4305, 10.3951))

    private val free = listOf("routing.openstreetmap.de", "s3.amazonaws.com", "api.open-meteo.com", "photon.komoot.io")

    @Test
    fun `without a key the free services are the normal sources`() {
        for (env in listOf(emptyMap(), mapOf("YABRP_GOOGLE_SERVER_KEY" to " ", "YABRP_SOURCES" to ""))) {
            requests.clear()
            callAll(sources(env))
            assertEquals(free, requests.map { it.url.host }.distinct())
            for (request in requests) assertContains(request.headers[HttpHeaders.UserAgent]!!, "yabrp")
        }
        assertFalse("testing" in logOf(emptyMap()))
    }

    @Test
    fun `an own road server and an own place search replace the public ones`() {
        val sources = sources(mapOf("YABRP_OSRM_URL" to "http://roads:5000/", "YABRP_PHOTON_URL" to "http://places:2322"))

        callAll(sources)

        assertEquals(listOf("http://roads:5000/route/v1/driving/", "http://places:2322/api?"), requests.map { it.url.toString() }.filter { "://roads" in it || "://places" in it }.map { Regex(".*(driving/|api[?])").find(it)!!.value })
        assertFalse(requests.any { it.url.host in listOf("routing.openstreetmap.de", "photon.komoot.io") })
        assertFalse("FOSSGIS" in sources.routes.credit!!)
        assertContains(sources.routes.credit!!, "OpenStreetMap")
    }

    @Test
    fun `with a key the default is Google`() {
        val sources = sources(mapOf("YABRP_GOOGLE_SERVER_KEY" to "made-up-key"))

        assertFailsWith<SourceException> { runBlocking { sources.routes.route(trip) } }

        assertEquals("routes.googleapis.com", requests.single().url.host)
    }

    @Test
    fun `dev uses only the public test servers, even with a key, and names the application to them`() {
        val sources = sources(mapOf("YABRP_SOURCES" to "dev", "YABRP_GOOGLE_SERVER_KEY" to "made-up-key"))

        callAll(sources)

        // Each height tile is asked for twice when it fails.
        assertEquals(free, requests.map { it.url.host }.distinct())
        for (request in requests) assertContains(request.headers[HttpHeaders.UserAgent]!!, "yabrp")
    }

    @Test
    fun `every real source has a credit`() {
        for (env in listOf(mapOf("YABRP_SOURCES" to "dev"), mapOf("YABRP_GOOGLE_SERVER_KEY" to "made-up-key"))) {
            val sources = sources(env)
            assertContains(sources.weather.credit!!, "Open-Meteo")
            assertContains(sources.routes.credit!!, if ("YABRP_SOURCES" in env) "OpenStreetMap" else "Google")
            assertContains(sources.elevation.credit!!, if ("YABRP_SOURCES" in env) "Terrain Tiles" else "Google")
        }
    }

    @Test
    fun `fake never touches the network`() {
        callAll(sources(mapOf("YABRP_SOURCES" to "fake")))

        assertTrue(requests.isEmpty())
    }

    @Test
    fun `an unknown name stops the start instead of guessing`() {
        val error = assertFailsWith<IllegalStateException> { sources(mapOf("YABRP_SOURCES" to "Dev ")) }

        assertContains(error.message!!, "YABRP_SOURCES")
    }

    @Test
    fun `dev and fake each log one line that they are for testing, and Google logs none`() {
        assertEquals(1, logOf(mapOf("YABRP_SOURCES" to "dev")).lines().count { "testing only" in it })
        assertEquals(1, logOf(mapOf("YABRP_SOURCES" to "fake")).lines().count { "testing only" in it })
        assertEquals("", logOf(mapOf("YABRP_GOOGLE_SERVER_KEY" to "made-up-key")))
    }

    private fun logOf(env: Map<String, String>): String {
        val output = ByteArrayOutputStream()
        val out = System.out
        System.setOut(PrintStream(output, true))
        try {
            sources(env)
        } finally {
            System.setOut(out)
        }
        return output.toString()
    }

    /** The replies are useless, so each call may fail. Only where it goes matters. */
    private fun callAll(sources: ExternalSources) = runBlocking {
        runCatching { sources.routes.route(trip) }
        runCatching { sources.elevation.elevations(trip) }
        runCatching { sources.weather.weather(trip, trip.map { Instant.EPOCH }) }
        runCatching { sources.places.search("Oslo") }
    }

    private fun sources(env: Map<String, String>): ExternalSources {
        val database = Database(dir.resolve("test.db")).also { it.migrate() }
        return externalSources(database, env, MockEngine { requests += it; respond("{}") })
    }
}
