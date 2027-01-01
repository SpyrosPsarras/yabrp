package yabrp.android

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import yabrp.shared.plan.ChargeNear
import yabrp.shared.plan.PlanCharger
import yabrp.shared.plan.PlanRequest
import yabrp.shared.plan.VehiclePlug
import yabrp.shared.plan.StayCharge
import java.util.Base64

/**
 * A trip inside a link, for the page of any yabrp server and for this app. The part after # never reaches a server, so no log has it,
 * and it works after the server forgot the plan. The car and the settings stay those of whoever opens it. The page has the same in app.js.
 */
@Serializable
data class TripLink(val stops: List<LinkStop>, val battery: Int? = null, /** In ms. */ val leaveAt: Long? = null)

@Serializable
data class LinkStop(
    val label: String, val lat: Double, val lon: Double,
    /** The ID of the charger to use here. */
    val charger: String? = null,
    val arrive: Int? = null, val chargeTo: Int? = null, val leaveAt: Long? = null, val stay: Int? = null,
    /** When Google gave the position, so that it does not stay longer on another phone. */
    val googleMs: Long? = null,
    val chargeNear: ChargeNear? = null,
    /** As text: a word that this app does not know must not break the link. */
    val stayCharge: String? = null,
)

private const val MARK = "#trip="
private const val LONGEST = 30_000
private val linkJson = Json { ignoreUnknownKeys = true }

fun TripLink.address(server: String) = server.trimEnd('/') + "/" + MARK + Base64.getUrlEncoder().withoutPadding().encodeToString(linkJson.encodeToString(this).toByteArray())

fun hasTrip(text: String) = MARK in text

/** Null when the text has no whole trip in it. It can come from anybody, so nothing in it counts unchecked. */
fun readTrip(text: String): TripLink? {
    val code = text.substringAfter(MARK, "").takeWhile { it.isLetterOrDigit() || it == '-' || it == '_' }.takeIf { it.length in 1..LONGEST } ?: return null
    val trip = try {
        linkJson.decodeFromString<TripLink>(String(Base64.getUrlDecoder().decode(code)))
    } catch (_: SerializationException) {
        return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (trip.stops.size !in 2..PlanRequest.MAX_USER_STOPS + 2 || trip.stops.any { it.lat !in -90.0..90.0 || it.lon !in -180.0..180.0 }) return null
    return trip.copy(battery = trip.battery?.coerceIn(0, 100))
}

/** The trip on the screen. The start is where the plan starts, also when that was the position of the phone. */
fun tripLink(state: AppState): TripLink? {
    val stops = state.stops.mapIndexed { i, place ->
        val at = if (place?.lat != null) null else state.shownStops.getOrNull(if (i == 0) 0 else return null)
        val wish = place?.wish ?: StopWish()
        LinkStop(at?.name ?: place!!.label, at?.lat ?: place?.lat ?: return null, at?.lon ?: place?.lon ?: return null, place?.charger?.id, wish.arrive, wish.chargeTo, wish.leaveAt, wish.stay, place?.googleMs, wish.chargeNear, wish.stayCharge?.name?.lowercase())
    }
    return TripLink(stops, state.battery, state.leaveAt)
}

fun LinkStop.place(inside: Boolean, now: Long = System.currentTimeMillis()) = Place(
    label.take(200).ifBlank { "Place" }, lat, lon,
    // The plan brings the rest of the charger.
    charger = charger?.takeIf { inside }?.let { PlanCharger(it.take(200), label.take(200), null, VehiclePlug.CCS2, 0.0, "") },
    wish = if (inside) StopWish(arrive?.coerceIn(0, 100), chargeTo?.coerceIn(0, 100), leaveAt, stay?.coerceIn(0, 14 * 24 * 60), chargeNear?.let { ChargeNear(it.chargerId?.take(200), it.plug) }, StayCharge.entries.find { it.name.lowercase() == stayCharge }) else StopWish(),
    // A date in the future would make it stay longer.
    googleMs = googleMs?.coerceIn(0, now),
)
