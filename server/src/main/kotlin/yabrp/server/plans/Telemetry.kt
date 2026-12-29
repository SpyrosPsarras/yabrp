package yabrp.server.plans

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.sql.SQLException
import yabrp.shared.api.LatestSample
import yabrp.shared.api.LiveSample
import yabrp.shared.api.TelemetryReply
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/** A sample this far ahead of the server has a wrong clock, and would make every later one look old. */
private const val CLOCK_SKEW_S = 300.0

internal fun LiveSample.isAhead(now: Instant) = (utc ?: 0.0) > now.seconds() + CLOCK_SKEW_S

/** Keeps the newest battery %, so that a new plan can start from it, and the samples in the [history]. [charged] gets each charge that ended. */
// shortcut: one car. Keep samples per vehicle when tokens belong to vehicles (I14).
class Telemetry(private val clock: () -> Instant, private val history: History? = null, private val charged: suspend (List<Kept>) -> Unit = {}) {
    private val log = LoggerFactory.getLogger("yabrp.server.telemetry")
    private val newest = AtomicReference<LiveSample>()

    suspend fun add(samples: List<LiveSample>, unknownFields: Int): TelemetryReply {
        val now = clock()
        val good = samples.filter { (it.soc == null || it.soc!! in 0.0..100.0) && !it.isAhead(now) }
        // The place is of no use here, so it goes.
        good.filter { it.soc != null }.map { it.copy(utc = it.utc ?: now.seconds(), lat = null, lon = null) }.maxByOrNull { it.utc!! }?.let { new ->
            newest.updateAndGet { old -> if (old == null || new.utc!! >= old.utc!!) new else old }
        }
        if (history != null && good.isNotEmpty()) {
            val charge = try {
                withContext(Dispatchers.IO) { history.add(good.map { it.copy(utc = it.utc ?: now.seconds()) }) }
            } catch (e: SQLException) { // A full disk. The live data still works.
                log.error("telemetry samples are not stored", e)
                emptyList()
            }
            if (charge.isNotEmpty()) charged(charge)
        }
        val dropped = samples.size - good.size
        if (dropped > 0 || unknownFields > 0) log.info("telemetry samples={} dropped={} unknown fields={}", samples.size, dropped, unknownFields)
        return TelemetryReply(good.size, dropped)
    }

    fun latest() = newest.get()?.let { LatestSample(it, (clock().seconds() - it.utc!!).toLong().coerceAtLeast(0)) }
}
