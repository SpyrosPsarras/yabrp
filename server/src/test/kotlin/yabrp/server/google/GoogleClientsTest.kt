package yabrp.server.google

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.planner.LatLon
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteStep
import yabrp.server.planner.SourceException
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.encodePolyline
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** All replies are made up, in the format of Google's documentation. */
class GoogleClientsTest {
    @TempDir
    lateinit var dir: Path

    private val key = "made-up-key-for-this-test"
    private val now = Instant.parse("2026-07-10T12:00:00Z")
    private val oslo = LatLon(59.9111, 10.7528)
    private val trondheim = LatLon(63.4305, 10.3951)
    private val requests = mutableListOf<HttpRequestData>()

    // The line of the example in Google's polyline documentation.
    private val line = "_p~iF~ps|U_ulLnnqC_mqNvxq`@"
    private val linePoints = listOf(LatLon(38.5, -120.2), LatLon(40.7, -120.95), LatLon(43.252, -126.453))

    @Test
    fun `a polyline survives decoding and encoding`() {
        assertEquals(linePoints, decodePolyline(line))
        assertEquals(line, encodePolyline(linePoints))
    }

    @Test
    fun `a route has the legs and steps of the reply`() {
        val route = runBlocking { routes(routeReply()).route(listOf(oslo, trondheim)) }

        assertEquals(linePoints, route.points)
        val leg = route.legs.single()
        assertEquals(12_000.0, leg.distanceM)
        assertEquals(1_100.5, leg.durationS)
        assertEquals(1_000.0, leg.staticDurationS)
        assertEquals(
            listOf(RouteStep(10_000.0, 700.0, linePoints), RouteStep(2_000.0, 300.0, linePoints, ferry = true)),
            leg.steps,
        )
    }

    @Test
    fun `the field mask asks for the fields of the design and nothing that bills Enterprise`() {
        runBlocking { routes(routeReply()).route(listOf(oslo, trondheim), RouteOptions(avoidTolls = true)) }

        val mask = requests.single().headers["X-Goog-FieldMask"]!!.split(",")
        assertEquals(
            setOf(
                "routes.polyline.encodedPolyline",
                "routes.legs.distanceMeters",
                "routes.legs.duration",
                "routes.legs.staticDuration",
                "routes.legs.steps.distanceMeters",
                "routes.legs.steps.staticDuration",
                "routes.legs.steps.polyline.encodedPolyline",
                "routes.legs.steps.navigationInstruction.maneuver",
            ),
            mask.toSet(),
        )
        // Tolls, traffic on polylines and two-wheelers are the Enterprise triggers (F14).
        val body = body()
        assertNull(body["extraComputations"])
        assertEquals("DRIVE", body["travelMode"]!!.jsonPrimitive.content)
        assertEquals("TRAFFIC_AWARE", body["routingPreference"]!!.jsonPrimitive.content)
        assertEquals("""{"avoidTolls":true,"avoidHighways":false,"avoidFerries":false}""", body["routeModifiers"].toString())
    }

    @Test
    fun `a departure is sent only when it is in the future, because Google refuses the past`() {
        val source = routes(routeReply())
        runBlocking {
            source.route(listOf(oslo, trondheim), RouteOptions(departure = now.minusSeconds(5)))
            source.route(listOf(oslo, trondheim), RouteOptions(departure = now.plusSeconds(3600)))
        }

        assertNull(body(0)["departureTime"])
        assertEquals("2026-07-10T13:00:00Z", body(1)["departureTime"]!!.jsonPrimitive.content)
    }

    @Test
    fun `more than 25 stops go in several calls that join at a waypoint`() {
        val waypoints = List(30) { LatLon(60.0 + it / 10.0, 10.0) }
        val source = routes { request ->
            val stops = Json.parseToJsonElement(String(request.body.toByteArray())).jsonObject["intermediates"]!!.jsonArray.size
            respond(routeReply(legs = stops + 1))
        }

        val route = runBlocking { source.route(waypoints) }

        assertEquals(29, route.legs.size)
        assertEquals(listOf(25, 2), listOf(body(0), body(1)).map { it["intermediates"]!!.jsonArray.size })
        assertEquals(body(0)["destination"], body(1)["origin"])
        assertEquals(2, calls(Sku.ROUTES_PRO))
    }

    @Test
    fun `an empty reply means no route`() = assertCode("GOOGLE_NO_ROUTE", "{}")

