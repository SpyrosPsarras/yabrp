package yabrp.android

import java.net.URLDecoder

/** What the Assistant or another app asks a navigation app to do (Google's navigation, search and custom action intents). */
sealed interface GeoAsk {
    /** Go to a place. [place] has a position, or else [words] is what to search. */
    data class Go(val words: String, val place: Place?, val how: How) : GeoAsk

    /** Show places for these words, and let the user choose. */
    data class Find(val words: String) : GeoAsk
    data object End : GeoAsk
    data class Voice(val on: Boolean) : GeoAsk
    data object Follow : GeoAsk
    data object Overview : GeoAsk

    /** yabrp cannot do it, and has to say so. */
    data object Unknown : GeoAsk

    enum class How { START, STOP_ON_THE_WAY, ONLY_SHOW }
}

const val NAVIGATE = "android.intent.action.NAVIGATE"
const val CAR_NAVIGATE = "androidx.car.app.action.NAVIGATE"
private const val VIEW = "android.intent.action.VIEW"
private val POINT = Regex("""^(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)(?:,.*)?$""")
private val LABELLED = Regex("""^(-?\d+(?:\.\d+)?),\s*(-?\d+(?:\.\d+)?)\s*(?:\((.*)\))?$""")

/** Null when the link is not one of these. It can come from any app, so nothing in it counts unchecked. */
fun geoAsk(action: String?, link: String?): GeoAsk? {
    val (scheme, rest) = link?.split(':', limit = 2)?.takeIf { it.size == 2 } ?: return null
    val values = rest.substringAfter('?', "").split('&').filter { '=' in it }.associate { it.substringBefore('=') to decoded(it.substringAfter('=')) }
    if (scheme == "geo.action") return when (values["act"]) {
        "exit_navigation" -> GeoAsk.End
        "mute" -> GeoAsk.Voice(on = false)
        "unmute" -> GeoAsk.Voice(on = true)
        "follow_mode" -> GeoAsk.Follow
        "route_overview", "show_directions_list" -> GeoAsk.Overview
        else -> GeoAsk.Unknown
    }
    if (scheme != "geo") return null
    val words = values["q"].orEmpty().trim().take(200)
    val here = point(POINT.find(rest.substringBefore('?').substringBefore(';')), null)
    // geo:0,0?q=59.9,10.7(Name) has the place in the words.
    val inside = LABELLED.find(words)?.let { point(it, it.groupValues[3].ifBlank { null }) }
    val place = inside ?: here?.let { if (words.isNotEmpty()) it.copy(label = words) else it }
    if (place == null && words.isEmpty()) return null
    if (action != NAVIGATE && action != CAR_NAVIGATE) return if (place != null && action == VIEW) GeoAsk.Go(words, place, GeoAsk.How.ONLY_SHOW) else GeoAsk.Find(words)
    return GeoAsk.Go(words, place, when (values["intent"]) { "add_a_stop" -> GeoAsk.How.STOP_ON_THE_WAY; "directions" -> GeoAsk.How.ONLY_SHOW; else -> GeoAsk.How.START })
}

private fun point(found: MatchResult?, label: String?): Place? {
    val (lat, lon) = found?.run { groupValues[1].toDouble() to groupValues[2].toDouble() } ?: return null
    // 0,0 means that the words count.
    if (lat !in -90.0..90.0 || lon !in -180.0..180.0 || lat == 0.0 && lon == 0.0) return null
    return Place(label ?: "%.4f %.4f".format(java.util.Locale.ROOT, lat, lon), lat, lon)
}

private fun decoded(text: String) = try { URLDecoder.decode(text, "UTF-8") } catch (_: IllegalArgumentException) { text }
