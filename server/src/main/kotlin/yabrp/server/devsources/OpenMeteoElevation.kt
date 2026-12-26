package yabrp.server.devsources

import io.ktor.client.HttpClient
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import yabrp.server.google.orFail
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.LatLon
import java.nio.file.Path
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds

private const val NAME = "Open-Meteo elevation"
private const val POINTS_PER_CALL = 100

/** Open-Meteo counts each point as a call and allows 600 a minute and 10,000 a day. The rest of the minute is for the weather. */
private const val POINTS_PER_MINUTE = 500

/** Leaves room in the same minute for the detours to the chargers. */
private const val POINTS_PER_LINE = 400

/**
 * Heights from the 90 m Copernicus model, without a key. For non-commercial use, data under CC BY 4.0.
 * https://open-meteo.com/en/terms
 */
class OpenMeteoElevation(http: HttpClient, cache: Path? = null) : ElevationSource {
    override val credit = "Heights: Open-Meteo.com, CC BY 4.0, from the Copernicus DEM"
    private val server = PublicServer(NAME, http, Pace(POINTS_PER_MINUTE, 60.seconds), cache)

    // shortcut: a line of more than 400 points gets 400 real heights and straight slopes between them, about one per km
    // from Oslo to Trondheim. Google mode asks for every point. Use another service if test plans need finer hills.
    override suspend fun elevations(points: List<LatLon>): List<Double> {
        if (points.size <= POINTS_PER_LINE) return ask(points)
        val asked = List(POINTS_PER_LINE) { (it * (points.size - 1.0) / (POINTS_PER_LINE - 1)).roundToInt() }
        val heights = ask(asked.map { points[it] })
        val along = points.zipWithNext(::distanceM).runningFold(0.0, Double::plus)
        return buildList {
            for (i in 1 until asked.size) {
                val (from, to) = asked[i - 1] to asked[i]
                val length = along[to] - along[from]
                for (index in from until to) {
                    val share = if (length == 0.0) 0.0 else (along[index] - along[from]) / length
                    add(heights[i - 1] + share * (heights[i] - heights[i - 1]))
                }
            }
            add(heights.last())
        }
    }

    private suspend fun ask(points: List<LatLon>) = points.chunked(POINTS_PER_CALL).flatMap { part ->
        val lat = part.joinToString(",") { it.lat.toString() }
        val lon = part.joinToString(",") { it.lon.toString() }
        val reply = server.get("https://api.open-meteo.com/v1/elevation?latitude=$lat&longitude=$lon", units = part.size)
        orFail(NAME) { reply.getValue("elevation").jsonArray.map { it.jsonPrimitive.double }.also { check(it.size == part.size) } }
    }
}
