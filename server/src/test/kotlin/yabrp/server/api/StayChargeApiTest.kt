package yabrp.server.api

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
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
import yabrp.server.plans.PlanTrace
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.PlanStatus
import yabrp.shared.plan.StopKind
import yabrp.shared.plan.VehiclePlug
import java.nio.file.Path
import java.time.Instant
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Charging during a long lunch, through the API, and a replan on the way that keeps the charger. Made-up places. */
class StayChargeApiTest {
    @TempDir
    lateinit var dir: Path

    private val fake = mapOf("YABRP_SOURCES" to "fake")
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private val now = Instant.parse("2026-12-26T12:00:00Z")
    private val lunch = LatLon(60.5, 10.9)

    // About 300 m east of the place. Only AC, so a charge stop beside the road would take most of an hour.
    private val charger = Charger("test:lunch", "Lunch parking", LatLon(60.5, 10.9054), null, listOf(Connector(Plug.TYPE2, 22.0, 4)), "test", "Test chargers", null)

    private val weather = object : WeatherSource {
        override suspend fun weather(points: List<LatLon>, times: List<Instant>) = points.map { Weather(10.0, 0.0, 0.0, 0.0) }
    }

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        ChargerStore(database).replace("NO", listOf(charger))
        val world = externalSources(database, fake)
        application { module(database, fake, ExternalSources(world.routes, world.elevation, weather, world.places), clock = { now }) }
        test()
    }

    private suspend inline fun <reified T> HttpResponse.read(): T = Json.decodeFromString(bodyAsText())

    private suspend fun ApplicationTestBuilder.post(path: String, body: String) =
        client.post("/api/v1$path") { contentType(ContentType.Application.Json); setBody(body) }

    private fun body(near: String = "") =
        """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Home"},{"lat":${lunch.lat},"lon":${lunch.lon},"label":"Lunch","stayMinutes":65$near},
            {"lat":61.1151,"lon":10.4663,"label":"Cabin"}],"startBatteryPercent":75,"vehicleId":"vw-e-golf-2019"}"""

    @Test
    fun `the plan charges during the lunch, says where and how far, and a replan keeps that charger`() = server {
        val made = post("/plans", body()).read<PlanResponse>()
        assertEquals(PlanStatus.OK, made.plan.status, made.plan.reason)
        val stop = made.plan.stops[1]
        assertEquals(listOf("Home", "Lunch", "Cabin"), made.plan.stops.map { it.name })
        assertEquals(StopKind.STOP, stop.kind)
        assertEquals(charger.id, stop.charger!!.id)
        val metres = distanceM(lunch, charger.position).roundToInt()
        assertEquals(metres, stop.walkM)
        assertEquals(65.0, stop.stayMinutes)
        assertTrue(stop.chargeMinutes > 10)
        assertEquals(listOf(metres), stop.chargersNear.map { it.metres })
        assertContains(post("/plans", body()).bodyAsText(), "\"walkM\":$metres")

        // No, said the user.
        val no = post("/plans", body(""","chargeNear":{}""")).read<PlanResponse>()
        assertEquals(null, no.plan.stops.firstOrNull { it.name == "Lunch" }?.walkM)

        // On the way, with less battery than planned: still the same charger, because the plan said so.
        val line = decodePolyline(made.plan.polyline)
        val here = line[line.size / 5]
        val rest = post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":60}""").read<PlanResponse>()
        assertEquals(PlanStatus.OK, rest.plan.status, rest.plan.reason)
        assertEquals(charger.id, rest.plan.stops.single { it.name == "Lunch" }.charger?.id)
        val asked = client.get("/api/v1/plans/${rest.id}/trace").read<PlanTrace>().request.stops
        assertEquals(ChargeNear(charger.id, VehiclePlug.TYPE2), asked.single { it.label == "Lunch" }.chargeNear)

        // At the charger, while it charges: the stop stays, and so does the charger.
        val charging = post("/plans/${made.id}/replan", """{"lat":${charger.position.lat},"lon":${charger.position.lon},"batteryPercent":30}""").read<PlanResponse>()
        assertEquals(PlanStatus.OK, charging.plan.status, charging.plan.reason)
        assertEquals(charger.id, charging.plan.stops.single { it.name == "Lunch" }.charger?.id)

        // Back to it after driving past. The app knows only where the charger is, and the walk to the lunch stays.
        val back = post(
            "/plans/${made.id}/replan",
            """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":60,"via":{"lat":${charger.position.lat},"lon":${charger.position.lon},"label":"Lunch","chargeNear":{"chargerId":"${charger.id}"}}}""",
        ).read<PlanResponse>()
        assertEquals(metres to 65.0, back.plan.stops.single { it.name == "Lunch" }.run { walkM to stayMinutes })

        // Who asked is in the trace. What nobody knows is not said, and so is an older app.
        suspend fun why(query: String) = post("/plans/${made.id}/replan$query", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":60}""").read<PlanResponse>().let { client.get("/api/v1/plans/${it.id}/trace").read<PlanTrace>().why }
        assertEquals(listOf(yabrp.shared.api.PlanWhy.NO_TURNS, null, null), listOf(why("?why=no_turns"), why("?why=x%0Ay"), why("")))

        // Another charger, said the driver. The lunch stays.
        val other = post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":60,"without":["${charger.id}"]}""").read<PlanResponse>()
        assertEquals(null, other.plan.stops.single { it.name == "Lunch" }.walkM)
    }
}
