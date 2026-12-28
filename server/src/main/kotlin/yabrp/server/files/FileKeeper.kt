package yabrp.server.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import yabrp.server.chargers.reason
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes

/** [asOf] is how old the data is. Null when it is of now. */
class Made(val bytes: ByteArray, val asOf: Instant? = null)

/**
 * Keeps the files of one [kind] fresh, one country after the other. The data server makes them from their sources, and a yabrp server
 * gets them from a data server or makes them too.
 */
class FileKeeper(
    private val store: FileStore,
    private val kind: FileKind,
    /** How often a country is asked for. */
    private val every: Duration,
    /** The next try after a failure. */
    private val retry: Duration = Duration.ofHours(2),
    /** For the log, which must not show a key. */
    private val env: Map<String, String> = emptyMap(),
    /** True when a country has to come again before its time, for example from a better source. */
    private val outdated: (StoredFile) -> Boolean = { false },
    private val make: suspend (country: String) -> Made,
) {
    private val log = LoggerFactory.getLogger("yabrp.files")
    private val failed = HashMap<String, Instant>()
    val failures = AtomicLong()

    fun due(wanted: Set<String>, now: Instant = Instant.now()) = wanted.filter { country ->
        val old = store.find(kind.name, country)
        (old == null || old.checked <= now - every || outdated(old)) && (failed[country] ?: Instant.MIN) <= now - retry
    }

    /** Makes the countries that are due. A country that fails keeps its last good file. */
    suspend fun makeDue(wanted: Set<String>, now: Instant? = null) {
        for (country in due(wanted, now ?: Instant.now())) {
            val began = System.nanoTime()
            try {
                val made = make(country)
                val at = now ?: Instant.now()
                val file = withContext(Dispatchers.IO) { store.publish(kind, country, made.bytes, at, made.asOf ?: at) }
                failed -= country
                log.info("{} {}: {} from {}, {} bytes, in {} s", kind.name, country, file.entry.count, file.entry.source, file.entry.size, (System.nanoTime() - began) / 1_000_000_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // Also when a country does not fit in memory. The others go on.
                failures.incrementAndGet()
                failed[country] = now ?: Instant.now()
                log.warn("${kind.name} $country: import failed, the last good file stays. ${reason(e, env)}")
            }
        }
    }

    suspend fun keep(wanted: suspend () -> Set<String>) {
        while (true) {
            makeDue(wanted())
            delay(1.minutes)
        }
    }
}
