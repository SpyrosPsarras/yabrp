@file:Suppress("PropertyName", "ConstructorParameterNaming")

package yabrp.android.obd

/** One reading of the car, with the names, units and signs of ABRP's telemetry (design 11.2). Null means not known. */
data class LiveSample(
    /** Seconds since 1970. */
    val utc: Long,
    /** Battery % as the dashboard shows it. */
    val soc: Double? = null,
    /** Battery % of the whole battery, before the car hides the ends. */
    val soc_raw: Double? = null,
    /** kW. Positive while driving, negative while slowing down or charging. */
    val power: Double? = null,
    /** V */
    val voltage: Double? = null,
    /** A. Positive out of the battery. */
    val current: Double? = null,
    val is_charging: Int? = null,
    val is_dcfc: Int? = null,
    /** km */
    val odometer: Double? = null,
    /** % of the capacity of a new battery. */
    val soh: Double? = null,
    /** °C */
    val batt_temp: Double? = null,
    /** km/h, from GPS during a trip. The dongle does not give it. */
    val speed: Double? = null,
    /** From GPS during a trip. The dongle does not give a position. */
    val lat: Double? = null,
    val lon: Double? = null,
    val source: String = "obd",
)
