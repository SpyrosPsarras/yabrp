package yabrp.server.api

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
import yabrp.server.planner.SourceException
import yabrp.server.planner.Weather
import yabrp.server.planner.WeatherSource
import yabrp.shared.api.LiveReply
import yabrp.shared.api.NoticeKind
import yabrp.shared.api.PlanResponse
import yabrp.shared.geo.decodePolyline
import yabrp.shared.geo.distanceM
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.PlanStatus
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A drive from a plan with a month or typed weather counts with the forecast from its first call (review R1 of version 10). */
class WeatherToTryTest {
    @TempDir
    lateinit var dir: Path

    private val fake = mapOf("YABRP_SOURCES" to "fake")
    private val database by lazy { Database(dir.resolve("test.db")).also { it.migrate() } }
    private var now = Instant.parse("2026-12-26T12:00:00Z")
    private var weatherUp = true
    private var weatherCalls = 0

    /** A cold winter day: -15 °C, no wind. */
    private val weather = object : WeatherSource {
        override suspend fun weather(points: List<LatLon>, times: List<Instant>): List<Weather> {
            weatherCalls++
            if (!weatherUp) throw SourceException("WEATHER_UNAVAILABLE", "No weather")
            return points.map { Weather(-15.0, 0.0, 0.0, 0.0) }
        }
    }

    private fun server(test: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val connectors = listOf(Connector(Plug.CCS2, 50.0, 2))
        val chargers = (0..12).flatMap { north -> (0..8).map { east -> LatLon(59.9 + north * 0.1, 10.5 + east * 0.1) } }
            .mapIndexed { i, place -> Charger("test:$i", "Hamar $i", place, null, connectors, "test", "Test chargers", null) }
        ChargerStore(database).replace("NO", chargers)
        val world = externalSources(database, fake)
        application { module(database, fake, ExternalSources(world.routes, world.elevation, weather, world.places), clock = { now }) }
        test()
    }

    private suspend inline fun <reified T> HttpResponse.read(): T = Json.decodeFromString(bodyAsText())

    private suspend fun ApplicationTestBuilder.post(path: String, body: String) =
        client.post("/api/v1$path") { contentType(ContentType.Application.Json); setBody(body) }

    private suspend fun ApplicationTestBuilder.plan(preferences: String) = post(
        "/plans",
        """{"stops":[{"lat":59.9111,"lon":10.7528,"label":"Oslo"},{"lat":61.1151,"lon":10.4663,"label":"Lillehammer"}],
            "startBatteryPercent":90,"vehicleId":"vw-e-golf-2019","preferences":$preferences}""",
    ).read<PlanResponse>()

    private fun sample(place: LatLon, soc: Double) = """{"utc":${now.epochSecond},"lat":${place.lat},"lon":${place.lon},"soc":$soc}"""

    private suspend fun ApplicationTestBuilder.live(id: String, vararg samples: String, version: Int = 0) =
        post("/plans/$id/live", """{"samples":[${samples.joinToString()}],"profileVersion":$version}""").read<LiveReply>()

    private val EnergyProfile.wh get() = airWh.sum() + rollWh.sum() + hillWh.sum() + heatWh.sum()

