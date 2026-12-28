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
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.TimeSource

/** How many replies each server keeps in memory. The road of a long trip is about 1 MB. */
private const val KEPT_REPLIES = 30

/** Roads change slowly, but they do change. */
private const val KEPT_MS = 30 * 86_400_000L

/** About 500 long roads. */
private const val FOLDER_BYTES = 500_000_000L

/**
 * A server that others run for free, or your own. It gets one request at a time, no faster than [pace] and no more than [budget]. No
 * request goes out twice while the reply is in memory or in [folder].
 */
internal class PublicServer(
    private val name: String,
    private val http: HttpClient,
    private val pace: Pace?,
    private val folder: Path? = null,
    private val budget: Pace? = null,
    private val folderBytes: Long = FOLDER_BYTES,
) {
    private val mutex = Mutex()
    private val replies = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > KEPT_REPLIES
    }

    /** [units] is what the request counts against the pace. A reply with HTTP 400 comes back too, because it says what was wrong. */
    suspend fun get(url: String, units: Int = 1): JsonObject = mutex.withLock {
        orFail(name) {
            val file = folder?.resolve(UUID.nameUUIDFromBytes(url.toByteArray()).toString() + ".json")
            val body = replies[url] ?: file?.takeIf { it.exists() && it.getLastModifiedTime().toMillis() > System.currentTimeMillis() - KEPT_MS }?.readText() ?: run {
                budget?.take(units)?.let {
                    throw SourceException(SOURCE_UNAVAILABLE, "$name is free for everybody and allows only a few requests. Try again in ${it.inWholeMinutes.coerceAtLeast(1)} minutes")
                }
                pace?.wait(units)
                val response = http.get(url)
                val status = response.status.value
                if (status == 429) throw SourceException(SOURCE_UNAVAILABLE, "$name is at its limit for free use. Try again later")
                if (status != 200 && status != 400) throw SourceException(SOURCE_UNAVAILABLE, "$name answered with HTTP $status")
                val body = response.bodyAsText()
                if (status == 200) {
                    replies[url] = body
                    if (file != null) {
                        file.parent.createDirectories()
                        file.writeText(body)
                        trim(file.parent, folderBytes)
                    }
                }
                body
            }
            Json.parseToJsonElement(body).jsonObject
        }
    }
}

/** Deletes the oldest files until the [folder] has at most [bytes]. */
internal fun trim(folder: Path, bytes: Long) {
    val files = folder.listDirectoryEntries()
    var total = files.sumOf { it.fileSize() }
    if (total <= bytes) return
    for (old in files.sortedBy { it.getLastModifiedTime() }) {
        if (total <= bytes) break
        total -= old.fileSize()
        old.deleteIfExists()
    }
}

/** Lets at most [limit] units through in any [window]. */
internal class Pace(
    private val limit: Int,
    private val window: Duration,
    private val time: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private val recent = ArrayDeque<Pair<ComparableTimeMark, Int>>()

    /** Null when there was room for the [units]. Otherwise it counts nothing and says how long to wait. */
    @Synchronized
    fun take(units: Int): Duration? {
        require(units <= limit)
        while (recent.isNotEmpty() && recent.first().first.elapsedNow() >= window) recent.removeFirst()
        if (recent.sumOf { it.second } + units > limit) return window - recent.first().first.elapsedNow()
        recent.addLast(time.markNow() to units)
        return null
    }

    suspend fun wait(units: Int) {
        while (true) delay(take(units) ?: return)
    }
}
