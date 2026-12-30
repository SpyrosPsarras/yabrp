package yabrp.server.api

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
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
import yabrp.server.google.ExternalSources
import yabrp.server.google.externalSources
import yabrp.server.module
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.server.planner.Weather
import yabrp.server.planner.WeatherSource
import yabrp.shared.api.LiveRequest
import yabrp.shared.api.LiveSample
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.decodePolyline
import yabrp.shared.plan.PlanStatus
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Budgets for the mobile data of a phone (docs/measuring.md), on the made-up world of YABRP_SOURCES=fake. The sizes differ from those of
 * a real road, so they guard against a change for the worse, not the real number. Lower a budget when a change makes the bytes smaller.
 */
class WireBudgetTest {
    @TempDir
    lateinit var dir: Path

    private val fake = mapOf("YABRP_SOURCES" to "fake")
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private val now = Instant.parse("2026-12-26T12:00:00Z")

    private val weather = object : WeatherSource {
        override suspend fun weather(points: List<LatLon>, times: List<Instant>) = points.map { Weather(10.0, 3.0, 0.0, 0.0) }
    }

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val connectors = listOf(Connector(Plug.CCS2, 50.0, 2))
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
            .mapIndexed { i, place -> Charger("test:$i", "Charger $i", place, null, connectors, "test", "Test chargers", null) }
        ChargerStore(database).replace("NO", chargers)
        val world = externalSources(database, fake)
        application { module(database, fake, ExternalSources(world.routes, world.elevation, weather, world.places), clock = { now }) }
        test()
    }

    private suspend fun ApplicationTestBuilder.post(path: String, body: String) =
        client.post("/api/v1$path") { contentType(ContentType.Application.Json); setBody(body) }

    @Test
    fun `a plan and a minute of a live drive stay within their budgets`() = server {
        // About the standard drive: 75 km north from Oslo with one charge stop.
        val answer = post("/plans", """{"stops":[{"lat":59.9109,"lon":10.7524,"label":"Start"},{"lat":60.4,"lon":11.2251,"label":"Goal"}],"startBatteryPercent":30,"vehicleId":"vw-e-golf-2019"}""")
        val planBytes = answer.bodyAsBytes().size
        val plan = Json.decodeFromString<PlanResponse>(answer.bodyAsText())
        assertEquals(PlanStatus.OK, plan.plan.status, plan.plan.reason)

        // What the app sends every 30 s: the GPS of the last 30 s, one position every 5 s, as Gps.kt makes it.
        val line = decodePolyline(plan.plan.polyline)
        val samples = (0 until 6).map { i -> LiveSample(now.epochSecond + i * 5.0, speed = 87.3, lat = line[i].lat, lon = line[i].lon, source = "obd") }
        val ask = Json.encodeToString(LiveRequest(samples, 0))
        val reply = post("/plans/${plan.id}/live", ask)
        val replyBytes = reply.bodyAsBytes().size
        assertEquals(200, reply.status.value)

        println("wire budget: plan $planBytes bytes, live call ${ask.length} up and $replyBytes down")
        assertTrue(planBytes <= PLAN_BYTES, "a plan has $planBytes bytes, the budget is $PLAN_BYTES")
        assertTrue(ask.length <= LIVE_UP_BYTES, "a live call sends ${ask.length} bytes, the budget is $LIVE_UP_BYTES")
        assertTrue(replyBytes <= LIVE_DOWN_BYTES, "a live reply has $replyBytes bytes, the budget is $LIVE_DOWN_BYTES")
        // WireBudgetTest of the app holds it to LIVE_CALLS_PER_HOUR.
        val hour = LIVE_CALLS_PER_HOUR * (ask.length + replyBytes)
        assertTrue(hour <= LIVE_HOUR_BYTES, "an hour of live drive has $hour bytes, the budget is $LIVE_HOUR_BYTES")
    }

    private companion object {
        // Measured on 28 December 2026: 31,407, 486 and 1,134 bytes. Since the made-up roads have turns, the plan has 33,369.
        const val PLAN_BYTES = 35_000
        const val LIVE_UP_BYTES = 520
        const val LIVE_DOWN_BYTES = 1_200
        const val LIVE_CALLS_PER_HOUR = 120
        const val LIVE_HOUR_BYTES = 200_000
    }
}
