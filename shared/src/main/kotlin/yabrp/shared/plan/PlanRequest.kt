package yabrp.shared.plan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import yabrp.shared.car.CarValues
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
    /** The user's own numbers for the car. Empty means the profile of [vehicleId]. */
    val car: CarValues = CarValues(),
    /** Arrive at the destination by then. The plan says when to leave, and [departure] does not count. A replan keeps it only as a wish. */
    val arriveBy: Instant? = null,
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
    /** Charge to exactly this. Null lets the planner choose. Near a stop it is the most, also above [Preferences.maxChargePercent]. */
    val chargeToPercent: Double? = null,
    /** Not before this time. */
    val leaveAt: Instant? = null,
    /** At least this long, with the charging in it. */
    val stayMinutes: Double? = null,
    /** Charging a short walk away while the user stays. Null lets the planner choose. */
    val chargeNear: ChargeNear? = null,
    /** Whether the car charges near this stop. Null is the one of the [Preferences]. A charger in [chargeNear] counts more. */
    val stayCharge: StayCharge? = null,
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

/** Charging near a stop while the user is there. */
@Serializable
enum class StayCharge {
    /** When it makes the trip faster. */
    @SerialName("helps") HELPS,
    /** Whenever a charger is near, as full as the stay allows. Without a stay the charge is the stay. */
    @SerialName("always") ALWAYS,
    @SerialName("never") NEVER,
}

/** What the user wants near a stop without [Stop.chargeHere]. Without a [chargerId] the car does not charge there. */
@Serializable
data class ChargeNear(
    /** Charge here during the stay. */
    val chargerId: String? = null,
    /** Its plug, when the station has a fast and a slow one. Null is the fastest. */
    val plug: VehiclePlug? = null,
)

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
    /** A station with one plug costs some minutes in the search, because the plug can be taken or broken. False looks at the time alone. */
    val avoidSinglePlug: Boolean = true,
    val stopOverheadMinutes: Double = 5.0,
    /** For every stop that does not say it itself. */
    val stayCharge: StayCharge = StayCharge.HELPS,
    /** 100 is the speed of the traffic. */
    val speedPercent: Double = 100.0,
    val maxSpeedKmh: Double? = null,
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false,
    val avoidFerries: Boolean = false,
    /** Null asks for the forecast. */
    val weather: FixedWeather? = null,
    /** 1 to 12: the usual weather of that month along the road, instead of the forecast. Like [weather], only for planning. */
    val month: Int? = null,
) {
    init {
        require(minArrivalChargerPercent in 0.0..100.0 && minArrivalDestinationPercent in 0.0..100.0) { "A minimum arrival must be 0 to 100%" }
        require(maxChargePercent in minArrivalChargerPercent..100.0) { "The maximum charge must be between the minimum arrival and 100%" }
        require(stopOverheadMinutes >= 0 && minChargerKw >= 0) { "Overhead and charger power cannot be negative" }
        require(speedPercent in 10.0..200.0) { "The speed factor must be 10 to 200%" }
        require(excludedChargers.size <= 500 && minPlugs in 1..100) { "Too many excluded chargers, or an impossible number of plugs" }
        require(maxSpeedKmh == null || maxSpeedKmh in 10.0..300.0) { "The maximum speed must be 10 to 300 km/h" }
        require(month == null || month in 1..12 && weather == null) { "The month must be 1 to 12, and not with typed weather" }
    }
}

@Serializable
enum class ChargeStops {
    @SerialName("optimal") OPTIMAL,
    @SerialName("fewer") FEWER,
    @SerialName("fewest") FEWEST,
}
