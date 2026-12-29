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
import yabrp.shared.api.DriveDetails
import yabrp.shared.api.LiveReply
import yabrp.shared.api.PlanResponse
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.time.Instant
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What makes the answers small: gzip both ways, tags for what seldom changes, and samples that may wait. */
class WireTest {
    @TempDir
    lateinit var dir: Path

    private val fake = mapOf("YABRP_SOURCES" to "fake")
    private var now = Instant.parse("2026-12-28T08:00:00Z")

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val database = Database(dir.resolve("test.db")).also { it.migrate() }
        val connectors = listOf(Connector(Plug.CCS2, 50.0, 2))
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
            .mapIndexed { i, place -> Charger("test:$i", "Hamar $i", place, null, connectors, "test", "Test chargers", null) }
        ChargerStore(database).replace("NO", chargers)
        application { module(database, fake, externalSources(database, fake), clock = { now }) }
        test()
    }

    private fun gzip(text: String) = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()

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

    @Test
    fun `half an hour of samples in gzip, without the status, still gives a point of the drive every 500 m`() = server {
        val made = plan()
        val line = yabrp.shared.geo.decodePolyline(made.plan.polyline)
        val start = now.epochSecond
        now = now.plusSeconds(1_800)
        // A point of the line about every 250 m, one every 5 seconds.
        val samples = (0 until 360).joinToString { i -> """{"utc":${start + i * 5},"lat":${line[i].lat},"lon":${line[i].lon},"soc":${90 - i * 0.02}}""" }
        val body = """{"samples":[$samples],"profileVersion":0,"status":false}"""
        val reply = client.post("/api/v1/plans/${made.id}/live") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.ContentEncoding, "gzip")
            setBody(gzip(body))
        }.let { Json.decodeFromString<LiveReply>(it.bodyAsText()) }
        assertNull(reply.status)
        assertEquals(0, reply.droppedSamples)
        // The forecast of the plan is 30 minutes old now, so it came new, and the next is due in 30 minutes.
        assertEquals(1, reply.profileVersion)
        assertEquals(1_800, reply.nextS)
        val points = client.get("/api/v1/drives/${made.id}").let { Json.decodeFromString<DriveDetails>(it.bodyAsText()) }.points
        assertTrue(points.size > 100, "${points.size}")
        assertTrue(points.zipWithNext().all { (a, b) -> b.metres - a.metres >= 499 || b.utc - a.utc >= 600 || kotlin.math.abs(b.percent - a.percent) >= 1 })

        // An old app asks with the status.
        now = now.plusSeconds(5)
        val old = client.post("/api/v1/plans/${made.id}/live") { contentType(ContentType.Application.Json); setBody("""{"samples":[{"utc":${now.epochSecond},"soc":82}]}""") }
        assertNotNull(Json.decodeFromString<LiveReply>(old.bodyAsText()).status)
    }

    @Test
    fun `a body that is not gzip, or that grows too much, is refused`() = server {
        val made = plan()
        val broken = client.post("/api/v1/plans/${made.id}/live") { contentType(ContentType.Application.Json); header(HttpHeaders.ContentEncoding, "gzip"); setBody("""{"samples":[]}""") }
        assertEquals(400, broken.status.value)
        val bomb = client.post("/api/v1/plans/${made.id}/live") { contentType(ContentType.Application.Json); header(HttpHeaders.ContentEncoding, "gzip"); setBody(gzip(" ".repeat(2_000_000))) }
        assertEquals(413, bomb.status.value)
    }
}
