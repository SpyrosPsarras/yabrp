package yabrp.server.api

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import yabrp.server.chargers.ChargerStore
import yabrp.server.db.Database
import yabrp.server.db.migrate
import yabrp.server.devsources.FakeRoutes
import yabrp.server.google.ExternalSources
import yabrp.server.google.Place
import yabrp.server.google.PlaceSearch
import yabrp.server.google.externalSources
import yabrp.server.connectors
import yabrp.server.listenPort
import yabrp.server.module
import yabrp.server.planner.Charger
import yabrp.server.planner.Connector
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.server.planner.Route
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.SourceException
import yabrp.server.plans.PlanTrace
import yabrp.server.files.FileStore
import yabrp.server.places.Amenities
import yabrp.server.places.SpeedCameras
import yabrp.server.planner.headingDeg
import yabrp.server.places.OsmPlace
import yabrp.server.places.PLACE_FILES
import yabrp.server.places.PlaceKind
import yabrp.server.places.writePlaces
import yabrp.shared.api.ApiError
import yabrp.shared.api.FoundCharger
import yabrp.shared.api.Network
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.SearchResult
import yabrp.shared.api.Status
import yabrp.shared.api.VehicleSummary
import yabrp.shared.car.CarFacts
import yabrp.shared.plan.ChargeStops
import yabrp.shared.plan.PlanStatus
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The whole server, on the made-up world of YABRP_SOURCES=fake. */
class ApiTest {
    @TempDir
    lateinit var dir: Path

