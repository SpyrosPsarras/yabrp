package yabrp.server.share

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.chargers.ChargerStore
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.devsources.FakeRoutes
import yabrp.server.google.externalSources
import yabrp.server.module
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ShareLink
import yabrp.shared.api.SharedPlan
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** On the made-up world of YABRP_SOURCES=fake. */
class SharedPlansTest {
    @TempDir
    lateinit var dir: Path

    private val env = mapOf("YABRP_SOURCES" to "fake", "YABRP_TOKEN" to "made-up-token")
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private var now = Instant.parse("2026-12-28T08:00:00Z")
    private val home = LatLon(59.9111, 10.7528)

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val halfWay = runBlocking { FakeRoutes.route(listOf(home, LatLon(61.1151, 10.4663))) }.points.let { it[it.size / 2] }
        ChargerStore(database).replace("NO", listOf(Charger("test:1", "Half way", halfWay, null, listOf(Connector(Plug.CCS2, 50.0, 2)), "test", "Test chargers", null)))
        application { module(database, env, externalSources(database, env), clock = { now }) }
        test()
    }

    private suspend inline fun <reified T> HttpResponse.read(): T = Json.decodeFromString(bodyAsText())
    private suspend fun ApplicationTestBuilder.send(path: String, body: String, code: String = "made-up-token") =
        client.post("/api/v1$path") { contentType(ContentType.Application.Json); header("Authorization", "Bearer $code"); setBody(body) }

    private suspend fun ApplicationTestBuilder.plan(start: LatLon = home, more: String = "") = send(
        "/plans",
        """{"stops":[{"lat":${start.lat},"lon":${start.lon},"label":"Kari's house, Street 5"},$more{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],"startBatteryPercent":65,"vehicleId":"vw-e-golf-2019","departure":"2026-12-28T09:00:00Z"}""",
    ).read<PlanResponse>()

    private suspend fun ApplicationTestBuilder.link(plan: PlanResponse, more: String = "") = send("/plans/${plan.id}/links", """{"days":3$more}""").read<ShareLink>()
    private suspend fun ApplicationTestBuilder.open(link: ShareLink) = client.get("/shared/plan") { header("Authorization", "Bearer ${link.path!!.substringAfter('#')}") }

    @Test
    fun `somebody with the link sees the plan and nothing else`() = server {
        val plan = plan()
        val link = link(plan)
        assertTrue(link.path!!.startsWith("/shared.html#"))
        assertEquals(now.plus(Duration.ofDays(3)).toEpochMilli(), link.expiresMs)

        val shared = open(link).read<SharedPlan>()
        assertEquals(plan.plan.stops.size, shared.stops.size)
        assertEquals("Lillehammer", shared.stops.last().name)
        assertEquals(plan.plan.stops.last().arrivalPercent!!, shared.stops.last().arrivalPercent!!, 0.51)
        assertNotNull(shared.stops[1].charger)
        val arrives = Instant.parse("2026-12-28T09:00:00Z").toEpochMilli() + plan.plan.totals!!.totalMinutes * 60_000
        assertEquals(arrives, shared.stops.last().arriveMs!!.toDouble(), 90_000.0)
        assertEquals(plan.plan.sources, shared.sources)

        val secret = link.path!!.substringAfter('#')
        for (path in listOf("/status", "/plans/${plan.id}", "/plans/${plan.id}/trace", "/links", "/telemetry/latest")) assertEquals(401, client.get("/api/v1$path") { header("Authorization", "Bearer $secret") }.status.value, path)
        assertEquals(401, send("/plans/${plan.id}/links", "{}", secret).status.value)
        assertEquals(200, client.get("/shared.html").status.value)
        assertEquals("no-store", open(link).headers["Cache-Control"])
    }

    @Test
    fun `the link does not give the start away, not even with numbers`() = server {
        val plan = plan()
        val reply = open(link(plan)).bodyAsText()
        for (secret in listOf("Kari", "Street", "59.911", "10.752", plan.id)) assertFalse(secret in reply, "$secret in $reply")
        val shared = Json.decodeFromString<SharedPlan>(reply)
        val start = shared.stops.first()
        assertFalse(shared.exactStart)
        assertNull(start.departurePercent)
        assertNull(start.leaveMs)
        val line = shared.lines.flatMap(::decodePolyline)
        assertTrue(line.all { distanceM(it, home) > 200 })
        // The first leg counts only the road that everybody sees, or its length would lead back to the door.
        val visible = shared.lines.map(::decodePolyline).sumOf { it.zipWithNext(::distanceM).sum() }
        assertEquals(visible, shared.stops.sumOf { it.distanceM }, visible * 0.02)
        assertTrue(shared.stops.sumOf { it.distanceM } < plan.plan.totals!!.distanceM - 500)
    }

    @Test
    fun `two homes in the same square look the same, in every direction`() = server {
        // Both are in one square of the map, some km apart.
        val other = LatLon(59.935, 10.71)
        val (one, two) = listOf(home, other).map { open(link(plan(it))).read<SharedPlan>() }
        assertEquals(one.stops.first().let { it.lat to it.lon }, two.stops.first().let { it.lat to it.lon })
        assertTrue(distanceM(home, other) > 2_000)
        assertNotEquals(home.lat, one.stops.first().lat, 1e-4)
    }

    @Test
    fun `a trip that ends at home hides the end too`() = server {
        val back = send(
            "/plans",
            """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Kari's house"},{"lat":60.3,"lon":10.7,"label":"Lake"},{"lat":59.9112,"lon":10.7529,"label":"Kari again"}],"startBatteryPercent":95,"vehicleId":"vw-e-golf-2019"}""",
        ).read<PlanResponse>()
        val reply = open(link(back)).bodyAsText()
        assertFalse("Kari" in reply || "59.911" in reply, reply)
        val shared = Json.decodeFromString<SharedPlan>(reply)
        assertTrue(shared.lines.flatMap(::decodePolyline).all { distanceM(it, home) > 200 })
    }

    @Test
    fun `the owner can show the exact start`() = server {
        val plan = plan()
        val shared = open(link(plan, ""","exactStart":true""")).read<SharedPlan>()
        assertTrue(shared.exactStart)
        assertEquals("Kari's house, Street 5", shared.stops.first().name)
        assertEquals(59.9111, shared.stops.first().lat)
        assertEquals(plan.plan.polyline, shared.lines.single())
        assertEquals(Instant.parse("2026-12-28T09:00:00Z").toEpochMilli(), shared.stops.first().leaveMs)
    }

    @Test
    fun `a link ends on its date, and at once when the owner takes it back`() = server {
        val plan = plan()
        val (first, second) = List(2) { link(plan) }
        assertNotEquals(first.path, second.path)
        val listed = client.get("/api/v1/links") { header("Authorization", "Bearer made-up-token") }.read<List<ShareLink>>()
        assertEquals(setOf(first.id, second.id), listed.map { it.id }.toSet())
        assertTrue(listed.all { it.path == null && it.name.endsWith("Lillehammer") }, "$listed")

        assertEquals(204, client.delete("/api/v1/links/${first.id}") { header("Authorization", "Bearer made-up-token") }.status.value)
        assertEquals(410, open(first).status.value)
        assertEquals(200, open(second).status.value)
        now = now.plus(Duration.ofDays(3)).plusSeconds(1)
        assertEquals(410, open(second).status.value)
        assertEquals(emptyList(), client.get("/api/v1/links") { header("Authorization", "Bearer made-up-token") }.read<List<ShareLink>>())
        assertEquals(410, client.get("/shared/plan").status.value)
    }

    @Test
    fun `the database does not hold the secret of a link`() = server {
        val secret = link(plan()).path!!.substringAfter('#')
        database.copyTo(dir.resolve("copy.db"))
        assertFalse(secret in dir.resolve("copy.db").toFile().readText(Charsets.ISO_8859_1))
    }

    @Test
    fun `wrong wishes are refused`() = server {
        val plan = plan()
        for (body in listOf("""{"days":0}""", """{"days":91}""", """{"what":1}""")) assertEquals(400, send("/plans/${plan.id}/links", body).status.value, body)
        assertEquals(404, send("/plans/none/links", "{}").status.value)
    }
}
