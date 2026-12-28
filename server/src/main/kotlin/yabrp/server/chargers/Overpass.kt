package yabrp.server.chargers

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** So many times it waits for a busy server, a minute longer each time. */
private const val PAUSES = 3

private val busy = setOf(HttpStatusCode.TooManyRequests, HttpStatusCode.BadGateway, HttpStatusCode.ServiceUnavailable, HttpStatusCode.GatewayTimeout)

private val log = LoggerFactory.getLogger("yabrp.overpass")

/** One request at a time for the whole program, because the free servers refuse more. */
private val turn = Mutex()

/** An Overpass server, for the chargers and the tunnels of OpenStreetMap. */
class Overpass(private val client: HttpClient, private val url: String, private val pause: suspend (Duration) -> Unit = { delay(it) }) {
    suspend fun ask(query: String): String {
        for (minutes in 1..PAUSES) {
            // Null when there was no connection.
            val reply = try {
                send(query)
            } catch (_: IOException) {
                null
            }
            if (reply != null && reply.status !in busy) {
                val text = reply.textOrFail("Overpass")
                // The default server says that it is busy with status 200 and a web page.
                if (text.startsWith("{") && text.trimEnd().endsWith("}")) return text
                log.warn("Overpass said 200, but its {} characters are not the data. They end with: {}", text.length, text.takeLast(200))
            }
            pause(minutes.minutes)
        }
        return send(query).textOrFail("Overpass")
    }

    private suspend fun send(query: String): HttpResponse = turn.withLock { client.submitForm(url, parameters { append("data", query) }) }
}
