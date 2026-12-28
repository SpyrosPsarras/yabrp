package yabrp.server.api

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.chargers.ChargerStore
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.google.externalSources
import yabrp.server.module
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.shared.api.PlanResponse
import java.nio.file.Path
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What makes the answers small: gzip, and tags for what seldom changes. */
class WireTest {
    @TempDir
    lateinit var dir: Path

    private val fake = mapOf("YABRP_SOURCES" to "fake")

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val database = Database(dir.resolve("test.db")).also { it.migrate() }
        val connectors = listOf(Connector(Plug.CCS2, 50.0, 2))
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
            .mapIndexed { i, place -> Charger("test:$i", "Hamar $i", place, null, connectors, "test", "Test chargers", null) }
        ChargerStore(database).replace("NO", chargers)
        application { module(database, fake, externalSources(database, fake)) }
        test()
    }

    private suspend fun HttpResponse.unzipped() = GZIPInputStream(bodyAsBytes().inputStream()).readBytes().decodeToString()

    private suspend fun ApplicationTestBuilder.plan(): PlanResponse = client.post("/api/v1/plans") {
        contentType(ContentType.Application.Json)
        header(HttpHeaders.AcceptEncoding, "gzip")
        setBody("""{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],"startBatteryPercent":90,"vehicleId":"vw-e-golf-2019"}""")
    }.let { reply ->
        assertEquals("gzip", reply.headers[HttpHeaders.ContentEncoding])
        Json.decodeFromString(reply.unzipped())
    }

    @Test
    fun `a plan comes in gzip, a small answer and one with a secret never`() = server {
        plan()
        val status = client.get("/api/v1/status") { header(HttpHeaders.AcceptEncoding, "gzip") }
        assertNull(status.headers[HttpHeaders.ContentEncoding])
        assertContains(status.bodyAsText(), "\"version\"")
        val links = client.get("/api/v1/links") { header(HttpHeaders.AcceptEncoding, "gzip") }
        assertNull(links.headers[HttpHeaders.ContentEncoding])
        // Without the wish of the caller, as an old app or a tool asks.
        assertNull(client.post("/api/v1/plans") { contentType(ContentType.Application.Json); setBody("""{"stops":[{"lat":59.9111,"lon":10.7528},{"lat":61.1151,"lon":10.4663}],"startBatteryPercent":90,"vehicleId":"vw-e-golf-2019"}""") }.headers[HttpHeaders.ContentEncoding])
    }

    @Test
    fun `the cars and networks have a tag, and the same tag gets no body`() = server {
        for (path in listOf("/api/v1/vehicles/catalogue", "/api/v1/networks", "/api/v1/vehicles/vw-e-golf-2019")) {
            val first = client.get(path)
            val tag = assertNotNull(first.headers[HttpHeaders.ETag], path)
            assertTrue(tag.startsWith("W/\""), tag)
            val again = client.get(path) { header(HttpHeaders.IfNoneMatch, tag) }
            assertEquals(304, again.status.value, path)
            assertEquals("", again.bodyAsText())
            assertEquals(200, client.get(path) { header(HttpHeaders.IfNoneMatch, "W/\"other\"") }.status.value)
        }
    }

    @Test
    fun `the page names its files by their hash, so a browser keeps them and asks only for the page`() = server {
        for (path in listOf("/", "/shared.html")) {
            val page = client.get(path)
            assertEquals("no-cache", page.headers[HttpHeaders.CacheControl])
            val files = Regex("""(?:href|src)="((?:app|shared)\.js\?v=[\w-]+|style\.css\?v=[\w-]+)"""").findAll(page.bodyAsText()).map { it.groupValues[1] }.toList()
            assertEquals(2, files.size, page.bodyAsText().take(800))
            for (file in files) assertEquals("max-age=31536000, immutable", client.get("/$file").headers[HttpHeaders.CacheControl], file)
            assertEquals(304, client.get(path) { header(HttpHeaders.IfNoneMatch, page.headers[HttpHeaders.ETag]!!) }.status.value)
        }
        assertEquals("no-cache", client.get("/app.js").headers[HttpHeaders.CacheControl])
        assertEquals("gzip", client.get("/app.js") { header(HttpHeaders.AcceptEncoding, "gzip") }.headers[HttpHeaders.ContentEncoding])
    }
}
