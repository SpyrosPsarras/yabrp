package yabrp.server.devsources

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.junit.jupiter.api.io.TempDir
import yabrp.server.google.Place
import yabrp.server.google.encodePolyline
import yabrp.server.planner.LatLon
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteStep
import yabrp.server.planner.SourceException
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** All replies are made up, in the format of the services' documentation. */
class DevSourcesTest {
    @TempDir
    lateinit var dir: Path

    private val requests = mutableListOf<HttpRequestData>()
    private val oslo = LatLon(59.9111, 10.7528)
    private val trondheim = LatLon(63.4305, 10.3951)
    private val middle = LatLon(61.0, 10.5)

    @Test
    fun `an OSRM route becomes legs and steps, with one line through all of them`() {
        val route = runBlocking { OsrmRoutes(http(osrmReply())).route(listOf(oslo, trondheim)) }

        assertEquals(listOf(oslo, middle, trondheim), route.points)
        val leg = route.legs.single()
        assertEquals(500.0, leg.distanceM)
        // OSRM drives at 80% of the speed limit, real cars at about 94%. A ferry keeps its time.
        assertEquals(20 * 0.85 + 30, leg.durationS, 1e-9)
        assertEquals(leg.durationS, leg.staticDurationS)
        // The arrival step has no length and is left out.
        assertEquals(
            listOf(RouteStep(300.0, 20 * 0.85, listOf(oslo, middle)), RouteStep(200.0, 30.0, listOf(middle, trondheim), ferry = true)),
            leg.steps,
        )
        assertTrue(requests.single().url.toString().contains("/10.7528,59.9111;10.3951,63.4305?"))
    }

    @Test
    fun `the same route again comes from memory`() {
        val source = OsrmRoutes(http(osrmReply()))

        val routes = runBlocking { List(2) { source.route(listOf(oslo, trondheim)) } }

        assertEquals(routes[0], routes[1])
        assertEquals(1, requests.size)
    }

    @Test
    fun `no road is GOOGLE_NO_ROUTE, also when OSRM moves a place in the sea to a far road`() {
        for (reply in listOf("""{"code":"NoRoute","message":"Impossible route"}""", """{"code":"NoSegment"}""")) {
            assertEquals("GOOGLE_NO_ROUTE", routeError(http(reply, 400)).code)
        }
        assertEquals("GOOGLE_NO_ROUTE", routeError(http(osrmReply(snappedM = 90_000))).code)
    }

    @Test
    fun `the test road server cannot avoid tolls, so it says so`() {
        val error = assertFailsWith<SourceException> {
            runBlocking { OsrmRoutes(http(osrmReply())).route(listOf(oslo, trondheim), RouteOptions(avoidTolls = true)) }
        }

        assertEquals("SOURCE_UNAVAILABLE", error.code)
        assertEquals(0, requests.size)
    }

    @Test
    fun `a busy or broken server is an error and is asked again next time`() {
        val http = http("<html>", 429)
        val source = OsrmRoutes(http)

        repeat(2) {
            val error = assertFailsWith<SourceException> { runBlocking { source.route(listOf(oslo, trondheim)) } }
            assertEquals("SOURCE_UNAVAILABLE", error.code)
        }

        assertEquals(2, requests.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the pace waits until the window has room`() = runTest {
        val pace = Pace(limit = 500, window = 60.seconds, time = testTimeSource)

        repeat(5) { pace.wait(100) }
        assertEquals(0, currentTime)
        pace.wait(20)

        assertEquals(60_000, currentTime)
    }

    @Test
    fun `heights come in calls of 100 points and in order`() {
        val points = List(250) { LatLon(60.0 + it / 1000.0, 10.0) }

        val heights = runBlocking { OpenMeteoElevation(heights()).elevations(points) }

        assertEquals(3, requests.size)
        assertEquals(250, heights.size)
        for ((point, height) in points zip heights) assertEquals(point.lat, height, absoluteTolerance = 1e-9)
    }

    @Test
    fun `a reply on disk needs no request after a restart`() {
        val points = List(3) { LatLon(60.0 + it, 10.0) }

        val first = runBlocking { OpenMeteoElevation(heights(), dir).elevations(points) }
        val second = runBlocking { OpenMeteoElevation(heights(), dir).elevations(points) }

        assertEquals(first, second)
        assertEquals(1, requests.size)
    }

    @Test
    fun `a long line asks for 400 points and fills in the rest by distance`() {
        // Uneven spacing, on a slope that is even in distance.
        val points = List(3000) { LatLon(60.0 + it / 1000.0 + (it % 2) * 0.0004, 10.0) }

        val heights = runBlocking { OpenMeteoElevation(heights()).elevations(points) }

        assertEquals(4, requests.size)
        assertEquals(3000, heights.size)
        for ((point, height) in points zip heights) assertTrue(abs(point.lat - height) < 1e-6, "$point $height")
    }

    @Test
    fun `a place search gives readable addresses`() {
        val reply = """{"features":[
            {"properties":{"name":"Nidaros Cathedral","street":"Made-up street","housenumber":"1","postcode":"7013","city":"Trondheim","country":"Norway"},
             "geometry":{"coordinates":[10.3969,63.4269]}},
            {"properties":{"name":"Trondheim","city":"Trondheim","country":"Norway"},"geometry":{"coordinates":[10.3951,63.4305]}}]}"""

        val places = runBlocking { PhotonSearch(http(reply)).search("Nidaros & more") }

        assertEquals(
            listOf(
                Place("Nidaros Cathedral, Made-up street 1, 7013 Trondheim, Norway", LatLon(63.4269, 10.3969), null),
                Place("Trondheim, Norway", trondheim, null),
            ),
            places,
        )
        assertEquals("Nidaros & more", requests.single().url.parameters["q"])
    }

    private fun routeError(http: HttpClient) =
        assertFailsWith<SourceException> { runBlocking { OsrmRoutes(http).route(listOf(oslo, trondheim)) } }

    private fun http(reply: String, status: Int = 200) = HttpClient(
        MockEngine { requests += it; respond(reply, HttpStatusCode.fromValue(status)) },
    )

    /** The made-up height is the latitude. */
    private fun heights() = HttpClient(
        MockEngine { requests += it; respond("""{"elevation":[${it.url.parameters["latitude"]}]}""") },
    )

    private fun osrmReply(snappedM: Int = 10): String {
        fun step(metres: Int, seconds: Int, mode: String, vararg points: LatLon) =
            """{"distance":$metres,"duration":$seconds,"mode":"$mode","geometry":"${encodePolyline(points.toList()).replace("\\", "\\\\")}"}"""
        val steps = listOf(
            step(300, 20, "driving", oslo, middle),
            step(200, 30, "ferry", middle, trondheim),
            step(0, 0, "driving", trondheim, trondheim),
        )
        return """{"code":"Ok","waypoints":[{"distance":3.5},{"distance":$snappedM}],
            "routes":[{"legs":[{"distance":500,"duration":50,"steps":$steps}]}]}"""
    }
}
