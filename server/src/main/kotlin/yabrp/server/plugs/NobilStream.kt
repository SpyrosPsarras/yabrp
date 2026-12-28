package yabrp.server.plugs

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory
import yabrp.server.chargers.fileJson
import yabrp.server.chargers.reason
import yabrp.server.chargers.textOrFail
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val ADDRESS = "https://data.enova.no/real-time/v1/Realtime"

/** After failures it waits longer each time, up to this. */
private val LONGEST_PAUSE = 10.minutes

/**
 * NOBIL's real-time stream, for Norway and Sweden. Its key is another one than that of the charger data, from data.enova.no.
 * Written from the NOBIL documentation of 2026-08-16, pages 17 to 19. It never ran against the real service, because there is no key yet.
 *
 * The stream sends only changes. So a value is as new as the connection it came through: while that is open, silence means that nothing
 * changed. After a break it has the time of the break, until the plug speaks again. And after a start the stations fill up slowly.
 */
class NobilStream(
    private val client: HttpClient,
    private val key: String,
    private val address: String = ADDRESS,
    private val pause: Duration = 5.seconds,
    private val clock: () -> Instant = Instant::now,
) : LiveFeed {
    @Serializable
    private class Message(val nobilId: String, val evseUId: String, val status: String)

    /** [connection] is the number of the one it came through. */
    private class Heard(val status: PlugStatus?, val connection: Int)

    override val sources = setOf("nobil")
    override val countries = setOf("NO", "SE")

    private val log = LoggerFactory.getLogger("yabrp.plugs")
    private val stations = ConcurrentHashMap<String, ConcurrentHashMap<String, Heard>>()

    /** When each connection ended. The last one has no end. */
    private val ended = ConcurrentHashMap<Int, Instant>()

    @Volatile
    private var connection = 0

    override fun snapshot(): Snapshot? {
        val now = clock()
        // One copy for both, because the stream goes on. A station can be empty for a moment.
        val heard = stations.mapValues { (_, plugs) -> plugs.values.filter { it.status != null } }.filterValues { it.isNotEmpty() }
        if (heard.isEmpty()) return null
        return Snapshot(now, heard.mapValues { (_, plugs) -> plugs.map { it.status!! } }, byStation = true, stationTimes = heard.mapValues { (_, plugs) -> plugs.minOf { ended[it.connection] ?: now } })
    }

    /** Listens until it is cancelled. */
    suspend fun run() {
        var wait = pause
        while (true) {
            val began = clock()
            try {
                // The address holds a token that ends, so each connection needs a new one.
                val stream = client.get(address) { header("x-api-key", key) }.textOrFail("NOBIL's stream").trim().trim('"')
                check(stream.startsWith("wss://") || stream.startsWith("ws://127.0.0.1")) { "NOBIL's stream gave no address" }
                client.webSocket(stream) {
                    log.info("Connected to NOBIL's stream")
                    for (frame in incoming) if (frame is Frame.Text) hear(frame.readText())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Without the address, because it holds the token.
                log.warn("NOBIL's stream broke off. ${reason(e, emptyMap()).replace(key, "***").replace(Regex("wss?://\\S+"), "***")}")
            }
            ended[connection] = clock()
            connection++
            wait = if (java.time.Duration.between(began, clock()).toMinutes() >= 1) pause else minOf(wait * 2, LONGEST_PAUSE)
            delay(wait)
        }
    }

    internal fun hear(text: String) {
        val message = try {
            fileJson.decodeFromString<Message>(text)
        } catch (_: SerializationException) {
            return
        }
        val state = plugState(message.status)
        val plugs = stations.getOrPut(message.nobilId) { ConcurrentHashMap() }
        if (message.status == "REMOVED") plugs.remove(message.evseUId) else plugs[message.evseUId] = Heard(state?.let { PlugStatus(it, clock()) }, connection)
        if (plugs.isEmpty()) stations.remove(message.nobilId)
    }
}
