package yabrp.server.api

import io.ktor.client.request.delete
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
import yabrp.server.planner.Landing
import yabrp.server.planner.LatLon
import yabrp.server.planner.Plug
import yabrp.server.planner.Route
import yabrp.server.planner.RouteLeg
import yabrp.server.planner.RouteOptions
import yabrp.server.planner.RouteSource
import yabrp.server.planner.RouteStep
import yabrp.server.planner.SourceException
import yabrp.server.planner.Weather
import yabrp.server.planner.WeatherSource
import yabrp.server.plans.PlanTrace
import yabrp.shared.api.ApiError
import yabrp.shared.api.DriveDetails
import yabrp.shared.api.DriveSummary
import yabrp.shared.api.LatestSample
import yabrp.shared.api.LiveReply
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.api.TelemetryReply
import yabrp.shared.car.CarSettings
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.live.StepKind
import yabrp.shared.plan.PlanStatus
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The calls of a phone during a trip, on the made-up world of YABRP_SOURCES=fake. */
class LiveApiTest {
    @TempDir
    lateinit var dir: Path

    private val fake = mapOf("YABRP_SOURCES" to "fake")
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private var now = Instant.parse("2026-12-26T12:00:00Z")
    private var wind = 3.0
    private var weatherCalls = 0

    private val weather = object : WeatherSource {
        override suspend fun weather(points: List<LatLon>, times: List<Instant>): List<Weather> {
            weatherCalls++
            if (wind < 0) throw SourceException("WEATHER_UNAVAILABLE", "No weather")
            return points.map { Weather(10.0, wind, 0.0, 0.0) }
        }
    }

    private fun server(routes: RouteSource? = null, test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val connectors = listOf(Connector(Plug.CCS2, 50.0, 2))
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
            .mapIndexed { i, place -> Charger("test:$i", "Hamar $i", place, null, connectors, "test", "Test chargers", null) }
        ChargerStore(database).replace("NO", chargers)
        val world = externalSources(database, fake)
        application { module(database, fake, ExternalSources(routes ?: world.routes, world.elevation, weather, world.places), clock = { now }) }
        test()
    }

    private suspend inline fun <reified T> HttpResponse.read(): T = Json.decodeFromString(bodyAsText())

    private suspend fun ApplicationTestBuilder.post(path: String, body: String) =
        client.post("/api/v1$path") { contentType(ContentType.Application.Json); setBody(body) }

    private suspend fun ApplicationTestBuilder.plan(): PlanResponse = post(
        "/plans",
        """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":60.5,"lon":10.9,"label":"Lunch"},{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],
            "startBatteryPercent":90,"vehicleId":"vw-e-golf-2019"}""",
    ).read<PlanResponse>().also { assertEquals(PlanStatus.OK, it.plan.status, it.plan.reason) }

    private fun sample(place: LatLon, soc: Number, more: String = "") = """{"utc":${now.epochSecond},"lat":${place.lat},"lon":${place.lon},"soc":$soc$more}"""

    private suspend fun ApplicationTestBuilder.live(id: String, vararg samples: String, version: Int = 0) =
        post("/plans/$id/live", """{"samples":[${samples.joinToString()}],"profileVersion":$version}""")

    @Test
    fun `live samples give the battery, what the plan expected and the arrivals`() = server {
        val made = plan()
        val line = decodePolyline(made.plan.polyline)
        val reply = live(made.id, sample(line.first(), 88, ""","tyres":"new","is_charging":0,"power":12.5""")).read<LiveReply>()

        assertEquals(made.id, reply.planId)
        assertEquals(88.0, reply.status!!.batteryPercent)
        assertEquals(90.0, reply.status!!.expectedPercent)
        assertEquals(made.plan.stops.drop(1).map { it.name }, reply.status!!.stops.map { it.name })
        val next = reply.status!!.stops.first()
        assertEquals(next.plannedPercent - 2, next.arrivalPercent, 0.2)
        assertEquals(0, reply.droppedSamples)
        assertNull(reply.profile)

        now = now.plusSeconds(5)
        val second = live(made.id, sample(line.first(), 88), """{"utc":${now.epochSecond - 60},"soc":80}""", """{"soc":-6}""").read<LiveReply>()
        assertEquals(2, second.droppedSamples)
    }