    @Test
    fun `Routes errors get the codes of the design`() {
        assertCode("GOOGLE_KEY_REJECTED", routesError("INVALID_ARGUMENT", "API_KEY_INVALID"), 400)
        assertCode("GOOGLE_KEY_REJECTED", routesError("PERMISSION_DENIED", "API_KEY_IP_ADDRESS_BLOCKED"), 403)
        assertCode("GOOGLE_API_DISABLED", routesError("PERMISSION_DENIED", "SERVICE_DISABLED"), 403)
        assertCode("GOOGLE_API_DISABLED", routesError("PERMISSION_DENIED", "BILLING_DISABLED"), 403)
        assertCode("GOOGLE_GUARD_LIMIT", routesError("RESOURCE_EXHAUSTED", "RATE_LIMIT_EXCEEDED"), 429)
        assertCode("SOURCE_UNAVAILABLE", routesError("INTERNAL", null), 500)
        assertCode("SOURCE_UNAVAILABLE", "<html>Bad gateway</html>", 502)
    }

    @Test
    fun `Elevation and Geocoding errors get the codes of the design`() {
        fun check(code: String, status: String, text: String) {
            val reply = """{"status":"$status","error_message":"$text","results":[]}"""
            for (call in listOf<suspend () -> Any>({ elevation(reply).elevations(listOf(oslo)) }, { geocoding(reply).search("Oslo") })) {
                assertEquals(code, assertFailsWith<SourceException> { runBlocking { call() } }.code)
            }
        }
        check("GOOGLE_KEY_REJECTED", "REQUEST_DENIED", "The provided API key is invalid. ")
        check("GOOGLE_API_DISABLED", "REQUEST_DENIED", "This API is not activated on your API project.")
        check("GOOGLE_API_DISABLED", "REQUEST_DENIED", "You must enable Billing on the Google Cloud Project")
        check("GOOGLE_GUARD_LIMIT", "OVER_QUERY_LIMIT", "You have exceeded your daily request quota for this API.")
        check("SOURCE_UNAVAILABLE", "UNKNOWN_ERROR", "")
    }

    @Test
    fun `elevations come back in order, in calls of at most 512 points`() {
        val points = List(600) { LatLon(60.0 + it / 100.0, 10.0) }
        // The made-up height is the latitude, so the order shows.
        val source = elevation { request ->
            val asked = decodePolyline(request.url.parameters["locations"]!!.removePrefix("enc:"))
            respond(asked.joinToString(",", """{"status":"OK","results":[""", "]}") { """{"elevation":${it.lat}}""" })
        }

        val heights = runBlocking { source.elevations(points) }

        assertEquals(points.map { it.lat }, heights)
        assertEquals(2, requests.size)
        assertEquals(2, calls(Sku.ELEVATION))
    }

    @Test
    fun `a reply with too few elevations is an error`() {
        val source = elevation("""{"status":"OK","results":[{"elevation":1.0}]}""")

        val error = assertFailsWith<SourceException> { runBlocking { source.elevations(listOf(oslo, trondheim)) } }

        assertEquals("SOURCE_UNAVAILABLE", error.code)
    }

    @Test
    fun `search gives at most five places`() {
        val place = """{"formatted_address":"Oslo S, Norway","geometry":{"location":{"lat":59.9111,"lng":10.7528}},"place_id":"made-up"}"""
        val source = geocoding("""{"status":"OK","results":[${List(7) { place }.joinToString(",")}]}""")

        val places = runBlocking { source.search("Oslo S") }

        assertEquals(List(5) { Place("Oslo S, Norway", oslo, "made-up") }, places)
        assertEquals("Oslo S", requests.single().url.parameters["address"])
        assertEquals(1, calls(Sku.GEOCODING))
    }

    @Test
    fun `search without a match is empty`() {
        assertEquals(emptyList(), runBlocking { geocoding("""{"status":"ZERO_RESULTS","results":[]}""").search("nowhere") })
    }

    @Test
    fun `at the limit no call goes out`() {
        val source = elevation("""{"status":"OK","results":[{"elevation":1.0}]}""")
        database.storeUsage(Sku.ELEVATION, "2026-07-10", 145)
        runBlocking { source.elevations(listOf(oslo)) }

        val error = assertFailsWith<SourceException> { runBlocking { source.elevations(listOf(oslo)) } }

        assertEquals("GOOGLE_GUARD_LIMIT", error.code)
        assertEquals(1, requests.size)
    }

