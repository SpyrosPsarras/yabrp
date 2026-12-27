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
) {
    init {
        require(lat in -90.0..90.0 && lon in -180.0..180.0) { "The stop has no valid position" }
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
    val stopOverheadMinutes: Double = 5.0,
    /** 100 is the speed of the traffic. */
    val speedPercent: Double = 100.0,
    val maxSpeedKmh: Double? = null,
    val avoidTolls: Boolean = false,
    val avoidHighways: Boolean = false,
    val avoidFerries: Boolean = false,
) {
    init {
        require(minArrivalChargerPercent in 0.0..100.0 && minArrivalDestinationPercent in 0.0..100.0) { "A minimum arrival must be 0 to 100%" }
        require(maxChargePercent in minArrivalChargerPercent..100.0) { "The maximum charge must be between the minimum arrival and 100%" }
        require(stopOverheadMinutes >= 0 && minChargerKw >= 0) { "Overhead and charger power cannot be negative" }
        require(speedPercent in 10.0..200.0) { "The speed factor must be 10 to 200%" }
        require(maxSpeedKmh == null || maxSpeedKmh in 10.0..300.0) { "The maximum speed must be 10 to 300 km/h" }
    }
}

@Serializable
enum class ChargeStops {
    @SerialName("optimal") OPTIMAL,
    @SerialName("fewer") FEWER,
    @SerialName("fewest") FEWEST,
}
