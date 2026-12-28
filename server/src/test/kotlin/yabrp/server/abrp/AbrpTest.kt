package yabrp.server.abrp

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.AccessCode
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.google.externalSources
import yabrp.server.module
import yabrp.shared.api.LatestSample
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** The requests are those of ABRP's documentation and of teslamate-abrp 5. */
class AbrpTest {
    @TempDir
    lateinit var dir: Path

    private val env = mapOf("YABRP_SOURCES" to "fake", "YABRP_TOKEN" to "made-up-token")
    private val now = Instant.parse("2026-12-28T08:00:00Z")
    private val t = now.epochSecond
    private val sending by lazy { AccessCode.toSend(dir) }

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val database = Database(dir.resolve("test.db")).also { it.migrate() }
        application { module(database, env, externalSources(database, env), clock = { now }, sending = sending) }
        test()
    }

    private suspend fun ApplicationTestBuilder.latest() = Json.decodeFromString<LatestSample>(client.get("/api/v1/telemetry/latest") { header("Authorization", "Bearer made-up-token") }.bodyAsText()).sample
    private suspend fun HttpResponse.isOk() { assertEquals(200, status.value); assertEquals("""{"status":"ok"}""", bodyAsText()) }

    @Test
    fun `a point in the address, in a form and as JSON`() = server {
        client.get("/abrp/1/tlm/send?api_key=any&token=made-up-token&tlm=${"""{"utc":$t,"soc":70.5,"power":12.3,"is_charging":0}""".encodeURLParameter()}").isOk()
        assertEquals(70.5, latest().soc)
        assertEquals(12.3, latest().power)

        client.submitForm("/abrp/1/tlm/send", parameters { append("token", "made-up-token"); append("tlm", """{"utc":${t + 1},"soc":69}""") }).isOk()
        assertEquals(69.0, latest().soc)

        client.post("/abrp/1/tlm/send") { contentType(ContentType.Application.Json); header("Authorization", "APIKEY any"); setBody("""{"token":"made-up-token","tlm":{"utc":${t + 2},"soc":68}}""") }.isOk()
        assertEquals(68.0, latest().soc)
    }

    @Test
    fun `teslamate-abrp mixes both ways and writes true and false`() = server {
        client.post("/abrp/1/tlm/send?token=made-up-token") {
            contentType(ContentType.Application.Json)
            setBody("""{"tlm":{"utc":$t,"soc":55,"power":-45,"speed":0,"lat":"","lon":"","is_charging":true,"is_dcfc":true,"is_parked":"1","battery_range":"","ideal_battery_range":"300","ext_temp":"4.5","tlm_type":"api","car_model":"3long"}}""")
        }.isOk()
        val got = latest()
        assertEquals(listOf(1, 1, 1), listOf(got.isCharging, got.isDcfc, got.isParked))
        assertEquals(4.5, got.extTemp)
        assertEquals("abrp", got.source)
        assertEquals(null, got.lat)
    }

    @Test
    fun `many points at once`() = server {
        val body = """{"data":[{"token":"made-up-token","tlm_list":[{"utc":${t - 10},"soc":61},{"utc":${t - 5},"soc":60},{"utc":${t - 7},"soc":60.5}]}]}"""
        client.post("/abrp/1/tlm/bulk") { contentType(ContentType.Application.Json); setBody(body) }.isOk()
        assertEquals(60.0, latest().soc)
        // One wrong token, and nothing of it is taken.
        val mixed = """{"data":[{"token":"made-up-token","tlm_list":[{"utc":$t,"soc":2}]},{"token":"other","tlm_list":[{"utc":$t,"soc":1}]}]}"""
        assertEquals(401, client.post("/abrp/1/tlm/bulk") { contentType(ContentType.Application.Json); setBody(mixed) }.status.value)
        assertEquals(60.0, latest().soc)
    }

    @Test
    fun `the token for tools can send and nothing else`() = server {
        val token = sending.current()
        client.get("/abrp/1/tlm/send?token=$token&tlm=${"""{"soc":44}""".encodeURLParameter()}").isOk()
        assertEquals(44.0, latest().soc)
        for (path in listOf("/status", "/telemetry/latest", "/links")) assertEquals(401, client.get("/api/v1$path") { header("Authorization", "Bearer $token") }.status.value)
        sending.replace()
        assertEquals(401, client.get("/abrp/1/tlm/send?token=$token&tlm=${"""{"soc":43}""".encodeURLParameter()}").status.value)
        assertEquals(44.0, latest().soc)
    }

    @Test
    fun `a wrong token is HTTP 401, and anything else that is wrong comes in ABRP's way`() = server {
        for (token in listOf("", "token=", "token=wrong")) {
            val reply = client.get("/abrp/1/tlm/send?$token&tlm=${"""{"soc":44}""".encodeURLParameter()}")
            assertEquals(401, reply.status.value)
            assertContains(reply.bodyAsText(), """"status":"error"""")
        }
        for (rest in listOf("", "&tlm=nonsense", "&tlm=${"[1]".encodeURLParameter()}")) {
            val reply = client.get("/abrp/1/tlm/send?token=made-up-token$rest")
            assertEquals(200, reply.status.value)
            assertContains(reply.bodyAsText(), """"status":"error","errors":["""")
        }
        repeat(12) { client.get("/abrp/1/tlm/send?token=guess$it&tlm=1") }
        assertEquals(429, client.get("/abrp/1/tlm/send?token=guess99&tlm=1").status.value)
        client.get("/abrp/1/tlm/send?token=made-up-token&tlm=${"""{"soc":44}""".encodeURLParameter()}").isOk()
    }
}
