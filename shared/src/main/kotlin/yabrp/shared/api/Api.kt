package yabrp.shared.api

import kotlinx.serialization.Serializable
import yabrp.shared.plan.Plan
import yabrp.shared.plan.PlanCharger

/** A saved plan. The ID also finds its trace. */
@Serializable
data class PlanResponse(val id: String, val plan: Plan)

@Serializable
data class SearchRequest(val text: String)

@Serializable
data class SearchResult(val label: String, val lat: Double, val lon: Double, val placeId: String? = null)

@Serializable
data class Position(val lat: Double, val lon: Double) {
    init {
        require(lat in -90.0..90.0 && lon in -180.0..180.0) { "The position is not valid" }
    }
}

/** Asks for the chargers near a road, or near a single point. */
@Serializable
data class ChargerSearch(
    val vehicleId: String,
    /** An encoded polyline. One point every 200 m is enough. */
    val line: String,
    val withinM: Double = 2_000.0,
    val minKw: Double = 0.0,
) {
    init {
        require(withinM in 0.0..50_000.0) { "Search within 50 km at most" }
    }
}

@Serializable
data class FoundCharger(
    val charger: PlanCharger,
    val lat: Double,
    val lon: Double,
    /** Along the line to the place next to it. */
    val alongM: Double,
    /** From the line, or from the point. */
    val besideM: Double,
)

/** A charging network and how many stations it has on this server. */
@Serializable
data class Network(val name: String, val stations: Int)

@Serializable
data class VehicleSummary(
    val id: String,
    val name: String,
    /** At 110 km/h, as the server has it. */
    val consumptionWhPerKm: Double? = null,
    val batteryWearPercent: Double? = null,
)

/** Every request that fails answers with this. [code] is one of design 8.6, or BAD_REQUEST, NOT_FOUND, UNAUTHORIZED. */
@Serializable
data class ApiError(val code: String, val message: String)

@Serializable
data class Status(
    val version: String,
    /** "google", "dev", "fake" or "missing". */
    val sources: String,
    val chargers: Int,
    /** Seconds since the last good charger import. Null when there was none. */
    val chargerAgeS: Long? = null,
    /** The key for the map and navigation in the app. Null when the server has none. */
    val androidKey: String? = null,
)
