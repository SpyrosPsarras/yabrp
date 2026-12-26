package yabrp.server.devsources

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import yabrp.server.google.SOURCE_UNAVAILABLE
import yabrp.server.google.orFail
import yabrp.server.planner.SourceException
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource

/** How many replies each server keeps in memory. The road of a long trip is about 1 MB. */
private const val KEPT_REPLIES = 30

/**
 * A free public server. It gets one request at a time, no faster than [pace], and no request twice while the reply is in memory
 * or in [folder].
 */
// shortcut: files in the folder stay until someone deletes it. Roads and hills change slowly, and only test servers use it.
internal class PublicServer(private val name: String, private val http: HttpClient, private val pace: Pace, private val folder: Path? = null) {
    private val mutex = Mutex()
    private val replies = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > KEPT_REPLIES
    }

    /** [units] is what the request counts against the pace. A reply with HTTP 400 comes back too, because it says what was wrong. */
    suspend fun get(url: String, units: Int = 1): JsonObject = mutex.withLock {
        orFail(name) {
            val file = folder?.resolve(UUID.nameUUIDFromBytes(url.toByteArray()).toString() + ".json")
            val body = replies[url] ?: file?.takeIf { it.exists() }?.readText() ?: run {
                pace.wait(units)
                val response = http.get(url)
                val status = response.status.value
                if (status == 429) throw SourceException(SOURCE_UNAVAILABLE, "$name is at its limit for free use. Try again later")
                if (status != 200 && status != 400) throw SourceException(SOURCE_UNAVAILABLE, "$name answered with HTTP $status")
                val body = response.bodyAsText()
                if (status == 200) {
                    replies[url] = body
                    file?.apply { parent.createDirectories() }?.writeText(body)
                }
                body
            }
            Json.parseToJsonElement(body).jsonObject
        }
    }
}

/** Lets at most [limit] units through in any [window] and makes the rest wait. For one caller at a time. */
internal class Pace(
    private val limit: Int,
    private val window: Duration,
    private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private val recent = ArrayDeque<Pair<ComparableTimeMark, Int>>()

    suspend fun wait(units: Int) {
        require(units <= limit)
        while (true) {
            while (recent.isNotEmpty() && recent.first().first.elapsedNow() >= window) recent.removeFirst()
            if (recent.sumOf { it.second } + units <= limit) break
            delay(window - recent.first().first.elapsedNow())
        }
        recent.addLast(time.markNow() to units)
    }
}
