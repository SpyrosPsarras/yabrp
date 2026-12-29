package yabrp.server.devsources

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import org.junit.jupiter.api.io.TempDir
import yabrp.server.google.Place
import yabrp.server.planner.FerryLine
import yabrp.server.planner.LatLon
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteStep
import yabrp.server.planner.SourceException
import yabrp.server.planner.RoadDetour
import yabrp.server.planner.Passing
import yabrp.shared.geo.encodePolyline
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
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
    fun `far from a road and near the line of a ferry is on board, and the ship gets to the port ahead`() {
        // Made-up places between Horten and Moss.
        val here = LatLon(59.415, 10.57)
        val (west, east) = LatLon(59.27, 10.41) to LatLon(59.28, 11.11)
        fun ferry(metres: Int) = OsrmRoutes(http("""{"code":"Ok","waypoints":[{"distance":$metres,"location":[10.5,59.4]}]}"""))
        fun landing(heading: Double?, next: LatLon, metres: Int = 2_400) = runBlocking { ferry(metres).landing(here, heading, next) }

        assertEquals(LatLon(59.43, 10.65), landing(95.0, west)!!.port)
        assertEquals(LatLon(59.42, 10.49), landing(-80.0, east)!!.port)
        // Without a direction the trip tells it.
        assertEquals(LatLon(59.43, 10.65), landing(null, east)!!.port)
        assertEquals(35 * 60 / 2.0, landing(null, east)!!.seconds, 200.0)
        assertEquals("Moss - Horten", landing(null, east)!!.ferry)
        assertEquals(null, landing(95.0, east, metres = 60), "on an island or in the queue at the port")
        requests.clear()
        assertEquals(null, runBlocking { ferry(3_000).landing(LatLon(61.0, 9.0), 95.0, east) }, "in the mountains")
        assertTrue(requests.isEmpty(), "no request away from the sea")
    }

    @Test
    fun `a ferry over a fjord is known from the map`() {
        // A made-up line with a bend.
        val fjord = FerryLine("A - B", listOf(LatLon(61.00, 6.00), LatLon(61.03, 6.03), LatLon(61.03, 6.10)), 1_200.0)
        fun landing(here: LatLon, heading: Double?) = runBlocking {
            OsrmRoutes(http("""{"code":"Ok","waypoints":[{"distance":900,"location":[6.0,61.0]}]}""")) { listOf(fjord) }.landing(here, heading, LatLon(61.0, 7.0))
        }

        assertEquals(LatLon(61.03, 6.10), landing(LatLon(61.03, 6.05), 90.0)!!.port)
        assertEquals(LatLon(61.00, 6.00), landing(LatLon(61.03, 6.05), 250.0)!!.port)
        assertTrue(landing(LatLon(61.03, 6.05), null)!!.seconds in 300.0..700.0)
        assertEquals(null, landing(LatLon(61.08, 6.05), 90.0), "5 km beside its course")
    }

    @Test
    fun `one road through some places tells how much longer each of them makes it`() {
        fun leg(metres: Int, seconds: Int) = """{"distance":$metres,"duration":$seconds}"""
        val legs = listOf(leg(9_000, 300), leg(16_000, 500), leg(3_000, 100), leg(10_000, 400), leg(9_900, 300)).joinToString()
        val source = OsrmRoutes(http("""{"code":"Ok","routes":[{"legs":[$legs]}]}"""))
        val detours = runBlocking { source.detours(listOf(Passing(oslo, middle, trondheim, 20_000.0, 500.0), Passing(middle, oslo, trondheim, 20_000.0, 600.0))) }

        assertEquals(listOf(RoadDetour(5_000.0, 800 * 0.85 - 500), RoadDetour(0.0, 0.0)), detours)
        assertTrue("/route/v1/driving/10.7528,59.9111;10.5,61.0;10.3951,63.4305;10.5,61.0;" in requests.single().url.toString())
        // From one place the way goes back to the next one. Without turning round there, a charger beside the road looked 13 km away.
        assertEquals("false", requests.single().url.parameters["continue_straight"])
    }

    @Test
    fun `the car may turn round where it stops`() {
        runBlocking { OsrmRoutes(http(osrmReply())).route(listOf(oslo, trondheim)) }

        // It parks at a charger. Without this the way out of a rest area was 8 minutes longer.
        assertEquals("false", requests.single().url.parameters["continue_straight"])
    }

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
    fun `the limits of a road come from the speeds of its pieces`() {
        // OSRM drives at 80%: 112 km/h stand for 140, 64 for 80.
        val reply = osrmReply().replace("\"distance\":500,", "\"distance\":500,\"annotation\":{\"distance\":[150.0,150.0,200.0],\"duration\":[${150 / (112 / 3.6)},${150 / (64 / 3.6)},30.0]},")
        val step = runBlocking { OsrmRoutes(http(reply)).route(listOf(oslo, trondheim)) }.legs.single().steps.first()
        val pace = step.pace!!
        assertEquals(300.0, pace.metres.last(), 0.01)
        assertEquals(140.0, pace.metres[0] / pace.seconds[0] * 3.6, 0.1)
        assertEquals(80.0, 150 / (pace.seconds[1] - pace.seconds[0]) * 3.6, 0.1)
        assertTrue(requests.single().url.toString().contains("annotations=duration,distance"))
    }

    @Test
    fun `a car that drives starts in its direction`() {
        runBlocking { OsrmRoutes(http(osrmReply())).route(listOf(oslo, trondheim), RouteOptions(headingDeg = -10.0)) }
        assertTrue(requests.single().url.toString().contains("bearings=350,45;"), requests.single().url.toString())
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
    fun `the public road server gets 100 requests in ten minutes at most, and then says when to try again`() = runTest {
        val budget = Pace(limit = 2, window = 10.minutes, time = testTimeSource)
        val server = PublicServer("The road server", http("{}"), Pace(limit = 10, window = 1.seconds, time = testTimeSource), budget = budget)
        server.get("http://a/1")
        server.get("http://a/2")
        assertTrue("Try again in 10 minutes" in assertFailsWith<SourceException> { server.get("http://a/3") }.message!!)
        server.get("http://a/1") // from memory
        delay(10.minutes)
        server.get("http://a/3")
        assertEquals(3, requests.size)
    }

    @Test
    fun `the replies on disk stay below their limit and are asked for again after a month`() {
        fun server(limit: Long = 1_000_000) = PublicServer("The road server", http("{\"a\":\"${"x".repeat(1_000)}\"}"), Pace(limit = 10, window = 1.seconds), dir, folderBytes = limit)
        runBlocking { repeat(5) { server(limit = 3_500).get("http://a/$it") } }
        assertEquals(3, dir.toFile().list()!!.size)
        requests.clear()
        runBlocking { server().get("http://a/4") }
        assertEquals(0, requests.size)
        dir.toFile().listFiles()!!.forEach { it.setLastModified(System.currentTimeMillis() - 31L * 86_400_000) }
        runBlocking { server().get("http://a/4") }
        assertEquals(1, requests.size)
    }

    @Test
    fun `a reply on disk needs no request after a restart`() {
        val first = runBlocking { OsrmRoutes(http(osrmReply()), dir).route(listOf(oslo, trondheim)) }
        val second = runBlocking { OsrmRoutes(http(osrmReply()), dir).route(listOf(oslo, trondheim)) }

        assertEquals(first, second)
        assertEquals(1, requests.size)
    }

    @Test
    fun `a place search gives readable addresses`() {
        val reply = """{"features":[
            {"properties":{"osm_key":"amenity","osm_value":"place_of_worship","name":"Nidaros Cathedral","street":"Made-up street","housenumber":"1","postcode":"7013","city":"Trondheim","country":"Norway"},
             "geometry":{"coordinates":[10.3969,63.4269]}},
            {"properties":{"osm_key":"place","osm_value":"city","name":"Trondheim","city":"Trondheim","country":"Norway"},"geometry":{"coordinates":[10.3951,63.4305]}}]}"""

        val places = runBlocking { PhotonSearch(http(reply)).search("Nidaros & more") }

        assertEquals(
            listOf(
                Place("Nidaros Cathedral, Made-up street 1, 7013 Trondheim, Norway", LatLon(63.4269, 10.3969), null, "place of worship"),
                Place("Trondheim, Norway", trondheim, null, "city"),
            ),
            places,
        )
        assertEquals("Nidaros & more", requests.single().url.parameters["q"])
    }

    private fun routeError(http: HttpClient) =
        assertFailsWith<SourceException> { runBlocking { OsrmRoutes(http).route(listOf(oslo, trondheim)) } }

    /** A server that drives around every ferry: 1,000 km between two places on different sides of the sea, else 50 km. */
    private fun around() = HttpClient(MockEngine { request ->
        requests += request
        val places = request.url.toString().substringAfter("driving/").substringBefore("?").split(";").map { place ->
            place.split(",").map { it.toDouble() }.let { (lon, lat) -> LatLon(lat, lon) }
        }
        val legs = places.zipWithNext { a, b ->
            val km = if (a.lat > 58 == b.lat > 58) 50 else 1_000
            """{"distance":${km * 1000},"steps":[{"distance":${km * 1000},"duration":${km * 40},"mode":"driving","name":"",
                "geometry":"${encodePolyline(listOf(a, b)).replace("\\", "\\\\")}"}]}"""
        }
        respond("""{"code":"Ok","waypoints":[],"routes":[{"legs":[${legs.joinToString()}]}]}""")
    })

    @Test
    fun `the ferry of the options goes into the leg that crosses the sea`() {
        val (north, charger, south) = listOf(LatLon(59.3, 10.2), LatLon(59.1, 10.1), LatLon(57.2, 9.8))
        val source = OsrmRoutes(around())
        val route = runBlocking { source.route(listOf(north, charger, south), RouteOptions(ferry = "Larvik - Hirtshals")) }

        assertEquals(1, requests.size)
        assertEquals(2, route.legs.size)
        assertTrue(route.legs[0].steps.none { it.ferry })
        val ferry = route.legs[1].steps.single { it.ferry }
        assertEquals("Larvik - Hirtshals", ferry.name)
        assertEquals((225 + 60) * 60.0, ferry.staticDurationS)
        assertEquals(3600.0, ferry.boardingS)
        assertEquals(route.legs[1].steps.sumOf { it.distanceM }, route.legs[1].distanceM, 1e-6)
        assertTrue(route.legs[1].distanceM < 300_000)

        val home = runBlocking { source.route(listOf(south, north), RouteOptions(ferry = "Larvik - Hirtshals")) }
        assertTrue(home.legs.single().steps.single { it.ferry }.points.first().lat < 58)
    }

    @Test
    fun `one request tells how long the trip is with each ferry`() {
        val (north, south) = listOf(LatLon(59.1, 10.1), LatLon(57.2, 9.8))
        val http = HttpClient(MockEngine { request ->
            requests += request
            val lats = request.url.toString().substringAfter("driving/").substringBefore("?").split(";").map { it.substringAfter(",").toDouble() }
            // 100 km for a degree, and 1,000 more across the sea.
            val km = lats.map { a -> lats.map { b -> 100 * kotlin.math.abs(a - b) + if ((a > 58) == (b > 58)) 0 else 1_000 } }
            respond("""{"code":"Ok","durations":${km.map { row -> row.map { it * 40 } }},"distances":${km.map { row -> row.map { it * 1000 } }}}""")
        })
        val best = runBlocking { OsrmRoutes(http).ferries(listOf(north, south)) }.first()

        assertEquals(1, requests.size)
        // Sandefjord to Strömstad stays in the north, and Kristiansand is further away.
        assertEquals("Larvik - Hirtshals", best.name)
        assertEquals(45_000.0, best.roadM, 1.0)
        assertEquals(45 * 40 * 0.85 + 285 * 60, best.seconds, 1.0)
    }

    @Test
    fun `other roads come from the own road server too, and never from the public one`() {
        runBlocking { OsrmRoutes(http(osrmReply()), own = "http://roads:5000").others(oslo, trondheim) }
        assertEquals("roads", requests.single().url.host)
        assertTrue("alternatives=2" in requests.single().url.toString())
    }

    @Test
    fun `a ferry to a port that is not on the map of an own road server is left out`() {
        // A map of Norway: ports south of 58.1 or east of 11 degrees are moved to a road far away.
        val http = HttpClient(MockEngine { request ->
            val places = request.url.toString().substringAfter("driving/").substringBefore("?").split(";").map { it.split(",").map(String::toDouble) }
            val moved = places.map { (lon, lat) -> if (lat < 58.1 || lon > 11) 90_000 else 20 }
            val row = "[" + places.joinToString(",") { "60" } + "]"
            respond("""{"code":"Ok","durations":[${places.joinToString(",") { row }}],"distances":[${places.joinToString(",") { row }}],"destinations":[${moved.joinToString(",") { """{"distance":$it}""" }}]}""")
        })

        val ferries = runBlocking { OsrmRoutes(http, own = "http://roads:5000").ferries(listOf(oslo, middle)) }

        assertEquals(listOf("Moss - Horten"), ferries.map { it.name })
    }

    @Test
    fun `without ferries the road goes around those that OSRM takes by itself`() {
        val (rodby, puttgarden) = listOf(LatLon(54.65, 11.35), LatLon(54.50, 11.23))
        val http = HttpClient(MockEngine { request ->
            requests += request
            val parts = request.url.toString().substringAfter("driving/").substringBefore("?").split(";").size - 1
            val mode = if (parts == 1) "ferry" else "driving"
            val leg = """{"distance":100,"steps":[{"distance":100,"duration":9,"mode":"$mode","geometry":"${encodePolyline(listOf(rodby, puttgarden)).replace("\\", "\\\\")}"}]}"""
            respond("""{"code":"Ok","waypoints":[],"routes":[{"legs":[${List(parts) { leg }.joinToString()}]}]}""")
        })
        val road = runBlocking { OsrmRoutes(http).route(listOf(rodby, puttgarden), RouteOptions(avoidFerries = true)) }

        assertTrue(requests.last().url.toString().contains(";9.47,55.5;"))
        assertEquals(200.0, road.legs.single().distanceM)
        assertTrue(road.legs.single().steps.none { it.ferry })

        // A ferry that it has no way around.
        assertFailsWith<SourceException> {
            runBlocking { OsrmRoutes(http(osrmReply())).route(listOf(oslo, trondheim), RouteOptions(avoidFerries = true)) }
        }
    }

    private fun http(reply: String, status: Int = 200) = HttpClient(
        MockEngine { requests += it; respond(reply, HttpStatusCode.fromValue(status)) },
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
