package yabrp.server.api

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.chargers.ChargerStore
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.module
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.server.plans.PlanTrace
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.decodePolyline
import yabrp.shared.plan.PlanStatus
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.toJavaInstant

/** Arrive by through the server: the start of the plan is its time to leave, and the drive keeps the time as a wish. */
class ArriveByApiTest {
    @TempDir
    lateinit var dir: Path

    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private val now = Instant.parse("2026-12-26T08:00:00Z")
    private val by = Instant.parse("2026-12-26T15:00:00Z")

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
        ChargerStore(database).replace("NO", chargers.mapIndexed { i, place -> Charger("test:$i", "C$i", place, null, listOf(Connector(Plug.CCS2, 50.0, 2)), "test", "Test", null) })
        application { module(database, mapOf("YABRP_SOURCES" to "fake"), clock = { now }) }
        test()
    }

    private suspend fun ApplicationTestBuilder.post(path: String, body: String) = client.post("/api/v1$path") { contentType(ContentType.Application.Json); setBody(body) }

    @Test
    fun `the plan says when to leave, its trace starts then, and a replan keeps the wish`() = server {
        val made = Json.decodeFromString<PlanResponse>(
            post("/plans", """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],"startBatteryPercent":90,"vehicleId":"vw-e-golf-2019","arriveBy":"$by"}""").bodyAsText(),
        )
        val plan = made.plan
        assertEquals(PlanStatus.OK, plan.status, plan.reason)
        val leave = plan.leaveAt!!.toJavaInstant()
        val arrival = leave.plusMillis((plan.totals!!.totalMinutes * 60_000).toLong())
        assertTrue(arrival <= by && arrival > by.minusSeconds(300), "leave $leave, arrive $arrival")
        val trace = Json { ignoreUnknownKeys = true }.decodeFromString<PlanTrace>(client.get("/api/v1/plans/${made.id}/trace").bodyAsText())
        assertEquals(plan.leaveAt, trace.request.departure)

        val here = decodePolyline(plan.polyline).first()
        val replan = Json.decodeFromString<PlanResponse>(post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":90}""").bodyAsText()).plan
        assertEquals(PlanStatus.OK, replan.status, replan.reason)
        assertEquals(plan.arriveBy, replan.arriveBy)
        assertNull(replan.leaveAt)
    }

    @Test
    fun `a time far in the past or the future is a wrong request, not an error of the server`() = server {
        val trip = """"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],"startBatteryPercent":90,"vehicleId":"vw-e-golf-2019""""
        for (field in listOf("arriveBy", "departure")) for (time in listOf("+1000000000-12-31T23:59:59Z", "-1000000000-01-01T00:00:00Z", "1969-12-31T23:59:59Z")) {
            val reply = post("/plans", """{$trip,"$field":"$time"}""")
            assertEquals(400, reply.status.value, "$field $time: ${reply.bodyAsText()}")
        }
        assertEquals(200, post("/plans", """{$trip,"arriveBy":"9999-12-31T00:00:00Z"}""").status.value)
    }
}
