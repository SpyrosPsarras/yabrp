package yabrp.shared.plan

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
data class Plan(
    val status: PlanStatus,
    /** The name of a [yabrp.shared.api.ErrorCode]. Only for [PlanStatus.ERROR]. */
    val code: String? = null,
    /** Why the plan is not ok, for the user. */
    val reason: String? = null,
    val stops: List<PlanStop> = emptyList(),
    val totals: PlanTotals? = null,
    /** The road to the chargers is a guess, no route source has checked it. */
    val estimated: Boolean = false,
    /** The road as an encoded polyline with 5 decimals. */
    val polyline: String = "",
    val battery: List<BatteryPoint> = emptyList(),
    /** The next best plans, best first. Their numbers are estimates. */
    val alternatives: List<PlanAlternative> = emptyList(),
    val weatherIncluded: Boolean = false,
    /** Made with a month or typed weather, to try. Only a plan with the forecast is for a drive. */
    val weatherToTry: Boolean = false,
    /** The roads, heights, weather and charger data to credit. */
    val sources: List<String> = emptyList(),
    /** For following the battery while driving. Null when there is no road through the stops. */
    val profile: EnergyProfile? = null,
    /** What an earlier part of the trip taught. It is in the battery % of this plan, not in [profile]. */
    val correction: Correction = Correction.NONE,
    /** The consumption at 110 km/h that this plan counts with: the user's number or that of the profile. Null from an old server. */
    val referenceWhPerKm: Double? = null,
    /** Something the driver must know, for example what the plan had to guess. */
    val note: String? = null,
    /** Made on board of a ferry, so it starts at the port where the car gets off. Until then the car is not off the route. */
    val startsOnShip: Boolean = false,
    /** Null when a lower top speed does not make the trip clearly faster. */
    val slower: SpeedTip? = null,
    /** The wish of [PlanRequest.arriveBy], also on the plans of the drive. */
    val arriveBy: Instant? = null,
    /** When to leave to arrive by [arriveBy]. Only on the first plan, not on a replan. */
    val leaveAt: Instant? = null,
    /** Even leaving now it arrives so many minutes after [arriveBy]. */
    val lateMinutes: Double? = null,
    /** Where to turn, when the route source may tell. Google's may not (design F12). */
    val turns: List<Turn> = emptyList(),
    /** The numbers of the roads, each from where it begins. */
    val roads: List<RoadNumber> = emptyList(),
    /** Fixed speed cameras on the road that measure in its direction. Only with the server's setting, and where the law allows a warning. */
    val cameras: List<SpeedCamera> = emptyList(),
)

/** A fixed speed camera at [lineM] metres along the drawn line of the plan. */
@Serializable
data class SpeedCamera(val lineM: Double, val lat: Double, val lon: Double)

/** With [maxSpeedKmh] as the maximum speed of the preferences the whole trip is faster, because the car charges less. */
@Serializable
data class SpeedTip(val maxSpeedKmh: Int, val savedMinutes: Double, val totalMinutes: Double, val chargeStops: Int)

/** A turn at [lineM] metres along the drawn line of the plan. */
@Serializable
data class Turn(
    val lineM: Double,
    /** A whole sentence for the voice, without a full stop. */
    val text: String,
    /** OSRM's words: "turn", "roundabout", "arrive", and "slight left", "straight". */
    val type: String,
    val modifier: String? = null,
    val exit: Int? = null,
    val lanes: List<TurnLane> = emptyList(),
    /** The number of the road after the turn, as on its signs: "E 6". */
    val road: String? = null,
    /** Its name, when it has no number. */
    val street: String? = null,
    /** The first place on the sign. */
    val toward: String? = null,
    /** The number of a motorway exit. */
    val exitNumber: String? = null,
    /** Through a roundabout: how far the car turns in all. 0 is straight on, 90 to the right. */
    val angle: Int? = null,
)

/** From [lineM] metres along the drawn line the road has this number. Null when it has none. */
@Serializable
data class RoadNumber(val lineM: Double, val number: String?)

@Serializable
data class TurnLane(val directions: List<String>, val good: Boolean)

@Serializable
enum class PlanStatus {
    @SerialName("ok") OK,
    @SerialName("invalid") INVALID,
    @SerialName("notfound") NOTFOUND,
    @SerialName("error") ERROR,
}

@Serializable
enum class StopKind {
    @SerialName("origin") ORIGIN,
    @SerialName("stop") STOP,
    @SerialName("charger") CHARGER,
    @SerialName("destination") DESTINATION,
}

/** A stop and the drive to it from the stop before. */
@Serializable
data class PlanStop(
    val kind: StopKind,
    val name: String,
    val lat: Double,
    val lon: Double,
    val distanceM: Double,
    val driveMinutes: Double,
    /** Null at the origin. */
    val arrivalPercent: Double? = null,
    /** Null at the destination. */
    val departurePercent: Double? = null,
    val chargeMinutes: Double = 0.0,
    /** The time that the user wants to stay longer than the charging takes. */
    val waitMinutes: Double = 0.0,
    /** False when the drive to this stop fails. */
    val validStep: Boolean = true,
    val charger: PlanCharger? = null,
    /** The user's minimum battery % for arriving here. Null at the origin. */
    val minimumPercent: Double? = null,
    /** On the drive to this stop. Its distance and time include them. */
    val ferries: List<PlanFerry> = emptyList(),
    /**
     * Metres in a straight line from the user's place to [charger], where the car charges during the stay. Then the stop is that
     * charger, with the user's name, and [chargeMinutes] and [waitMinutes] are the stay and the walk both ways. Null at the place itself.
     */
    val walkM: Int? = null,
    /** The time the user wants to spend at the place. Null without one. */
    val stayMinutes: Double? = null,
    /** Chargers a short walk from a stop of the user that the car could use during a stay, the best first. */
    val chargersNear: List<NearbyCharger> = emptyList(),
    /** What the user could change at this stop to charge less often on the road. Null when nothing helps. */
    val stayHint: StayHint? = null,
    /** The user stops here to eat. Only the app knows it and marks its own plans, see `withMeals` there. The server never sends it. */
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER)
    val meal: Boolean = false,
    /** What the user asked for at this stop of his. Null without a wish, and from a server before [yabrp.shared.api.Status.api] 14. */
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER)
    val wishes: StopAsks? = null,
)

