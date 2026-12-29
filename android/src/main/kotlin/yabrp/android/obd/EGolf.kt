package yabrp.android.obd

import yabrp.shared.api.LiveSample
import kotlin.math.roundToInt

/**
 * What the battery controller of an e-Golf 2019 gives, with the formulas of design 11.6. [decode] gets the bytes after the identifier
 * and returns null for a value that cannot be true.
 */
enum class Value(val did: String, private val size: Int, private val possible: ClosedFloatingPointRange<Double>, private val formula: (List<Int>) -> Double) {
    /** 0 standby, 1 on, 2 balancing, 3 and 4 AC charging, 5 error, 6 DC charging, 7 starting. */
    MODE("7448", 1, 0.0..255.0, { it[0].toDouble() }),

    /** % of the whole battery. A car that is off can answer 00 or FE, which are -6% and 106% on the dashboard. */
    BATTERY("028C", 1, 5.8..96.0, { it[0] / 2.5 }),
    VOLTAGE("1E3B", 2, 200.0..400.0, { word(it) / 4.0 }),

    /** Positive out of the battery. The car counts the other way. The motor has 100 kW, which is over 300 A. */
    CURRENT("1E3D", 2, -400.0..400.0, { (2044 - word(it)) / 4.0 }),
    TEMPERATURE_MAX("1E0E", 2, -50.0..80.0, { word(it).toShort() / 64.0 }),
    TEMPERATURE_MIN("1E0F", 2, -50.0..80.0, { word(it).toShort() / 64.0 }),
    ODOMETER("02BD", 4, 0.0..2_000_000.0, { (it[1] * 65536 + it[2] * 256 + it[3]).toDouble() }),

    /** Ah */
    CAPACITY("74CB", 2, 1.0..150.0, { word(it) * 0.01 }),
    ;

    fun decode(bytes: List<Int>): Double? = if (bytes.size < size) null else formula(bytes).takeIf { it in possible }
}

private fun word(bytes: List<Int>) = bytes[0] * 256 + bytes[1]

// The line from battery % to dashboard %. Correct these two numbers after the test drive (design 11.6).
private const val DASHBOARD_FACTOR = 51.0 / 46
private const val DASHBOARD_OFFSET = -6.4
const val DASHBOARD_FORMULA = "x 51 / 46 - 6.4"

fun dashboardPercent(battery: Double): Double = ((battery * DASHBOARD_FACTOR + DASHBOARD_OFFSET) * 10).roundToInt().div(10.0).coerceIn(0.0, 100.0)

const val MODE_ON = 1
const val MODE_DC = 6
private const val NEW_CAPACITY_AH = 111.0

fun liveSample(utcMs: Long, mode: Int, values: Map<Value, Double>): LiveSample {
    val voltage = values[Value.VOLTAGE]
    val current = values[Value.CURRENT]
    val temperatures = listOfNotNull(values[Value.TEMPERATURE_MAX], values[Value.TEMPERATURE_MIN])
    return LiveSample(
        utc = utcMs / 1000.0,
        soc = values[Value.BATTERY]?.let(::dashboardPercent),
        socRaw = values[Value.BATTERY],
        power = if (voltage != null && current != null) voltage * current / 1000 else null,
        voltage = voltage,
        current = current,
        isCharging = if (mode in listOf(3, 4, MODE_DC)) 1 else 0,
        isDcfc = if (mode == MODE_DC) 1 else 0,
        odometer = values[Value.ODOMETER],
        soh = values[Value.CAPACITY]?.let { it / NEW_CAPACITY_AH * 100 },
        battTemp = if (temperatures.isEmpty()) null else temperatures.average(),
        source = "obd",
    )
}
