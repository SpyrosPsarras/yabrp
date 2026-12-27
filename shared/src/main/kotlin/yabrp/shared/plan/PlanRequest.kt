package yabrp.shared.plan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** The stops are origin, up to 25 user stops in the user's order, destination. */
@Serializable
data class PlanRequest(
    val stops: List<Stop>,
    val startBatteryPercent: Double,
    val vehicleId: String,
    /** Null means now. */
    val departure: Instant? = null,
    val preferences: Preferences = Preferences(),
) {
    init {
        require(stops.size in 2..MAX_USER_STOPS + 2) { "A plan needs an origin, a destination and at most $MAX_USER_STOPS stops between them" }
        require(startBatteryPercent in 0.0..100.0) { "The start battery must be 0 to 100%" }
        require(!stops.first().chargeHere && !stops.last().chargeHere) { "Only a stop between origin and destination can charge" }
    }

    companion object {
        const val MAX_USER_STOPS = 25
    }
}

@Serializable
data class Stop(
    val lat: Double,
    val lon: Double,
    val label: String = "",
    val placeId: String? = null,
    /** The stop is a charger from yabrp's data, and the car charges there. */
    val chargeHere: Boolean = false,
    /** The battery % to arrive with, at least. Null is the one of the [Preferences]. */
    val minArrivalPercent: Double? = null,
    /** Charge to exactly this. Null lets the planner choose. */
    val chargeToPercent: Double? = null,
    /** Not before this time. */
    val leaveAt: Instant? = null,
    /** At least this long, with the charging in it. */
    val stayMinutes: Double? = null,
) {
    init {
        require(lat in -90.0..90.0 && lon in -180.0..180.0) { "The stop has no valid position" }
        require((minArrivalPercent ?: 0.0) in 0.0..100.0 && (chargeToPercent ?: 0.0) in 0.0..100.0) { "The battery at a stop must be 0 to 100%" }
        require((stayMinutes ?: 0.0) in 0.0..MAX_STAY_MINUTES) { "A stop can last at most two weeks" }
    }

    private companion object {
        const val MAX_STAY_MINUTES = 14 * 24 * 60.0
    }
}

/** The weather for the whole trip, as the user wants to try it. */
@Serializable
data class FixedWeather(
    val temperatureC: Double,
    /** Against the car. Below zero it pushes. */
    val headWindMs: Double = 0.0,
    val rain: Boolean = false,
) {
    init {
        require(temperatureC in -50.0..60.0 && headWindMs in -40.0..40.0) { "The weather is out of range" }
    }
}

@Serializable
data class Preferences(
    val minArrivalChargerPercent: Double = 10.0,
    val minArrivalDestinationPercent: Double = 10.0,
    val maxChargePercent: Double = 100.0,
    val chargeStops: ChargeStops = ChargeStops.OPTIMAL,
    val minChargerKw: Double = 0.0,
    /** Empty means every plug of the car. */
    val plugs: Set<VehiclePlug> = emptySet(),
    val preferredNetworks: Set<String> = emptySet(),
    val avoidedNetworks: Set<String> = emptySet(),
    /** Better than preferred: worth a short detour. */
    val favoriteNetworks: Set<String> = emptySet(),
    /** Chargers, by their ID, that no plan may use. */
    val excludedChargers: Set<String> = emptySet(),
    /** Stations with fewer plugs for the car do not count. One with an unknown number counts as 1. */
    val minPlugs: Int = 1,
    val stopOverheadMinutes: Double = 5.0,
    /** 100 is the speed of the traffic. */
    val speedPercent: Double = 100.0,
    val maxSpeedKmh: Double? = null,
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false,
    val avoidFerries: Boolean = false,
    /** Replaces the value of the car, at 110 km/h. */
    val consumptionWhPerKm: Double? = null,
    /** How much of the battery is worn out. Null is the value of the car. */
    val batteryWearPercent: Double? = null,
    /** Null asks for the forecast. */
    val weather: FixedWeather? = null,
) {
    init {
        require(minArrivalChargerPercent in 0.0..100.0 && minArrivalDestinationPercent in 0.0..100.0) { "A minimum arrival must be 0 to 100%" }
        require(maxChargePercent in minArrivalChargerPercent..100.0) { "The maximum charge must be between the minimum arrival and 100%" }
        require(stopOverheadMinutes >= 0 && minChargerKw >= 0) { "Overhead and charger power cannot be negative" }
        require(speedPercent in 10.0..200.0) { "The speed factor must be 10 to 200%" }
        require(consumptionWhPerKm == null || consumptionWhPerKm in 50.0..600.0) { "The consumption must be 50 to 600 Wh/km" }
        require(batteryWearPercent == null || batteryWearPercent in 0.0..60.0) { "The battery wear must be 0 to 60%" }
        require(excludedChargers.size <= 500 && minPlugs in 1..100) { "Too many excluded chargers, or an impossible number of plugs" }
        require(maxSpeedKmh == null || maxSpeedKmh in 10.0..300.0) { "The maximum speed must be 10 to 300 km/h" }
    }
}

@Serializable
enum class ChargeStops {
    @SerialName("optimal") OPTIMAL,
    @SerialName("fewer") FEWER,
    @SerialName("fewest") FEWEST,
}
