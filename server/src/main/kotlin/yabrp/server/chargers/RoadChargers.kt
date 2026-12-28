package yabrp.server.chargers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import yabrp.server.planner.Charger
import yabrp.server.planner.ChargerSource
import yabrp.server.planner.LatLon
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** A country that failed is asked for again after this time, by the next plan that needs it. */
private val TRY_AGAIN = 10.minutes

/**
 * The chargers along a road. Loads the countries on the road that the database does not have yet, so nobody has to know about
 * a setting. A plan waits [patience] for them, enough for a file from a data server. The loading goes on when the plan does not wait.
 */
class RoadChargers(
    private val store: ChargerStore,
    private val scope: CoroutineScope,
    private val patience: Duration = 20.seconds,
    /** Throws when it fails, after it has written down why. */
    private val load: suspend (String) -> Unit,
) : ChargerSource {
    private val loading = ConcurrentHashMap<String, Job>()
    private val failed = ConcurrentHashMap<String, ComparableTimeMark>()

    override suspend fun near(line: List<LatLon>, distanceM: Double): List<Charger> {
        val jobs = (Borders.along(line) - store.countries().keys).mapNotNull(::start)
        withTimeoutOrNull(patience) { jobs.joinAll() }
        return store.near(line, distanceM)
    }

    private fun start(country: String): Job? = loading.compute(country) { _, job ->
        val failedNow = failed[country]?.let { it.elapsedNow() < TRY_AGAIN } == true
        if (job?.isActive == true || failedNow) return@compute job
        scope.launch {
            try {
                load(country)
                failed -= country
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) { // Also when a country does not fit in memory. load has logged it.
                failed[country] = TimeSource.Monotonic.markNow()
            }
        }
    }?.takeIf { it.isActive }

    override suspend fun missing(line: List<LatLon>): String? {
        val missing = Borders.along(line) - store.countries().keys
        if (missing.isEmpty()) return null
        val (broken, coming) = missing.partition { loading[it]?.isActive != true && failed.containsKey(it) }
        return listOfNotNull(
            "yabrp has no charger data for ${names(missing)} yet",
            "It is loading ${names(coming)} now, so try again in a few minutes".takeIf { coming.isNotEmpty() },
            "Loading ${names(broken)} failed, and the log of the server says why".takeIf { broken.isNotEmpty() },
        ).joinToString(". ")
    }

    private fun names(countries: Collection<String>) = countries.map(Borders::name).let {
        if (it.size < 2) it.joinToString() else "${it.dropLast(1).joinToString()} and ${it.last()}"
    }
}
