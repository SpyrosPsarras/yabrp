package yabrp.server

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import java.net.Inet6Address
import java.net.InetAddress

/** The address to count. An IPv6 household has a whole /64 network. */
internal fun ApplicationCall.visitor(behindProxy: Boolean): String {
    // The proxy adds the last part. Everything before it is what the visitor claims.
    val forwarded = if (behindProxy) request.headers.getAll(HttpHeaders.XForwardedFor)?.last()?.substringAfterLast(',')?.trim() else null
    val address = forwarded ?: request.local.remoteAddress
    if (':' !in address || !address.all { it in "0123456789abcdefABCDEF:." }) return address
    val parsed = runCatching { InetAddress.getByName(address) }.getOrNull()
    return if (parsed is Inet6Address) parsed.address.take(8).joinToString(":") else address
}
