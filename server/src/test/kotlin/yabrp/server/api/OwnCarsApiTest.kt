package yabrp.server.api

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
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
import yabrp.shared.api.ApiError
import yabrp.shared.api.CarNumbers
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.VehicleDetails
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarSettings
import yabrp.shared.plan.ValueOrigin
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Cars that the user makes, through the server. */
class OwnCarsApiTest {
    @TempDir
    lateinit var dir: Path
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
        ChargerStore(database).replace("NO", chargers.mapIndexed { i, place -> Charger("test:$i", "C$i", place, null, listOf(Connector(Plug.CCS2, 50.0, 2)), "test", "Test", null) })
        application { module(database, mapOf("YABRP_SOURCES" to "fake")) }
        test()
    }

    private suspend fun ApplicationTestBuilder.send(path: String, body: String, put: Boolean = false) =
        if (put) client.put(path) { contentType(ContentType.Application.Json); setBody(body) } else client.post(path) { contentType(ContentType.Application.Json); setBody(body) }
    private suspend fun ApplicationTestBuilder.cars() = Json.decodeFromString<List<VehicleSummary>>(client.get("/api/v1/vehicles/catalogue").bodyAsText())
    private fun trip(car: String) = """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":60.6,"lon":10.9,"label":"North"}],"startBatteryPercent":90,"vehicleId":"$car"}"""

    @Test
    fun `an own car from the catalogue plans, changes, and goes, and its old plan still replans`() = server {
        val golf = cars().first()
        val numbers = golf.numbers!!.copy(name = "Our Golf", referenceWhPerKm = 210.0, from = golf.id)
        val made = Json.decodeFromString<VehicleSummary>(send("/api/v1/vehicles", Json.encodeToString(numbers)).bodyAsText())
        assertTrue(made.own)
        assertEquals(listOf(made), cars().filter { it.own })
        assertEquals(cars().first(), made)

        val details = Json.decodeFromString<VehicleDetails>(client.get("/api/v1/vehicles/${made.id}").bodyAsText()).values.associateBy { it.name }
        assertEquals(ValueOrigin.OWN, details.getValue("Consumption at 110 km/h").origin)
        assertEquals(ValueOrigin.SPECIFICATION, details.getValue("Weight").origin)

        val plan = Json.decodeFromString<PlanResponse>(send("/api/v1/plans", trip(made.id)).bodyAsText())
        assertEquals(210.0, plan.plan.referenceWhPerKm)
        assertEquals(200, send("/api/v1/chargers", """{"vehicleId":"${made.id}","line":"_p~iF~ps|U_ulLnnqC"}""").status.value)

        val changed = Json.decodeFromString<VehicleSummary>(send("/api/v1/vehicles/${made.id}", Json.encodeToString(numbers.copy(referenceWhPerKm = 230.0)), put = true).bodyAsText())
        assertEquals(230.0, changed.facts!!.referenceWhPerKm)
        assertEquals(230.0, Json.decodeFromString<PlanResponse>(send("/api/v1/plans", trip(made.id)).bodyAsText()).plan.referenceWhPerKm)

        assertEquals(204, client.delete("/api/v1/vehicles/${made.id}").status.value)
        assertTrue(cars().none { it.own })
        assertEquals(400, send("/api/v1/plans", trip(made.id)).status.value)
        assertEquals(200, client.get("/api/v1/plans/${plan.id}").status.value)
        val start = plan.plan.stops.first()
        val again = send("/api/v1/plans/${plan.id}/replan", """{"lat":${start.lat},"lon":${start.lon},"batteryPercent":80}""")
        assertEquals(200, again.status.value)
        assertEquals(210.0, Json.decodeFromString<PlanResponse>(again.bodyAsText()).plan.referenceWhPerKm)
    }

    @Test
    fun `an own car learns how fast it charges`() = server {
        val made = Json.decodeFromString<VehicleSummary>(send("/api/v1/vehicles", Json.encodeToString(cars().first().numbers!!.copy(name = "Our Golf"))).bodyAsText())
        assertEquals(200, send("/api/v1/plans", trip(made.id)).status.value)
        val t = java.time.Instant.now().epochSecond - 600
        val charge = (0..12).joinToString { """{"utc":${t + it * 30},"soc":${20 + it * 0.5},"power":-19,"is_charging":1,"is_dcfc":1}""" }
        send("/api/v1/telemetry", "[$charge]")
        send("/api/v1/telemetry", """[{"utc":${t + 420},"soc":26,"is_charging":0}]""")
        assertEquals(0.95, Json.decodeFromString<CarSettings>(client.get("/api/v1/vehicles/${made.id}/settings").bodyAsText()).charge!!.factor, 1e-9)
    }

    @Test
    fun `an empty car needs its numbers, and wrong ones have a reason`() = server {
        val empty = CarNumbers("My van", 70.0, 75.0, 280.0, 2400.0, 11.0, 120.0, setOf(yabrp.shared.plan.VehiclePlug.CCS2))
        assertEquals(200, send("/api/v1/vehicles", Json.encodeToString(empty)).status.value)
        val wrong = send("/api/v1/vehicles", Json.encodeToString(empty.copy(name = "Van 2", usableKwh = 900.0)))
        assertEquals(400, wrong.status.value)
        assertContains(Json.decodeFromString<ApiError>(wrong.bodyAsText()).message, "usable battery")
        assertEquals(400, send("/api/v1/vehicles", """{"name":"No numbers"}""").status.value)
        assertEquals(404, send("/api/v1/vehicles/vw-e-golf-2019", Json.encodeToString(empty), put = true).status.value)
        assertEquals(404, client.delete("/api/v1/vehicles/vw-e-golf-2019").status.value)
    }
}
