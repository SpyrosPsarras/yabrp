package yabrp.server.weather

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.devsources.Pace
import yabrp.server.google.orFail
import yabrp.server.planner.LatLon
import yabrp.server.planner.SourceException
import yabrp.server.planner.Weather
import yabrp.server.planner.WeatherSource
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit.HOURS
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.days

/** Design 8.4 step 3. Open-Meteo counts each point as a call, against 600 a minute and 10,000 a day. */
private const val MAX_POINTS = 20
private const val MAX_A_DAY = 9_000

/**
 * Forecasts give the wind at 10 m. Over open land the wind grows with the logarithm of the height above 3 cm (the roughness of
 * grass), so at 1 m it is ln(1 / 0.03) / ln(10 / 0.03) = 0.6 of that. Without this, a tail wind promises too much range.
 */
private const val WIND_AT_CAR = 0.6

private val hourFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm").withZone(ZoneOffset.UTC)

/** The free Open-Meteo forecast, without a key. For non-commercial use, data under CC BY 4.0. */
class OpenMeteoWeather(private val http: HttpClient) : WeatherSource {
    private val budget = Pace(MAX_A_DAY, 1.days)
    override val credit = "Weather: Open-Meteo.com, CC BY 4.0"

    override suspend fun weather(points: List<LatLon>, times: List<Instant>): List<Weather> {
        require(points.size == times.size) { "Each point needs a time" }
        if (points.isEmpty()) return emptyList()
        val asked = minOf(points.size, MAX_POINTS)
        // A long line asks for points spread evenly over it. Each point then uses the nearest of them.
        val step = if (asked == 1) 1.0 else (points.size - 1.0) / (asked - 1)
        val sample = List(asked) { points[(it * step).roundToInt()] }

        if (budget.take(asked) != null) throw SourceException("WEATHER_UNAVAILABLE", "Open-Meteo is free for 10,000 places a day, and they are used up")
        return orFail("Open-Meteo", "WEATHER_UNAVAILABLE") {
            val reply = Json.parseToJsonElement(
                http.get("https://api.open-meteo.com/v1/forecast") {
                    parameter("latitude", sample.joinToString(",") { it.lat.toString() })
                    parameter("longitude", sample.joinToString(",") { it.lon.toString() })
                    parameter("hourly", "temperature_2m,wind_speed_10m,wind_direction_10m,precipitation")
                    parameter("wind_speed_unit", "ms")
                    parameter("timeformat", "unixtime")
                    parameter("start_hour", hourFormat.format(times.min().truncatedTo(HOURS)))
                    parameter("end_hour", hourFormat.format(nextHour(times.max())))
                }.bodyAsText(),
            )
            // One point gives an object, several give a list.
            val forecasts = (reply as? JsonArray ?: JsonArray(listOf(reply))).map { it.jsonObject.getValue("hourly").jsonObject }
            times.mapIndexed { index, time ->
                val hourly = forecasts[(index / step).roundToInt()]
                val hours = hourly.getValue("time").jsonArray.map { Instant.ofEpochSecond(it.jsonPrimitive.content.toLong()) }
                fun value(name: String, hour: Instant) = hourly.getValue(name).jsonArray[hours.indexOf(hour)].jsonPrimitive.double
                val nearest = time.plusSeconds(1800).truncatedTo(HOURS)
                Weather(
                    temperatureC = value("temperature_2m", nearest),
                    windMs = value("wind_speed_10m", nearest) * WIND_AT_CAR,
                    windFromDeg = value("wind_direction_10m", nearest),
                    // The rain of the hour that ends at this time.
                    rainMmPerHour = value("precipitation", nextHour(time)),
                )
            }
        }
    }

    private fun nextHour(time: Instant) = time.truncatedTo(HOURS).let { if (it == time) it else it.plus(1, HOURS) }
}
