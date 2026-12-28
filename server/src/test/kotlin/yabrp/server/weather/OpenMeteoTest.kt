package yabrp.server.weather

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import yabrp.server.planner.LatLon
import yabrp.server.planner.SourceException
import yabrp.server.planner.Weather
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** All replies are made up, in the format of Open-Meteo's documentation. */
class OpenMeteoTest {
    private val requests = mutableListOf<HttpRequestData>()
    private val start = Instant.parse("2026-07-10T08:00:00Z")

    @Test
    fun `each point gets the weather of the hour the car passes it`() {
        val times = listOf(start.plusSeconds(10 * 60), start.plusSeconds(100 * 60))

        val weather = runBlocking { source().weather(listOf(LatLon(59.9, 10.7), LatLon(63.4, 10.4)), times) }

        // The made-up temperature is the latitude plus the hour. Rain covers the hour before its time stamp.
        // 5 m/s at 10 m height is 3 m/s at the car.
        assertEquals(listOf(Weather(59.9 + 8, 3.0, 90.0, 9.0), Weather(63.4 + 10, 3.0, 90.0, 10.0)), weather)
        val asked = requests.single().url.parameters
        assertEquals("2026-07-10T08:00", asked["start_hour"])
        assertEquals("2026-07-10T10:00", asked["end_hour"])
        assertEquals("ms", asked["wind_speed_unit"])
    }

    @Test
    fun `one point works, although the reply is then not a list`() {
        val weather = runBlocking { source().weather(listOf(LatLon(59.9, 10.7)), listOf(start)) }

        assertEquals(listOf(Weather(59.9 + 8, 3.0, 90.0, 8.0)), weather)
    }

    @Test
    fun `a long line is one call with 20 points, and every point gets the nearest one`() {
        val points = List(100) { LatLon(50.0 + it / 10.0, 10.0) }

        val weather = runBlocking { source().weather(points, List(100) { start }) }

        assertEquals(20, requests.single().url.latitudes().size)
        assertEquals(100, weather.size)
        for ((point, value) in points zip weather) assertEquals(point.lat + 8, value.temperatureC, absoluteTolerance = 0.31)
    }

    @Test
    fun `no points need no call`() {
        assertEquals(emptyList(), runBlocking { source().weather(emptyList(), emptyList()) })
        assertEquals(0, requests.size)
    }

    @Test
    fun `it stops before the daily limit of the free service`() {
        val source = source()
        val line = List(20) { LatLon(59.0 + it, 10.7) }
        // Each place counts as a call.
        repeat(450) { runBlocking { source.weather(line, line.map { start }) } }
        val error = assertFailsWith<SourceException> { runBlocking { source.weather(line, line.map { start }) } }
        assertEquals("WEATHER_UNAVAILABLE", error.code)
        assertEquals(450, requests.size)
    }

    @Test
    fun `every failure is WEATHER_UNAVAILABLE`() {
        val replies = listOf(
            400 to """{"error":true,"reason":"Parameter 'start_hour' is out of allowed range"}""",
            429 to """{"error":true,"reason":"Minutely API request limit exceeded."}""",
            502 to "<html>",
            200 to """{"hourly":{}}""",
        )
        for ((status, reply) in replies) {
            val http = HttpClient(MockEngine { respond(reply, HttpStatusCode.fromValue(status)) })
            val error = assertFailsWith<SourceException> {
                runBlocking { OpenMeteoWeather(http).weather(listOf(LatLon(59.9, 10.7)), listOf(start)) }
            }
            assertEquals("WEATHER_UNAVAILABLE", error.code)
        }
    }

    private fun Url.latitudes() = parameters["latitude"]!!.split(",").map { it.toDouble() }

    private fun source() = OpenMeteoWeather(
        HttpClient(
            MockEngine { request ->
                requests += request
                val from = Instant.parse(request.url.parameters["start_hour"] + ":00Z")
                val to = Instant.parse(request.url.parameters["end_hour"] + ":00Z")
                val times = generateSequence(from) { it.plusSeconds(3600) }.takeWhile { it <= to }.toList()
                val hours = times.map { (it.epochSecond / 3600 % 24).toInt() }
                val places = request.url.latitudes().map { lat ->
                    """{"hourly":{"time":${times.map { it.epochSecond }},"temperature_2m":${hours.map { lat + it }},
                    "wind_speed_10m":${hours.map { 5 }},"wind_direction_10m":${hours.map { 90 }},"precipitation":$hours}}"""
                }
                respond(places.singleOrNull() ?: places.toString())
            },
        ),
    )
}
