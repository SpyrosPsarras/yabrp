package yabrp.android

import java.net.URI

class BadAddress(message: String) : Exception(message)

private val OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
private val IPV4 = Regex("$OCTET\\.$OCTET\\.$OCTET\\.$OCTET")

/** Private address or localhost. Other names never count, because anybody can point a name at a private address. */
private fun isPrivate(host: String): Boolean {
    if (host == "localhost") return true
    if (host.startsWith("[")) {
        val first = host.drop(1).substringBefore(':')
        return host == "[::1]" || first.length == 4 && Regex("f[cd]..|fe[89ab].").matches(first)
    }
    val (a, b) = IPV4.matchEntire(host)?.destructured?.toList()?.map { it.toInt() } ?: return false
    return a == 10 || a == 127 || a == 192 && b == 168 || a == 172 && b in 16..31
}

/** What to try for the typed address, in this order. At home most people leave out the port, and yabrp's own is 8080. */
fun serverUrls(text: String): List<String> {
    val url = serverUrl(text)
    val uri = URI(url)
    return if (uri.port == -1 && uri.scheme == "http" && uri.path.isNullOrEmpty()) listOf("$url:8080", url) else listOf(url)
}

/** The typed address as a base URL without a slash at the end. Plain http is only for the home network. */
fun serverUrl(text: String): String {
    val typed = text.trim()
    val wrong = BadAddress("This is not a server address. Example: https://yabrp.example.net or http://192.168.1.10:8080")
    fun parse(url: String): URI = runCatching { URI(url).parseServerAuthority() }.getOrNull()?.takeIf {
        it.host != null && it.userInfo == null && it.query == null && it.fragment == null && it.port in -1..65535
    } ?: throw wrong

    val uri = if ("://" in typed) parse(typed) else parse("https://$typed").let { if (isPrivate(it.host.lowercase())) parse("http://$typed") else it }
    val scheme = uri.scheme.lowercase()
    val host = uri.host.lowercase()
    if (scheme != "http" && scheme != "https") throw wrong
    if (scheme == "http" && !isPrivate(host)) {
        throw BadAddress("http:// sends your access code unprotected, so it works only for a private address such as 192.168.1.10. Use https:// for this server.")
    }
    return "$scheme://$host${if (uri.port == -1) "" else ":${uri.port}"}${uri.path.orEmpty().trimEnd('/')}"
}
