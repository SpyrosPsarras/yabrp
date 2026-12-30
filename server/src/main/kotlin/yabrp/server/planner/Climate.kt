package yabrp.server.planner

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt

private const val DEGREES_PER_CELL = 2.5
private const val COLUMNS = 144
private const val ROWS = 73

/**
 * Together these cost as much as the weather of four days in five at most, in December in Aalborg, Hamburg, Bonn, Munich, Oslo and
 * Trondheim, within 5 Wh/km. Worked out from the mean wind speeds of the same reanalysis, wind from any side and days that differ by
 * 4 °C. At 110 km/h the head wind costs 12 Wh/km and the cold 4. 5 °C and 3 m/s would be one day in twenty.
 */
private const val COLDER_C = 3
private const val HEAD_WIND_MS = 1.5

/**
 * Careful weather for a plan without a forecast: colder than usual for the place and the month, with a head wind.
 * climate.txt has the mean temperature of 1991 to 2020 from the NCEP/NCAR reanalysis of NOAA: for each month 73 lines from north
 * to south with 144 places from Greenwich to the east. A letter is the temperature plus 80.
 */
internal object Climate {
    const val CREDIT = "Climate: NCEP/NCAR Reanalysis, NOAA PSL, Boulder, Colorado, USA, https://psl.noaa.gov"

    private val lines by lazy {
        checkNotNull(Climate::class.java.classLoader.getResourceAsStream("climate.txt")) { "climate.txt is missing" }.bufferedReader().use { it.readLines() }
    }

    fun meanC(place: LatLon, month: Int): Int {
        val row = ((90 - place.lat) / DEGREES_PER_CELL).roundToInt().coerceIn(0, ROWS - 1)
        val column = (place.lon / DEGREES_PER_CELL).roundToInt().mod(COLUMNS)
        return lines[(month - 1) * ROWS + row][column].code - 80
    }

    /** At the same 20 places as a forecast. */
    fun along(track: Track, start: Instant): List<Pair<LatLon, Weather>> {
        val month = month(start)
        return track.weatherSamples(0).map { i ->
            val from = minOf(i, track.points.lastIndex - 1)
            val heading = headingDeg(track.points[from], track.points[from + 1])
            track.points[i] to Weather(meanC(track.points[i], month) - COLDER_C.toDouble(), HEAD_WIND_MS, heading, 0.0)
        }
    }

    fun note(start: Instant) = "There is no weather forecast. This plan is careful: " +
        "$COLDER_C °C colder than usual in ${java.time.Month.of(month(start)).getDisplayName(TextStyle.FULL, Locale.ENGLISH)}, with a light head wind"

    private fun month(time: Instant) = time.atZone(ZoneOffset.UTC).monthValue
}
