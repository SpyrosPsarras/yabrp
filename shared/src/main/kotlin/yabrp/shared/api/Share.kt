package yabrp.shared.api

import kotlinx.serialization.Serializable
import yabrp.shared.plan.StopKind

/** Makes a link to a plan for somebody without the access code. */
@Serializable
data class ShareRequest(
    val days: Int = 7,
    /** False hides the start: only a square of the map of about 5 by 5 km is known. */
    val exactStart: Boolean = false,
) {
    init {
        require(days in 1..90) { "A link lasts 1 to 90 days" }
    }
}

/** [path] goes behind the address of the server. Only the answer to a [ShareRequest] has it, because the server keeps no copy of it. */
@Serializable
data class ShareLink(val id: String, val name: String, val expiresMs: Long, val path: String? = null)

/** What somebody with a link sees. */
@Serializable
data class SharedPlan(
    val name: String,
    val expiresMs: Long,
    /** False when the road, the stops and the numbers leave out the square of the start. */
    val exactStart: Boolean,
    val stops: List<SharedStop>,
    /** The road as encoded polylines with 5 decimals. More than one when it comes back through the hidden square. */
    val lines: List<String>,
    val battery: List<SharedBattery>,
    /** The credits. */
    val sources: List<String>,
)

@Serializable
data class SharedStop(
    val kind: StopKind,
    val name: String,
    val lat: Double,
    val lon: Double,
    /** From the stop before, along the road that is shown. */
    val distanceM: Double,
    val arriveMs: Long? = null,
    val leaveMs: Long? = null,
    val arrivalPercent: Double? = null,
    val departurePercent: Double? = null,
    val chargeMinutes: Double = 0.0,
    val charger: SharedCharger? = null,
    val ferries: List<String> = emptyList(),
)

@Serializable
data class SharedCharger(val name: String, val network: String?, val powerKw: Double, val attribution: String, val powerKnown: Boolean = true)

@Serializable
data class SharedBattery(val distanceM: Double, val percent: Double)
