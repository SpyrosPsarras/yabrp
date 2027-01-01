package yabrp.shared.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import yabrp.shared.plan.Correction
import yabrp.shared.plan.EnergyProfile
import yabrp.shared.plan.Stop
import yabrp.shared.plan.StopKind

/** One reading of the car, with the names, units and signs of design 11.2. Nothing is required. */
@Serializable
data class LiveSample(
    /** Seconds since 1970. Missing means now. */
    val utc: Double? = null,
    /** Battery % as the dashboard shows it. */
    val soc: Double? = null,
    @SerialName("soc_raw") val socRaw: Double? = null,
    /** kW, positive out of the battery. */
    val power: Double? = null,
    /** km/h. */
    val speed: Double? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    /** 0 or 1, as the next two. */
    @SerialName("is_charging") val isCharging: Int? = null,
    @SerialName("is_dcfc") val isDcfc: Int? = null,
    @SerialName("is_parked") val isParked: Int? = null,
    val voltage: Double? = null,
    /** A, positive out of the battery. */
    val current: Double? = null,
    val odometer: Double? = null,
    val soh: Double? = null,
    @SerialName("batt_temp") val battTemp: Double? = null,
    @SerialName("ext_temp") val extTemp: Double? = null,
    val elevation: Double? = null,
    val heading: Double? = null,
    /** "obd", "http", "abrp" or "manual". */
    val source: String? = null,
)

/** The samples since the last call, oldest first, at most [MAX_SAMPLES], or [OLD_MAX_SAMPLES] to a server whose reply has no [LiveReply.nextS]. */
@Serializable
data class LiveRequest(
    val samples: List<LiveSample>,
    /** The [LiveReply.profileVersion] the caller has. 0 is the profile of the plan. */
    val profileVersion: Int = 0,
    /** What the caller knows about the charge stops, from [LiveStatus.visits]. A server that was restarted does not. */
    val visits: Map<Int, StopVisit> = emptyMap(),
    /** False when the caller works out the [LiveStatus] itself, so the reply leaves it out. An old server sends it anyway. */
    val status: Boolean = true,
) {
    init {
        require(samples.size <= MAX_SAMPLES) { "Send at most $MAX_SAMPLES samples in one call" }
    }

    companion object {
        const val MAX_SAMPLES = 1_000
        const val OLD_MAX_SAMPLES = 200
    }
}

@Serializable
data class LiveReply(
    val planId: String,
    /** Null when the caller asked without it. */
    val status: LiveStatus? = null,
    /** Warnings that ended since the last call. */
    val ended: List<Notice>,
    /** Samples without any use: older than the last one, or with impossible values. */
    val droppedSamples: Int,
    val profileVersion: Int,
    /** The road with newer weather. Null when the caller has this version. */
    val profile: EnergyProfile? = null,
    /**
     * The samples may wait so many seconds, until the next forecast is due. Such a server also takes [LiveRequest.MAX_SAMPLES] and a body
     * in gzip. Null from an old server.
     */
    val nextS: Int? = null,
)

/** The trip as it stands. The phone computes the same without a signal. */
@Serializable
data class LiveStatus(
    /** Time of the last sample. */
    val utc: Double,
    val batteryPercent: Double,
    /** False when [batteryPercent] is an estimate, because the car has not told it for 2 minutes. */
    val batteryLive: Boolean,
    /** Seconds since the car told its battery %. Null when it never did. */
    val batteryAgeS: Long?,
    /** What the plan expected at this point of the road. */
    val expectedPercent: Double,
    /** Metres driven along the planned road. */
    val distanceM: Double,
    val offRoute: Boolean,
    /** On board nothing is learned and nothing is warned. */
    val onFerry: Boolean = false,
    val correction: Correction,
    /** The stops ahead and the destination. Empty off the route. */
    val stops: List<StopForecast>,
    /** Why the next arrival differs from the plan. Null off the route. */
    val why: ArrivalChange?,
    /** The warnings that are on now. */
    val notices: List<Notice>,
    /** Offer the driver a replan. */
    val replan: Boolean,
    /** How far the battery lasts from here, down to the lowest that the driver allows, without charging. Null off the route. */
    val reachM: Double? = null,
    /** The battery at the destination without charging. Below zero it is what is missing. */
    val endPercent: Double? = null,
    /** How to get to the next stop with this battery. Null when there is no need for it, or no speed is slow enough. */
    val slower: SlowerAdvice? = null,
    /** The charge stop ahead, by its place in the stops, as long as the car has not been there. */
    val chargeStop: Int? = null,
    /** Where the road to [chargeStop] ends, in metres of the plan as in [distanceM]. The road after it does not count before the car was there. */
    val openEndM: Double? = null,
    /** To [chargeStop] in a straight line. Null without a position. */
    val chargeStopM: Double? = null,
    /** The car has driven past [chargeStop] and is still near, so it looks for it or turns round. */
    val pastChargeStop: Boolean = false,
    /** What is known about each charge stop, by its place in the stops. */
    val visits: Map<Int, StopVisit> = emptyMap(),
    /** A charge stop that the car has left behind without a stop there. */
    val passedChargeStop: Int? = null,
)