    @Test
    fun `samples that a phone sends again count once`() = server {
        val made = plan()
        val line = decodePolyline(made.plan.polyline)
        // A battery value and the position of the same second, in samples of their own as the phone sends them.
        val batch = arrayOf("""{"utc":${now.epochSecond},"soc":40}""", """{"utc":${now.epochSecond},"lat":${line[1].lat},"lon":${line[1].lon}}""")
        assertEquals(0, live(made.id, *batch).read<LiveReply>().droppedSamples)
        // The answer got lost.
        assertEquals(2, live(made.id, *batch).read<LiveReply>().droppedSamples)
    }

    @Test
    fun `an unknown plan, an old plan and a wrong body say so`() = server {
        assertEquals(404, live("none").status.value)
        assertEquals(404, post("/plans/none/replan", """{"lat":60.0,"lon":10.0,"batteryPercent":50}""").status.value)
        val made = plan()
        val noRoad = post("/plans", """{"stops":[{"lat":59.9111,"lon":10.7528},{"lat":61.1151,"lon":10.4663}],"startBatteryPercent":4,"vehicleId":"vw-e-golf-2019"}""").read<PlanResponse>()
        val refused = live(noRoad.id)
        assertEquals(409, refused.status.value)
        assertEquals("NO_LIVE", refused.read<ApiError>().code)
        assertEquals(400, post("/plans/${made.id}/live", "{}").status.value)
        assertEquals(400, live(made.id, *Array(1_001) { """{"soc":50}""" }).status.value)
        assertEquals(400, post("/plans/${made.id}/replan", """{"lat":95.0,"lon":10.0,"batteryPercent":50}""").status.value)
        now = now.plusSeconds(25 * 3600)
        assertEquals(409, live(made.id).status.value)
    }

    @Test
    fun `new weather comes at most every 30 minutes, and goes to the caller once`() = server {
        val made = plan()
        val line = decodePolyline(made.plan.polyline)
        val asked = weatherCalls
        wind = 12.0
        now = now.plusSeconds(29 * 60)
        assertNull(live(made.id, sample(line[0], 90)).read<LiveReply>().profile)
        assertEquals(asked, weatherCalls)

        now = now.plusSeconds(120)
        val first = live(made.id, sample(line[1], 90)).read<LiveReply>()
        assertEquals(asked + 1, weatherCalls)
        assertEquals(1, first.profileVersion)
        assertTrue(first.profile!!.airWh.sum() > made.plan.profile!!.airWh.sum())
        assertTrue(first.status!!.why!!.weather < -1, "${first.status!!.why}")

        now = now.plusSeconds(60)
        assertNull(live(made.id, sample(line[2], 90), version = 1).read<LiveReply>().profile)
        assertNotNull(live(made.id, version = 0).read<LiveReply>().profile)

        // A failed call waits too.
        wind = -1.0
        now = now.plusSeconds(31 * 60)
        assertEquals(1, live(made.id, version = 1).read<LiveReply>().profileVersion)
        live(made.id, version = 1)
        assertEquals(asked + 2, weatherCalls)
    }