    @Test
    fun `without a key the error names the missing setting and nothing is called or counted`() {
        val source = GoogleRoutes(api(null) { respond(routeReply()) }, clock)

        val error = assertFailsWith<SourceException> { runBlocking { source.route(listOf(oslo, trondheim)) } }

        assertEquals("GOOGLE_KEY_REJECTED", error.code)
        assertContains(error.message!!, "YABRP_GOOGLE_SERVER_KEY")
        assertTrue(requests.isEmpty())
        assertEquals(0, calls(Sku.ROUTES_PRO))
    }

    @Test
    fun `the key is in no error and no log`() {
        val echo = """{"status":"REQUEST_DENIED","error_message":"Bad key $key","error":{"message":"Bad key $key"}}"""
        val answers = listOf<MockRequestHandleScope.(HttpRequestData) -> HttpResponseData>(
            { respond(echo, HttpStatusCode.Forbidden) },
            { respond("not json $key", HttpStatusCode.BadGateway) },
            { throw IOException("No answer from ${it.url}, headers ${it.headers}") },
        )
        val output = ByteArrayOutputStream()
        val (out, err) = System.out to System.err
        System.setOut(PrintStream(output, true))
        System.setErr(PrintStream(output, true))
        try {
            for (answer in answers) {
                val api = api(key) { answer(it) }
                val calls = listOf<suspend () -> Any>(
                    { GoogleRoutes(api, clock).route(listOf(oslo, trondheim)) },
                    { GoogleElevation(api).elevations(listOf(oslo)) },
                    { GoogleGeocoding(api).search("Oslo") },
                )
                for (call in calls) {
                    val error = assertFailsWith<SourceException> { runBlocking { call() } }
                    assertFalse(key in error.stackTraceToString())
                    org.slf4j.LoggerFactory.getLogger("test").error("call failed", error)
                }
            }
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
        // The key did go out, so the test looks at the right thing.
        assertEquals(setOf(key), requests.map { it.headers["X-Goog-Api-Key"] ?: it.url.parameters["key"] }.toSet())
        assertContains(output.toString(), "call failed")
        assertFalse(key in output.toString())
    }

    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }

    private fun api(key: String?, answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
        GoogleApi(key, HttpClient(MockEngine { requests += it; answer(it) }), GoogleUsage(database, clock))

    private fun routes(answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) = GoogleRoutes(api(key, answer), clock)
    private fun routes(reply: String, status: Int = 200) = routes { respond(reply, HttpStatusCode.fromValue(status)) }
    private fun elevation(answer: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) = GoogleElevation(api(key, answer))
    private fun elevation(reply: String) = elevation { respond(reply) }
    private fun geocoding(reply: String) = GoogleGeocoding(api(key) { respond(reply) })

    private fun body(index: Int = 0): JsonObject =
        Json.parseToJsonElement(runBlocking { String(requests[index].body.toByteArray()) }).jsonObject

    private fun assertCode(code: String, reply: String, status: Int = 200) {
        val error = assertFailsWith<SourceException> { runBlocking { routes(reply, status).route(listOf(oslo, trondheim)) } }
        assertEquals(code, error.code, reply)
    }

    private fun routesError(status: String, reason: String?): String {
        val details = reason?.let { """,{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"$it"}""" }.orEmpty()
        return """{"error":{"message":"Made up","status":"$status","details":[{"@type":"type.googleapis.com/google.rpc.Help"}$details]}}"""
    }

    /** The last step of each leg has no distance, because Google leaves out zeros. */
    private fun routeReply(legs: Int = 1): String {
        val shape = """"polyline":{"encodedPolyline":"$line"}"""
        val leg = """{"distanceMeters":12000,"duration":"1100.5s","staticDuration":"1000s","steps":[
            {"distanceMeters":10000,"staticDuration":"700s",$shape,"navigationInstruction":{"maneuver":"DEPART"}},
            {"distanceMeters":2000,"staticDuration":"300s",$shape,"navigationInstruction":{"maneuver":"FERRY"}},
            {"staticDuration":"0s",$shape}]}"""
        return """{"routes":[{$shape,"legs":[${List(legs) { leg }.joinToString(",")}]}]}"""
    }

    private fun calls(sku: Sku) = database.transaction { db ->
        db.prepareStatement("SELECT coalesce(sum(calls), 0) FROM google_usage WHERE sku = ?").use {
            it.setString(1, sku.name)
            it.executeQuery().use { row -> row.next(); row.getInt(1) }
        }
    }
}