/** What is known about a charge stop. Only [CHARGED] says that the car has charged there. */
@Serializable
enum class StopVisit {
    @SerialName("open") OPEN,
    @SerialName("unsure") UNSURE,
    @SerialName("charged") CHARGED,
    @SerialName("skipped") SKIPPED,
}

/** With at most [maxKmh] the car gets to the next stop with [arrivalPercent]. */
@Serializable
data class SlowerAdvice(val maxKmh: Int, val arrivalPercent: Double)

@Serializable
data class StopForecast(
    /** Its place in the stops of the plan. */
    val index: Int,
    val kind: StopKind,
    val name: String,
    /** From here, along the road. */
    val distanceM: Double,
    val arrivalPercent: Double,
    val plannedPercent: Double,
    val minimumPercent: Double,
    /** The lowest battery % on the way from the stop before. */
    val lowestPercent: Double,
    /** How far the battery would fall below empty. */
    val missingPercent: Double = 0.0,
)

/** Battery points at the next arrival, compared with the plan. Below zero is worse than planned. They add up to the whole change. */
@Serializable
data class ArrivalChange(
    /** Used or charged differently until now. */
    val untilNow: Double,
    /** The forecast for the road ahead changed. */
    val weather: Double,
    /** The road ahead at the driver's speed. */
    val speed: Double,
    /** The road ahead at the consumption learned on this trip. */
    val driving: Double,
)

@Serializable
enum class NoticeKind {
    /** The next stop is close to its minimum or below it. */
    @SerialName("low_arrival") LOW_ARRIVAL,
    /** The arrival is fine, but the battery gets too low before it, on a climb. */
    @SerialName("low_on_the_way") LOW_ON_THE_WAY,
    @SerialName("off_route") OFF_ROUTE,
    /** Much more battery than planned at the next charge stop. */
    @SerialName("surplus") SURPLUS,
}

@Serializable
data class Notice(
    val kind: NoticeKind,
    /** When it started. A notice is the same one as long as [kind], [stopIndex] and this stay the same. */
    val sinceUtc: Double,
    /** Null for [NoticeKind.OFF_ROUTE]. */
    val stopIndex: Int? = null,
    val percent: Double? = null,
    val plannedPercent: Double? = null,
    val minimumPercent: Double? = null,
    /** For [NoticeKind.SURPLUS]: the trip works without this charger. */
    val canSkip: Boolean = false,
    /** For the driver. */
    val text: String,
)

/** Who asked for a plan, for the log. It comes as ?why= in the address, because a server from before it refuses fields that it does not know. */
@Serializable
enum class PlanWhy(val byDriver: Boolean = false) {
    /** The driver made the trip, or tapped "Plan again from here". */
    START(true), REPLAN(true),
    /** Another place to go to, a trip without this charger, or another charger in place of one that is not there. */
    PLACE(true), CHARGER(true), OTHERS(true),
    /** Accepted when the exit was behind the car already, so the same wish went out once more. */
    LATE(true),
    /** The two warnings of the battery. */
    LOW, SURPLUS,
    OFF_ROAD, PAST_CHARGER,
    /** Beside the road of the plan for a few positions, too near to count as off the road. */
    BESIDE_ROAD,
    /** The road of the plan is a guess. */
    GUESS,
}

/** Plans the rest of a trip from here. */
@Serializable
data class ReplanRequest(
    val lat: Double,
    val lon: Double,
    val batteryPercent: Double,
    /** What the phone learned, with the [profileVersion] it used. Null means what the server learned. */
    val correction: Correction? = null,
    val profileVersion: Int = 0,
    /** Metres driven along the plan, from [LiveStatus.distanceM]. Helps when the road passes a place twice. */
    val distanceM: Double? = null,
    /** Chargers that this trip does not want any more. */
    val without: Set<String> = emptySet(),
    /** A new place to go to first. */
    val via: Stop? = null,
    /** [via] is a stop of the trip with all its wishes, so one that it does not name is none any more. Without this the stop keeps it. From [Status.api] 14 on. */
    val allWishes: Boolean = false,
    /** A stop of the user that the trip does not want any more, by its place in the stops of the plan. From [Status.api] 11 on. */
    val leaveOut: Int? = null,
    /** Chargers that the driver skipped with a tap in this drive. The plan has one only when no other plan works, and says so in its note. From [Status.api] 13 on. */
    val skipped: Set<String> = emptySet(),
    /** How far the car gets until the answer is there. So much of the old road stays, and the new one starts after it. */
    val aheadM: Double = 0.0,
    /** The driving direction, 0 is north. Only for a car that left the road of the plan. */
    val headingDeg: Double? = null,
) {
    init {
        require(aheadM in 0.0..50_000.0 && (headingDeg ?: 0.0) in -360.0..360.0) { "The way ahead is not valid" }
        require(lat in -90.0..90.0 && lon in -180.0..180.0) { "The position is not valid" }
        require(batteryPercent in 0.0..100.0) { "The battery must be 0 to 100%" }
    }
}

@Serializable
data class TelemetryReply(val accepted: Int, val dropped: Int)

/** The newest battery % that any source sent. */
@Serializable
data class LatestSample(val sample: LiveSample, val ageS: Long)