    @Test
    fun `a replan starts here, drops the stops that are behind and keeps the others`() = server {
        val made = plan()
        val line = decodePolyline(made.plan.polyline)
        suspend fun names(place: LatLon): Pair<PlanResponse, List<String>> {
            val reply = post("/plans/${made.id}/replan", """{"lat":${place.lat},"lon":${place.lon},"batteryPercent":80,"correction":{"driving":1.2,"speed":1.1,"trust":0.8}}""").read<PlanResponse>()
            return reply to reply.plan.stops.filter { it.charger == null }.map { it.name }
        }
        val (early, earlyNames) = names(line[line.size / 5])
        assertEquals(PlanStatus.OK, early.plan.status, early.plan.reason)
        assertEquals(listOf("Lunch", "Lillehammer"), earlyNames.drop(1))
        assertEquals(80.0, early.plan.stops.first().departurePercent)
        assertEquals(1.2, early.plan.correction.driving, 0.01)
        assertEquals(1.1, early.plan.correction.speed)

        val (late, lateNames) = names(line[line.size * 4 / 5])
        assertEquals(listOf("Lillehammer"), lateNames.drop(1))
        // The new plan can go on live.
        val status = live(late.id, sample(line[line.size * 4 / 5], 80)).read<LiveReply>().status!!
        assertEquals(1.2, status.correction.driving, 0.01)

        val trace = client.get("/api/v1/plans/${late.id}/trace").read<PlanTrace>()
        assertEquals(made.id, trace.replanOf)
        assertEquals(1.2, trace.correction.driving, 0.01)
        val steps = client.get("/api/v1/plans/${made.id}/trace").read<PlanTrace>().live
        assertEquals(2, steps.count { it.kind == StepKind.REPLAN })
        assertContains(steps.last { it.kind == StepKind.REPLAN }.detail, late.id)
    }