    @Test
    fun `Oslo to Lillehammer with July on a day of -15 degrees warns at the first call`() = server {
        val july = plan("""{"month":7}""")
        assertEquals(PlanStatus.OK, july.plan.status, july.plan.reason)
        assertTrue(july.plan.weatherToTry)
        assertFalse(july.plan.weatherIncluded)
        assertEquals(0, weatherCalls)

        val start = decodePolyline(july.plan.polyline).first()
        val first = live(july.id, sample(start, 90.0))
        assertEquals(1, weatherCalls)
        val cold = assertNotNull(first.profile, "the forecast comes with the first call")
        assertEquals(1, first.profileVersion)
        assertTrue(cold.wh > july.plan.profile!!.wh * 1.3, "${cold.wh} against ${july.plan.profile!!.wh}")
        val status = first.status!!
        assertTrue(status.notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }, "${status.notices}")
        // With the forecast the next one is due in 30 minutes.
        assertEquals(30 * 60, first.nextS)
    }

    @Test
    fun `without weather at the first call it asks again after a minute, and then every 30 minutes`() = server {
        val july = plan("""{"month":7}""")
        val start = decodePolyline(july.plan.polyline).first()
        weatherUp = false
        val first = live(july.id, sample(start, 90.0))
        assertNull(first.profile)
        assertEquals(1, weatherCalls)
        assertTrue(first.nextS!! in 30..60, "${first.nextS}")

        now = now.plusSeconds(30)
        assertNull(live(july.id, sample(start, 90.0)).profile)
        assertEquals(1, weatherCalls)

        weatherUp = true
        now = now.plusSeconds(31)
        assertNotNull(live(july.id, sample(start, 90.0)).profile)
        assertEquals(2, weatherCalls)

        now = now.plusSeconds(5 * 60)
        live(july.id, sample(start, 90.0), version = 1)
        assertEquals(2, weatherCalls)

        // A plan with the forecast needs no new one at its first call.
        val forecast = plan("{}")
        assertTrue(forecast.plan.weatherIncluded)
        assertFalse(forecast.plan.weatherToTry)
        val before = weatherCalls
        live(forecast.id, sample(start, 90.0))
        assertEquals(before, weatherCalls)
    }

    @Test
    fun `after a restart of the server a plan with own weather gets the forecast from its profile`() {
        var exact: EnergyProfile? = null
        var restored: LiveReply? = null
        var warm: EnergyProfile? = null
        var id = ""
        var start = LatLon(0.0, 0.0)
        server {
            // Two of the same plan, from an app of 9.1. The first gets the forecast while the road is in memory.
            val first = plan("""{"weather":{"temperatureC":30.0}}""")
            val second = plan("""{"weather":{"temperatureC":30.0}}""")
            start = decodePolyline(first.plan.polyline).first()
            exact = live(first.id, sample(start, 90.0)).profile
            id = second.id
            warm = second.plan.profile
        }
        server {
            now = now.plusSeconds(60)
            restored = live(id, sample(start, 90.0))
        }
        val new = assertNotNull(restored!!.profile, "no forecast after the restart")
        assertEquals(1, restored!!.profileVersion)
        assertTrue(new.wh > warm!!.wh * 1.3)
        // The same as with the whole road, within a few percent.
        for ((part, of) in listOf<Pair<String, (EnergyProfile) -> List<Int>>>("air" to { it.airWh }, "rolling" to { it.rollWh }, "heating" to { it.heatWh }, "hills" to { it.hillWh })) {
            assertEquals(of(exact!!).sum().toDouble(), of(new).sum().toDouble(), of(exact!!).sum() * 0.05 + 50, part)
        }
    }

    @Test
    fun `typed weather is for trying too`() = server {
        val warm = plan("""{"weather":{"temperatureC":20.0}}""")
        assertTrue(warm.plan.weatherToTry)
        assertNotNull(live(warm.id, sample(decodePolyline(warm.plan.polyline).first(), 90.0)).profile)
    }

    @Test
    fun `a whole drive with July where the car uses what -15 degrees cost warns from the start to the end`() = server {
        val july = plan("""{"month":7}""")
        val line = decodePolyline(july.plan.polyline)
        val along = line.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
        fun at(metres: Double): LatLon {
            val i = along.indexOfFirst { it >= metres }.coerceAtLeast(1)
            val share = ((metres - along[i - 1]) / (along[i] - along[i - 1]).coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
            return LatLon(line[i - 1].lat + (line[i].lat - line[i - 1].lat) * share, line[i - 1].lon + (line[i].lon - line[i - 1].lon) * share)
        }
        val first = live(july.id, sample(line.first(), 90.0))
        val cold = first.profile!!
        // The real car: the energy of the cold profile, piece by piece along the line.
        val pieceEnd = cold.lineM.runningFold(0.0) { sum, m -> sum + m }.drop(1)
        val pieceWh = cold.lineM.indices.map { cold.airWh[it] + cold.rollWh[it] + cold.hillWh[it] + cold.heatWh[it] }
        fun realPercent(metres: Double): Double {
            var wh = 0.0
            var from = 0.0
            for (i in pieceEnd.indices) {
                if (metres <= from) break
                wh += pieceWh[i] * ((minOf(metres, pieceEnd[i]) - from) / (pieceEnd[i] - from).coerceAtLeast(1.0))
                from = pieceEnd[i]
            }
            return 90 - wh / cold.batteryWh * 100
        }
        val realEnd = realPercent(along.last())
        assertTrue(realEnd < 5, "the cold day needs a charge: $realEnd")
        assertEquals(realEnd, first.status!!.endPercent!!, 5.0)

        // 90 km/h, a sample every 500 m, a call every 5 km, until the battery is nearly empty.
        var metres = 0.0
        var calls = 0
        while (metres + 5_000 < along.last() && realPercent(metres + 5_000) > 3) {
            val samples = (1..10).map {
                metres += 500
                now = now.plusSeconds(20)
                sample(at(metres), realPercent(metres).let { p -> Math.round(p).toDouble() })
            }
            val status = live(july.id, *samples.toTypedArray(), version = 1).status!!
            calls++
            assertTrue(status.notices.any { it.kind == NoticeKind.LOW_ARRIVAL || it.kind == NoticeKind.LOW_ON_THE_WAY }, "at $metres m: ${status.notices}")
            assertEquals(realEnd, status.endPercent!!, 5.0, "at $metres m")
        }
        assertTrue(calls > 10, "$calls calls")
    }
}
