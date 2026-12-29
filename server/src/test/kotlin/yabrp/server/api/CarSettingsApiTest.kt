package yabrp.server.api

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
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.ShownReply
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarSettings
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The user's own numbers for the car, through the server. */
class CarSettingsApiTest {
    @TempDir
    lateinit var dir: Path
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private val fake = mapOf("YABRP_SOURCES" to "fake")
    private val car = "/api/v1/vehicles/vw-e-golf-2019"

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
        ChargerStore(database).replace("NO", chargers.mapIndexed { i, place -> Charger("test:$i", "C$i", place, null, listOf(Connector(Plug.CCS2, 50.0, 2)), "test", "Test", null) })
        application { module(database, fake) }
        test()
    }

    private suspend fun ApplicationTestBuilder.send(path: String, body: String) = client.post(path) { contentType(ContentType.Application.Json); setBody(body) }
    private suspend fun ApplicationTestBuilder.save(settings: CarSettings) = client.put("$car/settings") { contentType(ContentType.Application.Json); setBody(Json.encodeToString(settings)) }
    private fun trip(more: String = "") = """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":60.6,"lon":10.9,"label":"North"}],"startBatteryPercent":90,"vehicleId":"vw-e-golf-2019"$more}"""

    @Test
    fun `the catalogue tells the numbers of the profile`() = server {
        val cars = Json.decodeFromString<List<VehicleSummary>>(client.get("/api/v1/vehicles/catalogue").bodyAsText())
        assertEquals(190.0, cars.first().facts!!.referenceWhPerKm)
        assertEquals(32.0, cars.first().facts!!.usableKwh)
    }

    @Test
    fun `a plan and its replan use the user's numbers, and without them nothing changes`() = server {
        val usual = Json.decodeFromString<PlanResponse>(send("/api/v1/plans", trip()).bodyAsText())
        assertEquals(190.0, usual.plan.referenceWhPerKm)
        val own = Json.decodeFromString<PlanResponse>(send("/api/v1/plans", trip(""","car":{"referenceWhPerKm":220,"usableKwh":28}""")).bodyAsText())
        assertEquals(220.0, own.plan.referenceWhPerKm)
        assertEquals(28_000.0, own.plan.profile!!.batteryWh)
        assertTrue(own.plan.profile!!.rollWh.sum() > usual.plan.profile!!.rollWh.sum())
        val start = own.plan.stops.first()
        val rest = Json.decodeFromString<PlanResponse>(send("/api/v1/plans/${own.id}/replan", """{"lat":${start.lat},"lon":${start.lon},"batteryPercent":80}""").bodyAsText())
        assertEquals(220.0, rest.plan.referenceWhPerKm)
        assertEquals(28_000.0, rest.plan.profile!!.batteryWh)
    }

    @Test
    fun `numbers outside the limits are refused with a reason`() = server {
        for (bad in listOf("""{"referenceWhPerKm":50}""", """{"usableKwh":60}""")) {
            val reply = send("/api/v1/plans", trip(""","car":$bad"""))
            assertEquals(400, reply.status.value)
            assertContains(Json.decodeFromString<ApiError>(reply.bodyAsText()).message, "must be")
        }
        assertEquals(400, save(CarSettings(automatic = false, referenceWhPerKm = 900.0)).status.value)
        assertEquals(400, save(CarSettings(changedMs = Long.MAX_VALUE)).status.value)
        assertEquals(404, client.get("/api/v1/vehicles/horse/settings").status.value)
    }

    @Test
    fun `the phone and the page share the settings, and the newest wins`() = server {
        assertEquals(CarSettings(), Json.decodeFromString(client.get("$car/settings").bodyAsText()))
        val phone = CarSettings(automatic = false, referenceWhPerKm = 205.0, changedMs = 2_000)
        assertEquals(phone, Json.decodeFromString(save(phone).bodyAsText()))
        assertEquals(phone, Json.decodeFromString(save(CarSettings(changedMs = 1_000)).bodyAsText()))
        assertEquals(phone, Json.decodeFromString(client.get("$car/settings").bodyAsText()))
    }

    @Test
    fun `what the car shows is answered in words`() = server {
        val reply = Json.decodeFromString<ShownReply>(send("$car/shown", """{"whPerKm":155}""").bodyAsText())
        assertFalse(reply.differs)
        assertContains(reply.text, "15.5 kWh/100 km")
        assertEquals(400, send("$car/shown", """{"whPerKm":15.5}""").status.value)
    }

    @Test
    fun `an app that does not know the learned charging keeps it, and a reset is one that says so`() = server {
        val learned = yabrp.shared.car.ChargeLearned(factor = 0.8, charges = 5)
        suspend fun put(body: String) = Json.decodeFromString<CarSettings>(client.put("$car/settings") { contentType(ContentType.Application.Json); setBody(body) }.bodyAsText())
        save(CarSettings(charge = learned, changedMs = 100))

        // Version 7 of the app.
        val old = put("""{"automatic":false,"referenceWhPerKm":210.0,"changedMs":200}""")
        assertEquals(CarSettings(automatic = false, referenceWhPerKm = 210.0, charge = learned, changedMs = 200), old)

        // The app of today: what it changes elsewhere keeps it, and its reset is on the wire.
        assertEquals(learned, Json.decodeFromString<CarSettings>(save(old.copy(usableKwh = 30.0, changedMs = 300)).bodyAsText()).charge)
        assertEquals(null, Json.decodeFromString<CarSettings>(save(old.forgetCharge(400)).bodyAsText()).charge)
        assertEquals(null, put("""{"automatic":true,"changedMs":500}""").charge)
    }
}