    @Test
    fun `a replan leaves out the stop that the driver took out, and no other`() = server {
        val made = post(
            "/plans",
            """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":60.3,"lon":10.8,"label":"Shop"},{"lat":60.5,"lon":10.9,"label":"Lunch"},{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],
                "startBatteryPercent":90,"vehicleId":"vw-e-golf-2019"}""",
        ).read<PlanResponse>()
        val here = decodePolyline(made.plan.polyline).let { it[it.size / 20] }
        suspend fun without(name: String) = post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":85,"leaveOut":${made.plan.stops.indexOfFirst { it.name == name }}}""").read<PlanResponse>()
        assertEquals(listOf("Shop", "Lillehammer"), without("Lunch").plan.stops.drop(1).filter { it.charger == null }.map { it.name })
        assertEquals(listOf("Lunch", "Lillehammer"), without("Shop").plan.stops.drop(1).filter { it.charger == null }.map { it.name })
        assertEquals(listOf("Shop", "Lunch", "Lillehammer"), without("Lillehammer").plan.stops.drop(1).filter { it.charger == null }.map { it.name }, "the destination stays")
    }

    @Test
    fun `back to a stop of the trip is that stop, and not one more`() = server {
        val made = plan()
        val here = decodePolyline(made.plan.polyline).let { it[it.size / 5] }
        val lunch = made.plan.stops.single { it.name == "Lunch" }
        val back = post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":80,"via":{"lat":${lunch.lat},"lon":${lunch.lon},"label":"Lunch"}}""").read<PlanResponse>()
        assertEquals(PlanStatus.OK, back.plan.status, back.plan.reason)
        assertEquals(1, back.plan.stops.count { it.name == "Lunch" }, "${back.plan.stops.map { it.name }}")
    }

    @Test
    fun `leaving the route asks for a replan, and the new plan starts from there`() = server {
        val made = plan()
        val line = decodePolyline(made.plan.polyline)
        live(made.id, sample(line[20], 88))
        val away = LatLon(line[25].lat, line[25].lon - 0.05)
        now = now.plusSeconds(120)
        val first = sample(away, 87)
        now = now.plusSeconds(5)
        val reply = live(made.id, first, sample(away, 87)).read<LiveReply>()
        assertTrue(reply.status!!.offRoute && reply.status!!.replan)
        assertEquals(NoticeKind.OFF_ROUTE, reply.status!!.notices.single().kind)

        val rest = post("/plans/${made.id}/replan", """{"lat":${away.lat},"lon":${away.lon},"batteryPercent":87}""").read<PlanResponse>()
        assertEquals(PlanStatus.OK, rest.plan.status, rest.plan.reason)
        assertTrue("Lunch" in rest.plan.stops.map { it.name })
        assertFalse(live(rest.id, sample(away, 87)).read<LiveReply>().status!!.offRoute)
    }

    @Test
    fun `a new plan and a replan made on the water start at the port, and the car is not off the route`() {
        val port = LatLon(60.1, 10.75)
        val water = LatLon(60.1, 10.65)
        val sea = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
                val legs = waypoints.zipWithNext { a, b -> distanceM(a, b).let { RouteLeg(it, it / 25, it / 25, listOf(RouteStep(it, it / 25, listOf(a, b)))) } }
                return Route(waypoints, legs)
            }

            override suspend fun landing(here: LatLon, headingDeg: Double?, next: LatLon) = if (distanceM(here, water) < 3_000) Landing(if (headingDeg == null) "A - B" else "", port, 900.0) else null
        }
        server(sea) {
            fun body(stop: LatLon) = """{"stops":[{"lat":${stop.lat},"lon":${stop.lon}},{"lat":60.9,"lon":10.75}],"startBatteryPercent":80,"vehicleId":"vw-e-golf-2019"}"""
            val made = post("/plans", body(water)).read<PlanResponse>()
            val again = post("/plans/${made.id}/replan", """{"lat":${water.lat},"lon":${water.lon},"batteryPercent":80,"headingDeg":90}""").read<PlanResponse>()
            for (plan in listOf(made, again)) {
                assertEquals(PlanStatus.OK, plan.plan.status, plan.plan.reason)
                assertTrue(plan.plan.startsOnShip)
                assertEquals(port.lon, plan.plan.stops.first().lon, 1e-6)
                assertEquals(80.0, plan.plan.stops.first().departurePercent)
                // Many ferries on the map have no name.
                assertTrue((if (plan === made) "the ferry A - B. " else "on a ferry. ") in plan.plan.note!! && "15 minutes" in plan.plan.note!!, plan.plan.note)
                val request = client.get("/api/v1/plans/${plan.id}/trace").read<PlanTrace>().request
                assertEquals(now.epochSecond + 900.0, request.departure!!.epochSeconds.toDouble(), 5.0)
            }
            repeat(12) { i ->
                now = now.plusSeconds(60)
                val status = live(again.id, sample(water.copy(lon = water.lon + i * 0.008), 80)).read<LiveReply>().status!!
                assertTrue(!status.offRoute && !status.replan && status.notices.isEmpty(), "minute $i $status")
                assertEquals(80.0, status.batteryPercent)
            }
            // The car drives off the ship.
            now = now.plusSeconds(120)
            assertFalse(live(again.id, sample(LatLon(60.12, 10.75), 80)).read<LiveReply>().status!!.onFerry)
            assertFalse(post("/plans", body(LatLon(60.1, 10.76))).read<PlanResponse>().plan.startsOnShip)
        }
    }

    @Test
    fun `on board, a replan starts at the other port when the ship gets there`() {
        val withFerry = object : RouteSource {
            override suspend fun route(waypoints: List<LatLon>, options: RouteOptions): Route {
                val legs = waypoints.zipWithNext { a, b ->
                    fun place(lat: Double) = LatLon(lat, a.lon + (b.lon - a.lon) * (lat - a.lat) / (b.lat - a.lat))
                    val cuts = (listOf(a.lat, b.lat) + listOf(60.1, 60.4).filter { it > a.lat && it < b.lat }).sorted()
                    val steps = cuts.zipWithNext { from, to ->
                        val metres = distanceM(place(from), place(to))
                        val sea = from >= 60.1 && to <= 60.4
                        RouteStep(metres, if (sea) 7200.0 * (to - from) / 0.3 else metres / 25, listOf(place(from), place(to)), sea, if (sea) "A - B" else null)
                    }
                    steps.sumOf { it.staticDurationS }.let { RouteLeg(steps.sumOf { step -> step.distanceM }, it, it, steps) }
                }
                return Route(waypoints, legs)
            }
        }
        server(withFerry) {
            val made = plan()
            assertEquals("A - B", made.plan.stops.flatMap { it.ferries }.single().name)
            val port = made.plan.stops.flatMap { it.ferries }.single()
            fun ship(part: Double) = LatLon(port.fromLat + (port.toLat - port.fromLat) * part, port.fromLon + (port.toLon - port.fromLon) * part)
            live(made.id, sample(ship(0.0), 80))
            now = now.plusSeconds(3600)
            // Half way, and 5 km beside the straight line.
            val here = ship(0.5).let { it.copy(lon = it.lon + 0.09) }
            val status = live(made.id, sample(here, 80)).read<LiveReply>().status!!
            assertTrue(status.onFerry && !status.offRoute && !status.replan, "$status")

            val rest = post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":80}""").read<PlanResponse>()
            assertEquals(PlanStatus.OK, rest.plan.status, rest.plan.reason)
            assertEquals(60.4, rest.plan.stops.first().lat, 0.001)
            assertEquals(emptyList(), rest.plan.stops.flatMap { it.ferries })
            assertTrue("Lunch" in rest.plan.stops.map { it.name })
            val request = client.get("/api/v1/plans/${rest.id}/trace").read<PlanTrace>().request
            assertEquals(now.epochSecond + 3600.0, request.departure!!.epochSeconds.toDouble(), 300.0)
            // Still at sea, and the new plan is quiet.
            now = now.plusSeconds(60)
            assertFalse(live(rest.id, sample(here, 80), sample(here, 80)).read<LiveReply>().status!!.replan)
        }
    }

    @Test
    fun `telemetry keeps the newest battery value`() = server {
        assertEquals(204, client.get("/api/v1/telemetry/latest").status.value)
        val t = now.epochSecond
        val reply = post("/telemetry", """[{"utc":$t,"soc":61.5,"lat":60.0,"lon":10.0,"note":"x"},{"utc":${t - 60},"soc":70},{"soc":130},{"utc":${t - 5},"power":3}]""").read<TelemetryReply>()
        assertEquals(TelemetryReply(accepted = 3, dropped = 1), reply)
        now = now.plusSeconds(90)
        val latest = client.get("/api/v1/telemetry/latest").read<LatestSample>()
        assertEquals(61.5, latest.sample.soc)
        assertEquals(90, latest.ageS)
        // Nobody needs to know where the car stands.
        assertNull(latest.sample.lat)

        // A sample without a time is from now. Live samples count too.
        post("/telemetry", """[{"soc":60}]""")
        assertEquals(60.0, client.get("/api/v1/telemetry/latest").read<LatestSample>().sample.soc)
        val made = plan()
        now = now.plusSeconds(10)
        live(made.id, sample(decodePolyline(made.plan.polyline).first(), 59))
        assertEquals(59.0, client.get("/api/v1/telemetry/latest").read<LatestSample>().sample.soc)
        // A clock that is far ahead must not block the real values.
        post("/telemetry", """[{"utc":${t + 999_999},"soc":10}]""")
        assertEquals(59.0, client.get("/api/v1/telemetry/latest").read<LatestSample>().sample.soc)
    }

    @Test
    fun `the server keeps each drive with what the plan expected, and forgets it on request`() = server {
        assertEquals("[]", client.get("/api/v1/drives").bodyAsText())
        val made = plan()
        val line = decodePolyline(made.plan.polyline)
        live(made.id, sample(line.first(), 90))
        now = now.plusSeconds(600)
        val there = live(made.id, sample(line[line.size / 3], 80)).read<LiveReply>().status!!

        val drive = client.get("/api/v1/drives").read<List<DriveSummary>>().single()
        assertEquals(made.id, drive.id)
        assertEquals("Oslo" to "Lillehammer", drive.from to drive.to)
        assertEquals(90.0 to there.batteryPercent, drive.startPercent to drive.endPercent)
        assertEquals(there.expectedPercent, drive.endExpectedPercent)
        val points = client.get("/api/v1/drives/${made.id}").read<DriveDetails>().points
        assertEquals(2, points.size)
        assertTrue(points.last().metres > 10_000, "${points.last()}")

        assertEquals(204, client.delete("/api/v1/drives/${made.id}").status.value)
        assertEquals(404, client.get("/api/v1/drives/${made.id}").status.value)
        assertEquals(404, client.delete("/api/v1/drives/${made.id}").status.value)
        assertEquals(204, client.delete("/api/v1/drives").status.value)
    }

    @Test
    fun `a slow fast charge of a car that tells its power makes the curve slower`() = server {
        plan()
        val t = now.epochSecond - 600
        // 19 kW from 20%, half of what the curve of the e-Golf gives.
        val charge = (0..12).joinToString { """{"utc":${t + it * 30},"soc":${20 + it * 0.5},"power":-19,"is_charging":1,"is_dcfc":1}""" }
        post("/telemetry", "[$charge]")
        assertNull(client.get("/api/v1/vehicles/vw-e-golf-2019/settings").read<CarSettings>().charge)
        post("/telemetry", """[{"utc":${t + 420},"soc":26,"is_charging":0}]""")
        val learned = client.get("/api/v1/vehicles/vw-e-golf-2019/settings").read<CarSettings>()
        assertEquals(0.95, learned.charge!!.factor, 1e-9)
        assertEquals(0.95, learned.values().chargeFactor!!, 1e-9)
    }

    @Test
    fun `the log shows corrections and replans and no places`() {
        val output = ByteArrayOutputStream()
        val out = System.out
        var ids = emptyList<String>()
        System.setOut(PrintStream(output, true))
        try {
            server {
                val made = plan()
                val line = decodePolyline(made.plan.polyline)
                // 10 km in 10 minutes for 7 points.
                for (i in 0..40) {
                    live(made.id, sample(line[i], 90 - i / 6))
                    now = now.plusSeconds(15)
                }
                val here = line[40]
                val rest = post("/plans/${made.id}/replan", """{"lat":${here.lat},"lon":${here.lon},"batteryPercent":83}""").read<PlanResponse>()
                ids = listOf(made.id, rest.id)
            }
        } finally {
            System.setOut(out)
        }
        val lines = output.toString().lines().filter { line -> ids.any { it in line } }.map { it.substringAfter(' ') } // without the time, which can look like a position
        assertTrue(lines.any { "correction" in it }, lines.joinToString("\n"))
        assertTrue(lines.any { "replan" in it && ids[1] in it })
        val text = ids.fold(lines.joinToString("\n")) { all, id -> all.replace(id, "") }
        for (place in listOf("59.9", "60.0", "10.7", "10.8", "Oslo", "Lunch", "Lillehammer", "Hamar")) assertFalse(place in text, "$place in $text")
    }

    @Test
    fun `forgetting a drive takes all samples that came with it, and none from before`() = server {
        fun samples() = database.read { db -> db.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM sample").use { row -> row.next(); row.getInt(1) } } }
        assertEquals(1, post("/telemetry", """[{"utc":${now.epochSecond - 3600},"soc":95}]""").read<TelemetryReply>().accepted)
        val made = plan()
        val home = decodePolyline(made.plan.polyline).first()
        // Three minutes at once, as after a time without a signal.
        val batch = (1..3).map { now = now.plusSeconds(60); sample(home, 90) }
        live(made.id, *batch.toTypedArray())
        now = now.plusSeconds(60)
        live(made.id, sample(home, 90))
        assertEquals(5, samples())
        val drive = client.get("/api/v1/drives").read<List<DriveSummary>>().single()
        assertEquals(204, client.delete("/api/v1/drives/${drive.id}").status.value)
        assertEquals(1, samples(), "the one from before the plan")
    }
}
