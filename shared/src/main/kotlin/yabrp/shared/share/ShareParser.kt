package yabrp.shared.share

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder

data class SharedPlace(val name: String?, val lat: Double?, val lon: Double?)
enum class ShareKind { PLACE, DIRECTIONS, LIST, UNKNOWN }

/** [fromHere] is true when the directions start at the phone's position, which the link leaves out. */
data class Shared(val kind: ShareKind, val places: List<SharedPlace> = emptyList(), val fromHere: Boolean = false)

/** Reads what Google Maps shares. The format is not documented, so anything unexpected becomes UNKNOWN, never a crash. */
object ShareParser {
    private const val NUM = "-?\\d{1,3}(?:\\.\\d+)?"
    private val LAT_LON = Regex("^\\s*($NUM)\\s*,\\s*($NUM)\\s*$")
    private val PIN = Regex("!3d($NUM)!4d($NUM)")
    private val WAYPOINT = Regex("!1d($NUM)!2d($NUM)")
    private val AT = Regex("/@($NUM),($NUM)")
    private val GOOGLE = Regex("(?:[a-z0-9-]+\\.)*google\\.(?:com|[a-z]{2}|com?\\.[a-z]{2})")

    fun findUrl(text: String): String? = Regex("https?://\\S+").find(text)?.value?.trimEnd('.', ',', ')')

    fun isGoogle(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return false
        return url.startsWith("https://") && (host == "goo.gl" || host.endsWith(".goo.gl") || GOOGLE.matches(host))
    }

    /** A short link has no position in it. A long one can have it in many forms. */
    fun isShort(url: String) = isGoogle(url) && URI(url).host.lowercase().let { it == "goo.gl" || it.endsWith(".goo.gl") }

    /** In the EEA Google may answer with its consent page. The real link is in `continue`. */
    fun unwrapConsent(url: String): String =
        if (runCatching { URI(url).host }.getOrNull()?.startsWith("consent.google.") == true) query(url)["continue"] ?: url else url

    /** Follows redirects by hand, https Google hosts only. Returns every step. Blocks, and throws IOException without a network. */
    fun expand(url: String): List<String> {
        val steps = mutableListOf(url)
        while (steps.size < 8) {
            val at = steps.last()
            if (!isGoogle(at)) break
            val connection = URL(at).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                if (connection.responseCode !in 300..399) break
                val to = connection.getHeaderField("Location") ?: break
                val next = unwrapConsent(URL(URL(at), to).toString())
                if (next in steps) break
                steps += next
            } finally {
                connection.disconnect()
            }
        }
        return steps
    }

    fun parse(url: String): Shared {
        if (!isGoogle(url)) return Shared(ShareKind.UNKNOWN)
        val path = url.substringBefore('?').substringBefore('#').substringAfter("/maps", "")
        val q = query(url)
        val parts = path.split('/').filter { it.isNotEmpty() }
        return when {
            "placelists" in parts || (parts.firstOrNull()?.startsWith("@") == true && "!11m" in url) -> Shared(ShareKind.LIST)
            parts.firstOrNull() == "dir" && q["destination"] != null ->
                route(q["origin"], q["waypoints"].orEmpty().split('|') + q["destination"]!!)
            parts.firstOrNull() == "dir" -> directions(path)
            q["daddr"] != null -> route(q["saddr"], q["daddr"]!!.split(" to:"))
            parts.size > 1 && parts[0] in listOf("place", "search") && !parts[1].startsWith("@") -> {
                val p = place(decode(parts[1]))
                val at = PIN.find(url) ?: AT.find(url)
                Shared(ShareKind.PLACE, listOf(if (p.lat == null && at != null) coords(p.name, at.groupValues[1], at.groupValues[2]) else p))
            }
            q["query"] != null -> Shared(ShareKind.PLACE, listOf(place(q["query"]!!)))
            q["q"] != null -> Shared(ShareKind.PLACE, listOf(place(q["q"]!!)))
            else -> Shared(ShareKind.UNKNOWN)
        }
    }

    private fun route(from: String?, rest: List<String>) =
        Shared(ShareKind.DIRECTIONS, (listOf(from) + rest).filterNot { it.isNullOrBlank() }.map { place(it!!) }, from.isNullOrBlank())

    private fun directions(path: String): Shared {
        val parts = path.substringAfter("/dir/", "").split('/')
            .takeWhile { !it.startsWith("@") && !it.startsWith("data=") && !it.startsWith("am=") }.map(::decode)
        // /dir//B means from my position to B.
        val fromHere = parts.size > 1 && parts.first().isBlank()
        val named = parts.filter { it.isNotBlank() }.map(::place)
        val missing = named.count { it.lat == null }
        // In data= each stop has !1d<lon>!2d<lat>. Pair them only when the count matches, never guess.
        val found = WAYPOINT.findAll(path).map { it.groupValues[2] to it.groupValues[1] }.toList()
        val pool = if (found.size == named.size) null else if (found.size == missing) found.iterator() else return Shared(ShareKind.DIRECTIONS, named, fromHere)
        return Shared(ShareKind.DIRECTIONS, named.mapIndexed { i, p ->
            if (p.lat != null) p else (pool?.next() ?: found[i]).let { coords(p.name, it.first, it.second) }
        }, fromHere)
    }

    private fun place(text: String): SharedPlace {
        val m = LAT_LON.find(text) ?: return SharedPlace(text.trim(), null, null)
        return coords(null, m.groupValues[1], m.groupValues[2])
    }

    private fun coords(name: String?, lat: String, lon: String): SharedPlace {
        val a = lat.toDouble()
        val b = lon.toDouble()
        return if (a in -90.0..90.0 && b in -180.0..180.0) SharedPlace(name, a, b) else SharedPlace(name, null, null)
    }

    private fun query(url: String): Map<String, String> = url.substringAfter('?', "").substringBefore('#').split('&')
        .filter { '=' in it }.associate { it.substringBefore('=') to decode(it.substringAfter('=')) }

    private fun decode(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