/** The wishes of a [Stop], without its place. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class StopAsks(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val minArrivalPercent: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val chargeToPercent: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val leaveAt: Instant? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val stayMinutes: Double? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val chargeNear: ChargeNear? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val stayCharge: StayCharge? = null,
)

/** Null when it has none. */
val Stop.asks get() = StopAsks(minArrivalPercent, chargeToPercent, leaveAt, stayMinutes, chargeNear, stayCharge).takeIf { it != StopAsks() }

/** With these wishes and no others. */
fun Stop.asking(asks: StopAsks?) = (asks ?: StopAsks()).let {
    copy(minArrivalPercent = it.minArrivalPercent, chargeToPercent = it.chargeToPercent, leaveAt = it.leaveAt, stayMinutes = it.stayMinutes, chargeNear = it.chargeNear, stayCharge = it.stayCharge)
}

/**
 * With a charge to [chargeToPercent] near this stop of the user the plan has [stops] charge stops less and is [minutes] shorter. At a stop
 * without a stay it takes [stayMinutes] there. Worked out with the roads of this plan, so the new plan can differ a bit.
 */
@Serializable
data class StayHint(val chargeToPercent: Double, val stops: Int, val minutes: Double, val stayMinutes: Double? = null)

/** A charger [metres] in a straight line from a stop of the user. */
@Serializable
data class NearbyCharger(val charger: PlanCharger, val metres: Int)

/** A ferry or a car train. Nobody knows its timetable here, and the battery stays as it is on board. */
@Serializable
data class PlanFerry(
    /** The two ports. Null when the route source does not tell. */
    val name: String?,
    val crossingMinutes: Double,
    /** From the time to be there until it leaves. 0 when nobody knows. */
    val boardingMinutes: Double,
    val distanceM: Double,
    /** From the stop before to the port. */
    val afterM: Double,
    val afterMinutes: Double,
    val batteryPercent: Double,
    val fromLat: Double,
    val fromLon: Double,
    val toLat: Double,
    val toLon: Double,
)

@Serializable
data class PlanCharger(
    val id: String,
    val name: String,
    val network: String?,
    val plug: VehiclePlug,
    val powerKw: Double,
    val attribution: String,
    /** How many of these plugs the station has. Null when the source does not say. */
    val plugs: Int? = null,
    /** Which of them are free. Null when nobody knows, or when it is too old. */
    val now: PlugsNow? = null,
    /** When somebody last changed the entry of the station at the source. An old one can have the wrong place. Null when the source does not say. */
    val changedMs: Long? = null,
    /** False when nobody knows the power. Then [powerKw] is a guess for the arrival times. Show "?" and not the number. yabrp never picks such a charger. */
    val powerKnown: Boolean = true,
    /** What is a short walk away, the nearest first. Empty when the server has no places for this country. */
    val near: List<Amenity> = emptyList(),
)

/**
 * The nearest place of one [kind] within a short walk, [metres] in a straight line. The kinds are "food", "toilets", "shop" and
 * "playground". A newer server can have more, so a text and not an enum. An older one sends no position.
 */
@Serializable
data class Amenity(val kind: String, val metres: Int, val name: String? = null, val lat: Double? = null, val lon: Double? = null)

/** What the source knew at [atMs] about [known] plugs. Those that are neither free nor broken are in use. */
@Serializable
data class PlugsNow(
    val free: Int,
    val known: Int,
    val broken: Int = 0,
    val atMs: Long,
    /** True when the source counts all plugs of the station, also slow ones and those of another kind. */
    val wholeStation: Boolean = false,
)

@Serializable
data class PlanTotals(
    val distanceM: Double,
    val driveMinutes: Double,
    val chargeMinutes: Double,
    /** Driving, charging, the overhead of each charge stop, and waiting. */
    val totalMinutes: Double,
    /** What the drive takes from the battery. */
    val energyWh: Double = 0.0,
)

@Serializable
data class BatteryPoint(val distanceM: Double, val percent: Double)

@Serializable
data class PlanAlternative(
    val stops: List<PlanStop>,
    val totals: PlanTotals,
    /** What makes it different, for the user, for example "Without ferry". Null when it only has other chargers. */
    val name: String? = null,
    /** False when a route source has checked the road. */
    val estimated: Boolean = true,
    /** Null when it is about the road of the plan. */
    val polyline: String? = null,
    /** Replaces the note of the plan when [estimated] is false. */
    val note: String? = null,
)

private const val SKIPPED = "You skipped "
private const val NOT_WITHOUT = ", but yabrp found no plan without it"

/** The sentence in [Plan.note] when the plan goes to a charger that the driver skipped. */
fun skippedNote(charger: String) = "$SKIPPED$charger$NOT_WITHOUT"

/** The charger of [skippedNote], for a screen or a voice with its own, fewer words. */
val Plan.skippedAgain: String? get() = note?.takeIf { SKIPPED in it && NOT_WITHOUT in it }?.substringAfter(SKIPPED)?.substringBefore(NOT_WITHOUT)