    private val fake = mapOf("YABRP_SOURCES" to "fake")
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }

    private fun server(
        env: Map<String, String> = fake,
        sources: ExternalSources = externalSources(database, env),
        chargers: Boolean = true,
        timeLimit: Duration = 1.minutes,
        test: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        if (chargers) {
            val connectors = listOf(Connector(Plug.CCS2, 50.0, 2))
            val usable = Charger("test:1", "Hamar", LatLon(60.79, 11.07), null, connectors, "test", "Test chargers", null)
            ChargerStore(database).replace("NO", listOf(usable, usable.copy(id = "test:2", connectors = emptyList())))
        }
        application { module(database, env, sources, timeLimit) }
        test()
    }

    private suspend inline fun <reified T> HttpResponse.read(): T = Json.decodeFromString(bodyAsText())

    private suspend fun ApplicationTestBuilder.post(path: String, body: String) =
        client.post("/api/v1$path") { contentType(ContentType.Application.Json); setBody(body) }

    private fun trip(start: Int = 90, vehicle: String = "vw-e-golf-2019") =
        """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],
            "startBatteryPercent":$start,"vehicleId":"$vehicle"}"""

    @Test
    fun `the status tells that the plans have no speed cameras`() = server {
        assertTrue(""""speedCameras":false""" in client.get("/api/v1/status").bodyAsText())
    }

    /** An app sends month and avoidSinglePlug only to a server that says that it takes them. */
    @Test
    fun `the status tells which fields of a plan request the server takes`() = server {
        assertEquals(10, client.get("/api/v1/status").read<Status>().api)
    }

    @Test
    fun `a plan comes back under its ID, with a trace`() = server {
        val reply = post("/plans", trip())
        val created = reply.read<PlanResponse>()

        assertEquals(200, reply.status.value)
        assertEquals(PlanStatus.OK, created.plan.status, created.plan.reason)
        assertEquals(listOf("Oslo", "Lillehammer"), created.plan.stops.map { it.name })
        assertEquals(created, client.get("/api/v1/plans/${created.id}").read())

        val trace = client.get("/api/v1/plans/${created.id}/trace").read<PlanTrace>()
        assertEquals("fake", trace.sources)
        assertEquals("Lillehammer", trace.request.stops.last().label)
        assertEquals(listOf("routes", "weather", "elevation", "chargers", "routes"), trace.calls.map { it.source }.take(5))
        assertTrue(trace.calls.all { it.result.startsWith("ok") && it.durationMs >= 0 }, "${trace.calls}")
        assertEquals(created.plan.stops, trace.stops)
        assertEquals(PlanStatus.OK, trace.status)
    }

    @Test
    fun `chargers along a road, and what is at a place`() = server {
        val line = yabrp.shared.geo.encodePolyline(listOf(LatLon(60.5, 11.07), LatLon(61.0, 11.07)))
        fun search(within: Int, kw: Int = 0) = """{"vehicleId":"vw-e-golf-2019","line":${Json.encodeToString(line)},"withinM":$within,"minKw":$kw}"""
        val found = post("/chargers", search(2000)).read<List<FoundCharger>>().single()
        assertEquals("Hamar", found.charger.name)
        assertEquals(2, found.charger.plugs)
        assertEquals(0.29 * 111_195, found.alongM, 100.0)
        assertEquals(emptyList(), post("/chargers", search(2000, kw = 100)).read<List<FoundCharger>>())
        assertEquals(400, post("/chargers", search(100_000)).status.value)
        assertEquals(emptyList(), client.get("/api/v1/networks").read<List<Network>>())
        assertEquals(404, post("/places/at", """{"lat":60.0,"lon":11.0}""").status.value)
    }

    @Test
    fun `chargers in a search and in a plan say what is near them, and a plan has its speed cameras`() = testApplication {
        val halfWay = FakeRoutes.route(listOf(LatLon(59.9111, 10.7528), LatLon(61.1151, 10.4663))).points.let { it[it.size / 2] }
        ChargerStore(database).replace("NO", listOf(Charger("test:1", "Half way", halfWay, null, listOf(Connector(Plug.CCS2, 50.0, 2)), "test", "Test chargers", null)))
        val files = FileStore(dir.resolve("files"), listOf(PLACE_FILES))
        // A camera on the road to the charger, for the cars that drive there.
        val road = FakeRoutes.route(listOf(LatLon(59.9111, 10.7528), halfWay)).points.let { it.subList(it.size / 3, it.size / 3 + 2) }
        val camera = OsmPlace(PlaceKind.SPEED_CAMERA, road[0].lat, road[0].lon, heading = headingDeg(road[0], road[1]).mod(360.0).toInt())
        files.publish(PLACE_FILES, "NO", writePlaces("NO", listOf(OsmPlace(PlaceKind.CAFE, halfWay.lat + 0.001, halfWay.lon), camera)))
        application { module(database, fake, externalSources(database, fake), 1.minutes, amenities = Amenities(files), cameras = SpeedCameras(files)) }
        assertTrue(client.get("/api/v1/status").read<Status>().speedCameras)
        // The setting without a camera of a known direction is a server that shows none.
        val none = FileStore(dir.resolve("none"), listOf(PLACE_FILES))
        suspend fun told(): Boolean {
            var told = false
            testApplication {
                application { module(database, fake, externalSources(database, fake), cameras = SpeedCameras(none)) }
                told = client.get("/api/v1/status").read<Status>().speedCameras
            }
            return told
        }
        assertEquals(false, told(), "no place file")
        none.publish(PLACE_FILES, "NO", writePlaces("NO", listOf(camera.copy(heading = null))))
        assertEquals(false, told(), "only a camera whose direction nobody knows")
        val line = yabrp.shared.geo.encodePolyline(listOf(halfWay))
        val found = post("/chargers", """{"vehicleId":"vw-e-golf-2019","line":${Json.encodeToString(line)}}""").read<List<FoundCharger>>().single()
        assertEquals(listOf("food" to 110), found.charger.near.map { it.kind to it.metres })
        val plan = post("/plans", trip(start = 65)).read<PlanResponse>().plan
        assertEquals(listOf("food" to 110), plan.stops.single { it.charger != null }.charger!!.near.map { it.kind to it.metres })
        assertContains(plan.sources, Amenities.CREDIT)
        assertEquals(road[0].lat, plan.cameras.single().lat, 1e-5)
        assertContains(plan.sources, SpeedCameras.CREDIT)
    }

    private fun chargerSearch(line: String) = """{"vehicleId":"vw-e-golf-2019","line":${Json.encodeToString(line)},"withinM":50000}"""

    @Test
    fun `a line that is none is the mistake of the caller`() = server {
        val far = yabrp.shared.geo.encodePolyline(listOf(LatLon(60.5, 11.07), LatLon(95.0, 11.07)))
        for (line in listOf("", "_p~iF", "_p~iF~ps|U_", "~~~~~~~~~~~~~~~~", "\u00e5\u00e5", far)) {
            val reply = post("/chargers", chargerSearch(line))
            assertEquals(400, reply.status.value, line)
            assertEquals("BAD_REQUEST", reply.read<ApiError>().code)
        }
    }

    @Test
    fun `a line that says the same place again and again costs nothing, and too many places are refused`() {
        val lines = mutableListOf<List<LatLon>>()
        val counting = object : yabrp.server.planner.ChargerSource {
            override suspend fun near(line: List<LatLon>, distanceM: Double) = emptyList<Charger>().also { lines += line }
        }
        testApplication {
            application { module(database, fake, externalSources(database, fake), chargers = counting) }
            // 49,000 times the same point.
            assertEquals(200, post("/chargers", chargerSearch("_p~iF~ps|U" + "??".repeat(49_000))).status.value)
            assertEquals(1, lines.single().size)
            // There and back over 100 m, 33,000 times.
            assertEquals(400, post("/chargers", chargerSearch("_p~iF~ps|U" + "cD?bD?".repeat(16_000))).status.value)
            assertEquals(1, lines.size)
        }
    }

    @Test
    fun `a search for chargers that takes too long ends`() {
        val slow = object : yabrp.server.planner.ChargerSource {
            override suspend fun near(line: List<LatLon>, distanceM: Double): List<Charger> = kotlinx.coroutines.awaitCancellation()
        }
        testApplication {
            application { module(database, fake, externalSources(database, fake), timeLimit = 100.milliseconds, chargers = slow) }
            val reply = post("/chargers", chargerSearch("_p~iF~ps|U"))
            assertEquals(502, reply.status.value)
            assertContains(reply.read<ApiError>().message, "too long")
        }
    }

    /** A new server: no chargers yet, and Norway arrives when the test says so. */
    private fun newServer(patience: Duration, places: PlaceSearch? = null, test: suspend ApplicationTestBuilder.(arrive: () -> Unit, asked: List<String>) -> Unit) {
        val arrives = kotlinx.coroutines.CompletableDeferred<Unit>()
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val halfWay = runBlocking { FakeRoutes.route(listOf(LatLon(59.9111, 10.7528), LatLon(61.1151, 10.4663))) }.points.let { it[it.size / 2] }
        val store = ChargerStore(database)
        val chargers = yabrp.server.chargers.RoadChargers(store, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default), 10.milliseconds, patience) {
            asked += it
            arrives.await()
            store.replace(it, listOf(Charger("test:1", "Half way", halfWay, null, listOf(Connector(Plug.CCS2, 50.0, 2)), "test", "Test chargers", null)))
        }
        val world = externalSources(database, fake)
        testApplication {
            application { module(database, fake, if (places == null) world else ExternalSources(world.routes, world.elevation, world.weather, places), chargers = chargers) }
            test({ arrives.complete(Unit) }, asked)
        }
    }

    @Test
    fun `the first plan in a country waits for its chargers and goes on by itself`() = newServer(patience = 20.seconds) { arrive, _ ->
        kotlinx.coroutines.coroutineScope {
            val plan = async { post("/plans", trip(start = 65)).read<PlanResponse>() }
            while (client.get("/api/v1/status").read<Status>().loading.isEmpty()) delay(20)
            assertEquals("Norway", client.get("/api/v1/status").read<Status>().loading.single().name)
            assertFalse(plan.isCompleted)
            arrive()
            val made = plan.await()
            assertEquals(PlanStatus.OK, made.plan.status, made.plan.reason)
            assertNull(made.retryAfterS)
        }
        assertEquals(emptyList(), client.get("/api/v1/status").read<Status>().loading)
    }

    @Test
    fun `a plan that waited long enough says when to ask again`() = newServer(patience = 50.milliseconds) { arrive, _ ->
        val made = post("/plans", trip(start = 65)).read<PlanResponse>()
        assertEquals(PlanStatus.INVALID, made.plan.status)
        assertContains(made.plan.reason!!, "Norway")
        assertTrue(made.retryAfterS!! in 10..150, "${made.retryAfterS}")
        arrive()
        // The same plan again works then, as the page does it.
        while (client.get("/api/v1/status").read<Status>().loading.isNotEmpty()) delay(10)
        assertEquals(PlanStatus.OK, post("/plans", trip(start = 65)).read<PlanResponse>().plan.status)
    }

    @Test
    fun `a new server loads the country of the first search, and later only those on a road`() {
        val places = object : PlaceSearch {
            override suspend fun search(text: String) = listOf(Place(text, if (text == "Oslo") LatLon(59.91, 10.75) else LatLon(55.68, 12.57), null), Place("Oslo, Minnesota", LatLon(48.2, -97.1), null))
        }
        newServer(patience = 5.seconds, places) { arrive, asked ->
            post("/destinations/search", """{"text":"Oslo"}""")
            while (asked.isEmpty()) delay(10)
            arrive()
            while (client.get("/api/v1/status").read<Status>().chargers == 0) delay(10)
            post("/destinations/search", """{"text":"Copenhagen"}""")
            post("/road", """{"places":[{"lat":57.71,"lon":11.97},{"lat":57.9,"lon":12.1}]}""")
            while (asked.size < 2) delay(10)
            delay(50)
            assertEquals(listOf("NO", "SE"), asked)
        }
    }

    @Test
    fun `free plugs are in the plan, and can be asked for again`() {
        var free = 2
        val feed = object : yabrp.server.plugs.LiveFeed {
            override val sources = setOf("nobil")
            override val countries = setOf("NO")
            override fun snapshot() = yabrp.server.plugs.Snapshot(
                java.time.Instant.now(), mapOf("NOR_1" to List(4) { yabrp.server.plugs.PlugStatus(if (it < free) yabrp.server.plugs.PlugState.FREE else yabrp.server.plugs.PlugState.BUSY, java.time.Instant.now()) }), byStation = true,
            )
        }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val halfWay = runBlocking { FakeRoutes.route(listOf(LatLon(59.9111, 10.7528), LatLon(61.1151, 10.4663))) }.points.let { it[it.size / 2] }
        val store = ChargerStore(database).also { it.replace("NO", listOf(Charger("nobil:NOR_1", "Half way", halfWay, null, listOf(Connector(Plug.CCS2, 50.0, 4)), "nobil", "Test chargers", null))) }
        val chargers = yabrp.server.chargers.RoadChargers(store, scope, plugs = yabrp.server.plugs.FreePlugs(listOf(feed), yabrp.server.chargers.importClient(), scope)) { }
        testApplication {
            application { module(database, fake, externalSources(database, fake), chargers = chargers) }
            val made = post("/plans", trip(start = 65)).read<PlanResponse>()
            assertEquals(2, made.plan.stops[1].charger!!.now!!.free)
            free = 0
            val again = client.get("/api/v1/plans/${made.id}/plugs").read<Map<String, yabrp.shared.plan.PlugsNow>>()
            assertEquals(0, again.getValue("nobil:NOR_1").free)
            assertEquals(404, client.get("/api/v1/plans/none/plugs").status.value)
        }
    }

    @Test
    fun `the road before there is a plan`() = server {
        val road = post("/road", """{"places":[{"lat":60.0,"lon":11.0},{"lat":60.5,"lon":11.0},{"lat":61.0,"lon":11.0}]}""").read<yabrp.shared.api.RoadReply>()
        val line = yabrp.shared.geo.decodePolyline(road.polyline)
        assertEquals(LatLon(60.0, 11.0), line.first())
        assertEquals(LatLon(61.0, 11.0), line.last())
        assertTrue(road.distanceM > 100_000 && road.minutes > 30, "$road")
        assertEquals(400, post("/road", """{"places":[{"lat":60.0,"lon":11.0}]}""").status.value)
        assertEquals(400, post("/road", """{"places":[{"lat":60.0,"lon":11.0},{"lat":99.0,"lon":11.0}]}""").status.value)
    }

    @Test
    fun `a plan that cannot work is still HTTP 200 and is saved`() = server {
        val reply = post("/plans", trip(start = 4))
        val created = reply.read<PlanResponse>()

        assertEquals(200, reply.status.value)
        assertEquals(PlanStatus.NOTFOUND, created.plan.status)
        assertEquals("Start battery 4% is below your minimum 10%", created.plan.reason)
        assertEquals(created, client.get("/api/v1/plans/${created.id}").read())
    }

    @Test
    fun `a source that fails names its code in the plan and in the trace`() {
        val broken = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route = throw SourceException("GOOGLE_NO_ROUTE", "none")
        }
        server(sources = withRoutes(broken)) {
            val created = post("/plans", trip()).read<PlanResponse>()

            assertEquals(PlanStatus.ERROR, created.plan.status)
            assertEquals("GOOGLE_NO_ROUTE", created.plan.code)
            val trace = client.get("/api/v1/plans/${created.id}/trace").read<PlanTrace>()
            assertEquals("GOOGLE_NO_ROUTE", trace.calls.last().result)
            assertEquals("GOOGLE_NO_ROUTE", trace.code)
        }
    }

    @Test
    fun `a page that goes away stops its plan`() {
        val (started, stopped) = List(2) { CountDownLatch(1) }
        val slow = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route = try {
                started.countDown()
                delay(1.minutes)
                error("not reached")
            } finally {
                stopped.countDown()
            }
        }
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { module(database, fake, withRoutes(slow)) }.start()
        val log = ByteArrayOutputStream()
        val out = System.out
        try {
            System.setOut(PrintStream(log))
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            Socket("127.0.0.1", port).use {
                val head = "POST /api/v1/plans HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: ${trip().length}\r\n\r\n"
                it.getOutputStream().write((head + trip()).toByteArray())
                assertTrue(started.await(20, SECONDS))
            }
            assertTrue(stopped.await(5, SECONDS))
        } finally {
            server.stop(0, 0)
            System.setOut(out)
        }
        assertFalse("A request failed" in log.toString())
    }

    @Test
    fun `at the time limit the best plan so far counts`() {
        // The checked road is 10% longer than the first guess, so the planner wants to check once more, and that takes too long.
        var calls = 0
        val slow = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
                if (++calls == 3) delay(1.minutes)
                val route = FakeRoutes.route(waypoints, options)
                return if (calls == 1) route else route.copy(
                    legs = route.legs.map { leg -> leg.copy(steps = leg.steps.map { it.copy(distanceM = it.distanceM * 1.1) }) },
                )
            }
        }
        server(sources = withRoutes(slow), timeLimit = 3.seconds) {
            val created = post("/plans", trip(start = 100)).read<PlanResponse>()

            assertEquals(3, calls)
            assertEquals(PlanStatus.OK, created.plan.status, created.plan.reason)
        }
    }

    @Test
    fun `a plan stops at the time limit and says so`() {
        val slow = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
                delay(1.minutes)
                error("not reached")
            }
        }
        server(sources = withRoutes(slow), timeLimit = 50.milliseconds) {
            val created = post("/plans", trip()).read<PlanResponse>()

            assertEquals(PlanStatus.ERROR, created.plan.status)
            assertEquals("SOURCE_UNAVAILABLE", created.plan.code)
            assertContains(created.plan.reason!!, "too long")
            assertEquals("stopped", client.get("/api/v1/plans/${created.id}/trace").read<PlanTrace>().calls.single().result)
        }
    }

    @Test
    fun `a bug answers with a plain error and no internals`() {
        val broken = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route = error("internal detail")
        }
        server(sources = withRoutes(broken)) {
            val reply = post("/plans", trip())

            assertEquals(500, reply.status.value)
            assertEquals("INTERNAL", reply.read<ApiError>().code)
            assertFalse("internal detail" in reply.bodyAsText())
        }
    }

    @Test
    fun `a wrong request says what is wrong`() = server {
        suspend fun message(path: String, body: String): String {
            val reply = post(path, body)
            assertEquals(400, reply.status.value, body)
            return reply.read<ApiError>().also { assertEquals("BAD_REQUEST", it.code) }.message
        }

        assertContains(message("/plans", "not json"), "JSON")
        assertContains(message("/plans", "{}"), "JSON")
        assertEquals("The start battery must be 0 to 100%", message("/plans", trip(start = 101)))
        assertEquals("The stop has no valid position", message("/plans", trip().replace("59.9111", "95")))
        assertContains(message("/plans", trip(vehicle = "horse")), "car")
        assertContains(message("/destinations/search", """{"text":"  "}"""), "text")
        assertContains(message("/destinations/search", """{"text":"${"x".repeat(201)}"}"""), "text")
        // A web page of someone else can send plain text to localhost without asking, but not JSON.
        val plain = client.post("/api/v1/plans") { setBody(trip()) }
        assertEquals(400, plain.status.value)
        assertEquals(413, post("/plans", " ".repeat(200_000)).status.value)
    }

    @Test
    fun `an unknown plan or address is NOT_FOUND`() = server {
        for (path in listOf("/api/v1/plans/none", "/api/v1/plans/none/trace", "/api/v1/nothing")) {
            val reply = client.get(path)
            assertEquals(404, reply.status.value)
            assertEquals("NOT_FOUND", reply.read<ApiError>().code)
        }
    }

    @Test
    fun `status and catalogue`() = server(fake + ("YABRP_GOOGLE_ANDROID_KEY" to "made-up-android-key")) {
        val status = client.get("/api/v1/status").read<Status>()

        assertEquals("fake", status.sources)
        assertEquals("made-up-android-key", status.androidKey)
        // Only stations that a plan can use.
        assertEquals(1, status.chargers)
        assertTrue(status.chargerAgeS!! in 0..60)
        val cars = client.get("/api/v1/vehicles/catalogue").read<List<VehicleSummary>>()
        assertEquals(VehicleSummary("vw-e-golf-2019", "Volkswagen e-Golf 2019", CarFacts(190.0, 32.0, 35.8)), cars.first().copy(numbers = null, kind = null))
        val details = client.get("/api/v1/vehicles/${cars[1].id}").read<yabrp.shared.api.VehicleDetails>()
        assertEquals(cars[1].name, details.name)
        assertTrue(details.values.any { it.origin == yabrp.shared.plan.ValueOrigin.ESTIMATE })
        assertEquals(404, client.get("/api/v1/vehicles/none").status.value)
    }

    @Test
    fun `status without any setting or charger`() = server(emptyMap(), chargers = false) {
        val status = client.get("/api/v1/status").read<Status>()

        assertEquals("open", status.sources)
        assertEquals(0, status.chargers)
        assertNull(status.chargerAgeS)
        assertNull(status.androidKey)
    }

    @Test
    fun `status knows Google by its key and never shows that key`() = server(mapOf("YABRP_GOOGLE_SERVER_KEY" to "made-up-server-key")) {
        val reply = client.get("/api/v1/status")

        assertEquals("google", reply.read<Status>().sources)
        assertFalse("made-up-server-key" in reply.bodyAsText())
    }

    @Test
    fun `search gives at most 5 places, and a failing source its code`() {
        val places = object : PlaceSearch {
            override suspend fun search(text: String) =
                if (text == "fail") throw SourceException("GOOGLE_KEY_REJECTED", "Rejected") else List(9) { Place("$text $it", LatLon(60.0, 10.0), "id$it") }
        }
        val world = externalSources(database, fake)
        server(sources = ExternalSources(world.routes, world.elevation, world.weather, places)) {
            val found = post("/destinations/search", """{"text":" Oslo "}""").read<List<SearchResult>>()
            assertEquals(5, found.size)
            assertEquals(SearchResult("Oslo 0", 60.0, 10.0, "id0"), found.first())

            val failed = post("/destinations/search", """{"text":"fail"}""")
            assertEquals(502, failed.status.value)
            assertEquals(ApiError("GOOGLE_KEY_REJECTED", "Rejected"), failed.read())
        }
    }

    @Test
    fun `with a token every call needs it, except the health check`() = server(fake + ("YABRP_TOKEN" to "made-up-token")) {
        for (wrong in listOf(null, "Bearer nope", "made-up-token", "Bearer ")) {
            for (path in listOf("/status", "/vehicles/catalogue", "/plans/none")) {
                val reply = client.get("/api/v1$path") { wrong?.let { header("Authorization", it) } }
                assertEquals(401, reply.status.value)
                assertEquals("UNAUTHORIZED", reply.read<ApiError>().code)
            }
        }
        assertEquals(401, post("/plans", trip()).status.value)
        assertEquals(200, client.get("/api/v1/status") { header("Authorization", "Bearer made-up-token") }.status.value)
        assertEquals(200, client.get("/healthz").status.value)
    }

    @Test
    fun `after ten wrong codes the next wrong one is told so, and the right one still works`() = server(fake + ("YABRP_TOKEN" to "made-up-token")) {
        suspend fun status(code: String) = client.get("/api/v1/status") { header("Authorization", "Bearer $code") }
        // The page asks without a code first. That is no guess.
        repeat(20) { assertEquals(401, client.get("/api/v1/status").status.value) }
        repeat(10) { assertEquals(401, status("guess $it").status.value) }
        val reply = status("guess 11")
        assertEquals(429, reply.status.value)
        assertEquals("TOO_MANY_TRIES", reply.read<ApiError>().code)
        assertEquals(200, status("made-up-token").status.value)
        assertEquals(429, status("guess 12").status.value)
        // The page needs this answer to ask for the code.
        assertEquals(401, client.get("/api/v1/status").status.value)
    }

    @Test
    fun `behind a proxy each visitor has an own count`() = server(fake + mapOf("YABRP_TOKEN" to "made-up-token", "YABRP_BEHIND_PROXY" to "1")) {
        suspend fun status(code: String, from: String) = client.get("/api/v1/status") { header("Authorization", "Bearer $code"); header("X-Forwarded-For", from) }.status.value
        repeat(11) { status("guess $it", "1.2.3.4, 203.0.113.5") }
        assertEquals(429, status("guess 12", "203.0.113.5"))
        assertEquals(401, status("guess 12", "203.0.113.6"))
    }

    @Test
    fun `plans are still there after a restart, and the drive goes on`() {
        var before: PlanResponse? = null
        server { before = post("/plans", trip()).read() }
        val made = before!!

        server {
            assertEquals(made, client.get("/api/v1/plans/${made.id}").read())
            assertEquals("Lillehammer", client.get("/api/v1/plans/${made.id}/trace").read<PlanTrace>().request.stops.last().label)
            val here = yabrp.shared.geo.decodePolyline(made.plan.polyline)[20]
            val live = post("/plans/${made.id}/live", """{"samples":[{"utc":${System.currentTimeMillis() / 1000},"lat":${here.lat},"lon":${here.lon},"soc":85}]}""")
            assertEquals(200, live.status.value, live.bodyAsText())
            val rest = post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":85}""").read<PlanResponse>()
            assertEquals(PlanStatus.OK, rest.plan.status, rest.plan.reason)
        }
    }

    @Test
    fun `with Google no plan is written to disk`() {
        // The key only names the sources here. The world is made up.
        val google = mapOf("YABRP_GOOGLE_SERVER_KEY" to "made-up-server-key")
        val world = externalSources(database, fake)
        var id = ""
        server(google, world) {
            id = post("/plans", trip()).read<PlanResponse>().id
            assertEquals(400, post("/plans/$id/links", "{}").status.value)
        }
        server(google, world) { assertEquals(404, client.get("/api/v1/plans/$id").status.value) }
        assertEquals(0, database.read { db -> db.createStatement().use { it.executeQuery("SELECT count(*) FROM plan").use { row -> row.next(); row.getInt(1) } } })
    }

    @Test
    fun `only the last 200 plans are kept`() {
        val store = yabrp.server.plans.PlanStore(database)
        var made: PlanResponse? = null
        var trace: PlanTrace? = null
        server { made = post("/plans", trip()).read(); trace = client.get("/api/v1/plans/${made!!.id}/trace").read() }
        val car = yabrp.server.vehicles.catalogue.first()
        repeat(200) { store.save(yabrp.server.plans.StoredPlan(made!!.copy(id = "z%03d".format(it)), trace!!, car, 0, false)) }
        assertNull(store.find(made!!.id))
        assertEquals("z000", store.find("z000")!!.response.id)
    }

    @Test
    fun `the metrics are on their own port only, and hold no place`() {
        val ports = List(2) { java.net.ServerSocket(0).use { it.localPort } }
        val env = fake + mapOf("YABRP_TOKEN" to "made-up-token", "YABRP_METRICS_PORT" to "${ports[1]}")
        ChargerStore(database).replace("NO", listOf(Charger("test:1", "Hamar", LatLon(60.79, 11.07), null, listOf(Connector(Plug.CCS2, 50.0, 2)), "test", "Test chargers", null)))
        val running = embeddedServer(Netty, configure = { connectors(ports[0], env) }) { module(database, env, externalSources(database, env)) }.start()
        try {
            val http = java.net.http.HttpClient.newHttpClient()
            fun ask(port: Int, path: String, body: String? = null) = java.net.http.HttpRequest.newBuilder(java.net.URI("http://127.0.0.1:$port$path"))
                .header("Authorization", "Bearer made-up-token").header("Content-Type", "application/json")
                .run { if (body == null) GET() else POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)) }.build()
                .let { http.send(it, java.net.http.HttpResponse.BodyHandlers.ofString()) }
            assertEquals(200, ask(ports[0], "/api/v1/plans", trip()).statusCode())

            val text = ask(ports[1], "/metrics").body()

            for (line in listOf("yabrp_plans_total{status=\"ok\"} 1", "yabrp_source_calls_total{source=\"chargers\",result=\"ok\"}", "yabrp_chargers 1", "yabrp_charger_data_age_seconds{country=\"NO\"}", "yabrp_plan_seconds_count 1"))
                assertContains(text, line)
            for (place in listOf("Oslo", "Lillehammer", "Hamar", "59.9")) assertFalse(place in text, text)
            assertEquals(404, ask(ports[0], "/metrics").statusCode())
        } finally {
            running.stop(0, 0)
        }
    }

    @Test
    fun `the port is 8080 unless YABRP_PORT names one`() {
        assertEquals(8080, listenPort(mapOf("YABRP_PORT" to " ")))
        assertEquals(8090, listenPort(mapOf("YABRP_PORT" to "8090")))
        for (wrong in listOf("0", "65536", "web")) assertFailsWith<IllegalStateException> { listenPort(mapOf("YABRP_PORT" to wrong)) }
    }

    @Test
    fun `a plan takes every setting of the web page`() = server {
        val settings = """"departure":"2027-01-04T08:00:00.000Z","preferences":{"minArrivalChargerPercent":12,"minArrivalDestinationPercent":20,
            "maxChargePercent":85,"chargeStops":"fewer","minChargerKw":50,"preferredNetworks":["Test"],"avoidedNetworks":["Other"],
            "stopOverheadMinutes":7,"speedPercent":95,"maxSpeedKmh":100}"""
        val reply = post("/plans", trip().trim().dropLast(1) + ",$settings}")

        assertEquals(200, reply.status.value, reply.bodyAsText())
        val created = reply.read<PlanResponse>()
        val asked = client.get("/api/v1/plans/${created.id}/trace").read<PlanTrace>().request
        assertEquals("2027-01-04T08:00:00Z", asked.departure.toString())
        assertEquals(ChargeStops.FEWER, asked.preferences.chargeStops)
        assertEquals(100.0, asked.preferences.maxSpeedKmh)
        assertEquals(setOf("Test"), asked.preferences.preferredNetworks)
    }

    @Test
    fun `the web page is there in every mode, and only it is open without the code`() {
        val files = listOf("/" to ContentType.Text.Html, "/app.js" to ContentType.Text.JavaScript, "/style.css" to ContentType.Text.CSS)
        server(mapOf("YABRP_TOKEN" to "made-up-token")) {
            for ((path, type) in files) {
                val reply = client.get(path)
                assertEquals(200, reply.status.value, path)
                assertTrue(reply.contentType()!!.match(type), "$path is ${reply.contentType()}")
            }
            assertEquals(401, client.get("/api/v1/status").status.value)
        }
    }

    @Test
    fun `the log has the plan ID and no places`() {
        val output = ByteArrayOutputStream()
        val out = System.out
        var id = ""
        System.setOut(PrintStream(output, true))
        try {
            server { id = post("/plans", trip()).read<PlanResponse>().id }
        } finally {
            System.setOut(out)
        }
        val lines = output.toString().lines().filter { id in it }.map { it.substringAfter(' ') } // without the time, which can look like a position
        assertNotEquals(0, lines.size, output.toString())
        assertTrue(lines.any { "ok" in it })
        for (place in listOf("59.9", "10.75", "61.1", "Oslo", "Lillehammer")) assertFalse(place in lines.joinToString().replace(id, ""), lines.toString())
    }

    @Test
    fun `no call writes a place into the log, also when it fails`() {
        val output = ByteArrayOutputStream()
        val out = System.out
        System.setOut(PrintStream(output, true))
        val line = Json.encodeToString(yabrp.shared.geo.encodePolyline(listOf(LatLon(60.5123, 11.0712), LatLon(61.0, 11.0712))))
        val world = externalSources(database, fake)
        val places = object : PlaceSearch {
            override suspend fun search(text: String) = if (text == "Hamar") listOf(Place("Hamar, Storgata 1", LatLon(60.7945, 11.0679), null)) else error("No place near 60.7945 for $text")
            override suspend fun at(position: LatLon) = error("Nothing at $position")
        }
        try {
            server(sources = ExternalSources(world.routes, world.elevation, world.weather, places)) {
                val plan = post("/plans", trip()).read<PlanResponse>()
                for ((path, body) in listOf(
                    "/destinations/search" to """{"text":"Hamar"}""", "/destinations/search" to """{"text":"Storgata"}""", "/places/at" to """{"lat":60.7945,"lon":11.0679}""",
                    "/road" to """{"places":[{"lat":60.5123,"lon":11.0712},{"lat":60.7945,"lon":11.0679}]}""", "/chargers" to """{"vehicleId":"vw-e-golf-2019","line":$line}""",
                    "/telemetry" to """[{"lat":60.7945,"lon":11.0679,"soc":50,"what":1},{"lat":60.7945,"soc":500}]""", "/plans/${plan.id}/links" to "{}",
                    "/plans/${plan.id}/replan" to """{"lat":60.5123,"lon":10.6,"batteryPercent":50}""", "/plans/${plan.id}/live" to """{"samples":[{"lat":60.5123,"lon":10.6,"soc":50}]}""",
                    "/plans" to """{"stops":[{"lat":60.7945,"lon":11.0679}],"wrong":1}""",
                )) post(path, body)
                client.get("/abrp/1/tlm/send?token=any&tlm=%7B%22soc%22%3A50%2C%22lat%22%3A60.7945%7D")
                client.get("/abrp/1/tlm/send?token=any&tlm=60.7945")
            }
        } finally {
            System.setOut(out)
        }
        val log = output.toString().lines().joinToString("\n") { it.substringAfter(' ') } // without the time, which can look like a position
        assertContains(log, "plan ")
        for (place in listOf("59.9", "10.75", "61.1", "60.79", "11.06", "60.51", "11.07", "Oslo", "Lillehammer", "Hamar", "Storgata")) assertFalse(place in log, "$place in\n${log.lines().filter { place in it }.take(3)}")
    }

    private fun withRoutes(routes: RouteSource) =
        externalSources(database, fake).let { ExternalSources(routes, it.elevation, it.weather, it.places) }
}
