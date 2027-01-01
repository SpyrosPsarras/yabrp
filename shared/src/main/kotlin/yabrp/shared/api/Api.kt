package yabrp.shared.api

import kotlinx.serialization.Serializable
import yabrp.shared.car.CarFacts
import yabrp.shared.plan.Plan
import yabrp.shared.plan.ValueOrigin
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.VehiclePlug

/**
 * A saved plan. The ID also finds its trace. [retryAfterS] is there when the server still loads the chargers of a country on the road:
 * ask for the same plan again after so many seconds.
 */
@Serializable
data class PlanResponse(val id: String, val plan: Plan, val retryAfterS: Int? = null)

/** The server loads the chargers of this country since [sinceS] seconds. That takes [aboutS] seconds. */
@Serializable
data class LoadingCountry(val name: String, val sinceS: Long, val aboutS: Long)

@Serializable
data class SearchRequest(val text: String)

@Serializable
data class SearchResult(
    val label: String, val lat: Double, val lon: Double, val placeId: String? = null,
    /** What sort of place, in plain words, such as city or restaurant. Null when the search does not say. */
    val kind: String? = null,
)

@Serializable
data class Position(val lat: Double, val lon: Double) {
    init {
        require(lat in -90.0..90.0 && lon in -180.0..180.0) { "The position is not valid" }
    }
}

/** Asks for the plain road through these places, to show it before there is a plan. */
@Serializable
data class RoadRequest(val places: List<Position>, val avoidTolls: Boolean = false, val avoidHighways: Boolean = false, val avoidFerries: Boolean = false,
    /** Also the other good roads. Only between two places. */
    val others: Boolean = false,
) {
    init {
        require(places.size in 2..PlanRequest.MAX_USER_STOPS + 2) { "A road needs 2 to ${PlanRequest.MAX_USER_STOPS + 2} places" }
    }
}

/** [minutes] is without charging. */
@Serializable
data class RoadReply(val polyline: String, val distanceM: Double, val minutes: Double, val others: List<OtherRoad> = emptyList())

/** Another good road to the same place. A stop at [via] leads the trip over it. */
@Serializable
data class OtherRoad(
    val polyline: String, val distanceM: Double, val minutes: Double, val via: Position,
    /** How far along the first road the two part. */
    val forkM: Double,
)

/** Asks for the chargers near a road, or near a single point. */
@Serializable
data class ChargerSearch(
    val vehicleId: String,
    /** An encoded polyline. One point every 200 m is enough. */
    val line: String,
    val withinM: Double = 2_000.0,
    val minKw: Double = 0.0,
    /** Also those whose power nobody knows. Ask for them only when you show [PlanCharger.powerKnown]. */
    val unknownPower: Boolean = false,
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
    /** The numbers of the profile, for the settings of the car. Null from an old server. */
    val facts: CarFacts? = null,
    /** The start of an own car. Null from an old server. */
    val numbers: CarNumbers? = null,
    /** The user made it, and can change and delete it. */
    val own: Boolean = false,
    /** Where the car stands in the catalogue. Null for an own car, and from an old server. */
    val kind: CarKind? = null,
)

/** The [make] ("Alfa Romeo"), the [model] without it, and the [version], which is empty for the plain one. Sold from [firstYear] to [lastYear]. */
@Serializable
data class CarKind(val make: String, val model: String, val version: String = "", val firstYear: Int, val lastYear: Int)

/** What the user gives for an own car. The rest comes from the car [from] of the catalogue, or is guessed. */
@Serializable
data class CarNumbers(
    val name: String,
    val usableKwh: Double,
    val grossKwh: Double,
    /** At a steady 110 km/h, flat, 20 °C, no wind. */
    val referenceWhPerKm: Double,
    val massKg: Double,
    val acKw: Double,
    val dcKw: Double,
    val plugs: Set<VehiclePlug>,
    val from: String? = null,
)

/** Everything that yabrp knows about a car. [source] is the dataset, null when somebody made the profile by hand. */
@Serializable
data class VehicleDetails(val id: String, val name: String, val source: String? = null, val values: List<CarValue>)

@Serializable
data class CarValue(val name: String, val value: String, val origin: ValueOrigin)

/** What the display of the car shows as its average, with everything that takes energy in it. */
@Serializable
data class ShownAverage(
    val whPerKm: Double,
    val overKm: Double? = null,
    val averageKmh: Double? = null,
    val temperatureC: Double? = null,
)

@Serializable
data class ShownReply(
    /** The consumption at 110 km/h that fits to the average. */
    val referenceWhPerKm: Double,
    /** Two out of three times it is within this many Wh/km. */
    val doubtWhPerKm: Double,
    /** What the profile of the car shows on the same drive. */
    val profileWhPerKm: Double,
    /** False when the number of the profile fits as well, so the average is no reason to change it. */
    val differs: Boolean,
    /** The number to use when it differs: between the profile and [referenceWhPerKm]. */
    val adviceWhPerKm: Double,
    /** For the user. */
    val text: String,
)

/** Every request that fails answers with this. [code] is the name of an [ErrorCode]. */
@Serializable
data class ApiError(val code: String, val message: String)

@Serializable
data class Status(
    val version: String,
    /** "open" for the free services, "google", or "dev" and "fake" for tests. */
    val sources: String,
    val chargers: Int,
    /** The age in seconds of the oldest country, since its source last answered. Null when there are no chargers. */
    val chargerAgeS: Long? = null,
    /** The key for the map and navigation in the app. Null when the server has none. */
    val androidKey: String? = null,
    /** The countries whose chargers are on their way for the first time. A plan that needs them waits. */
    val loading: List<LoadingCountry> = emptyList(),
    /** The plans can have speed cameras: the server has some, and shows them. An older server has none and does not say so. */
    val speedCameras: Boolean = false,
    /** The version whose fields of a plan request this server takes. 10 has month and avoidSinglePlug, 11 arriveBy, and leaveOut of a replan, 12 stayCharge at a stop and in the preferences, 13 skipped of a replan, 14 allWishes of a replan. An older one refuses a field that it does not know, and says nothing, which is 9. */
    val api: Int = 9,
    /** The version of the last change of a saved place or trip. The app joins only when it differs from the last one it had. Null from a server without them. */
    val savedHead: String? = null,
)
